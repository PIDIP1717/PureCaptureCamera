package com.purecapture.camera

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.*
import android.hardware.camera2.*
import android.media.ImageReader
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.*
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private lateinit var texture: TextureView
    private lateinit var status: TextView
    private lateinit var proPanel: LinearLayout
    private lateinit var portraitPanel: LinearLayout
    private lateinit var cameraManager: CameraManager

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    private var cameraId: String = "0"
    private var useFrontCamera = false
    private var naturalProcessing = true
    private var isPortraitMode = false
    private var showProControls = false

    // Manual parameters
    private var currentExposureComp = 0
    private var manualIso: Int? = null
    private var manualShutterNs: Long? = null
    private var manualFocusDist: Float? = null
    private var awbMode: Int = CaptureRequest.CONTROL_AWB_MODE_AUTO

    // Portrait blur strength (1 to 25)
    private var blurRadius = 14f

    private var isoRange: Range<Int>? = null
    private var shutterRange: Range<Long>? = null
    private var minFocusDist: Float = 0f

    private val awbModes = listOf(
        "AWB: AUTO" to CaptureRequest.CONTROL_AWB_MODE_AUTO,
        "AWB: DAY" to CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
        "AWB: CLOUD" to CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
        "AWB: TUNG" to CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
        "AWB: FLUO" to CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
    )
    private var awbIndex = 0

    // Lazy ML Kit Subject Segmenter for Portrait Mode
    private val segmenter by lazy {
        val options = SubjectSegmenterOptions.Builder()
            .enableForegroundBitmap()
            .enableForegroundConfidenceMask()
            .build()
        SubjectSegmentation.getClient(options)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
        buildUi()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 10)
        } else {
            startCameraThread()
        }
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF090B0F.toInt()) }
        texture = TextureView(this)
        root.addView(texture, FrameLayout.LayoutParams(-1, -1))

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 24)
            setBackgroundColor(0xD8090B0F.toInt())
        }

        val title = TextView(this).apply {
            text = "PURECAPTURE  ·  NATURAL JPEG"
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            letterSpacing = 0.08f
        }

        status = TextView(this).apply {
            text = "Camera starting…"
            textSize = 11f
            setTextColor(0xFFB9C1CE.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 4, 0, 10)
        }

        // Top mode & camera row
        val topRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val modeBtn = makeButton("MODE: PHOTO") {
            isPortraitMode = !isPortraitMode
            (it as Button).text = if (isPortraitMode) "MODE: PORTRAIT" else "MODE: PHOTO"
            portraitPanel.visibility = if (isPortraitMode) View.VISIBLE else View.GONE
            status.text = if (isPortraitMode) "Portrait Mode: Saves untouched original + bokeh copy" else "Natural JPEG Mode"
        }
        val procBtn = makeButton("MINIMAL: ON") {
            naturalProcessing = !naturalProcessing
            (it as Button).text = if (naturalProcessing) "MINIMAL: ON" else "DRIVER DEFAULT"
            updatePreview()
        }
        val switchBtn = makeButton("FRONT / REAR") {
            useFrontCamera = !useFrontCamera
            manualIso = null
            manualShutterNs = null
            manualFocusDist = null
            reopenCamera()
        }
        val proBtn = makeButton("PRO") {
            showProControls = !showProControls
            proPanel.visibility = if (showProControls) View.VISIBLE else View.GONE
        }

        topRow.addView(modeBtn, weightedParams())
        topRow.addView(procBtn, weightedParams())
        topRow.addView(switchBtn, weightedParams())
        topRow.addView(proBtn, weightedParams())

        // Portrait blur slider panel
        portraitPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, 10, 0, 8)
        }
        val blurLabel = TextView(this).apply {
            text = "Portrait Bokeh Strength: ${blurRadius.toInt()}"
            textSize = 11f
            setTextColor(0xFFD7E3F4.toInt())
        }
        val blurSeek = SeekBar(this).apply {
            max = 24
            progress = 13
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    blurRadius = (progress + 1).toFloat()
                    blurLabel.text = "Portrait Bokeh Strength: ${blurRadius.toInt()}"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        portraitPanel.addView(blurLabel)
        portraitPanel.addView(blurSeek)

        // Manual Pro controls panel
        proPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, 8, 0, 8)
        }

        val evRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        evRow.addView(makeButton("EV −") { changeExposure(-1) }, weightedParams())
        evRow.addView(makeButton("EV +") { changeExposure(1) }, weightedParams())
        evRow.addView(makeButton(awbModes[0].first) {
            awbIndex = (awbIndex + 1) % awbModes.size
            awbMode = awbModes[awbIndex].second
            (it as Button).text = awbModes[awbIndex].first
            updatePreview()
        }, weightedParams())
        evRow.addView(makeButton("AUTO RESET") {
            manualIso = null
            manualShutterNs = null
            manualFocusDist = null
            currentExposureComp = 0
            awbIndex = 0
            awbMode = CaptureRequest.CONTROL_AWB_MODE_AUTO
            updatePreview()
            status.text = "Reset to Auto exposure & focus"
        }, weightedParams())

        // ISO slider
        val isoLabel = TextView(this).apply { text = "ISO: Auto"; textSize = 11f; setTextColor(0xFFB9C1CE.toInt()) }
        val isoSeek = SeekBar(this).apply {
            max = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val range = isoRange ?: return
                    if (p == 0) {
                        manualIso = null
                        isoLabel.text = "ISO: Auto"
                    } else {
                        val valIso = range.lower + ((range.upper - range.lower) * (p / 100f)).roundToInt()
                        manualIso = valIso
                        isoLabel.text = "ISO: $valIso"
                    }
                    updatePreview()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        // Shutter speed slider
        val shutterLabel = TextView(this).apply { text = "Shutter: Auto"; textSize = 11f; setTextColor(0xFFB9C1CE.toInt()) }
        val shutterSeek = SeekBar(this).apply {
            max = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val range = shutterRange ?: return
                    if (p == 0) {
                        manualShutterNs = null
                        shutterLabel.text = "Shutter: Auto"
                    } else {
                        val ns = range.lower + ((range.upper.coerceAtMost(1_000_000_000L) - range.lower) * (p / 100f)).toLong()
                        manualShutterNs = ns
                        shutterLabel.text = "Shutter: 1/${(1_000_000_000.0 / ns).roundToInt().coerceAtLeast(1)}s"
                    }
                    updatePreview()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        // Manual focus slider
        val focusLabel = TextView(this).apply { text = "Focus: Auto"; textSize = 11f; setTextColor(0xFFB9C1CE.toInt()) }
        val focusSeek = SeekBar(this).apply {
            max = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (p == 0 || minFocusDist <= 0f) {
                        manualFocusDist = null
                        focusLabel.text = "Focus: Auto"
                    } else {
                        val d = minFocusDist * (p / 100f)
                        manualFocusDist = d
                        focusLabel.text = "Focus: %.2f diopters".format(d)
                    }
                    updatePreview()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        proPanel.addView(evRow)
        proPanel.addView(isoLabel)
        proPanel.addView(isoSeek)
        proPanel.addView(shutterLabel)
        proPanel.addView(shutterSeek)
        proPanel.addView(focusLabel)
        proPanel.addView(focusSeek)

        val shutter = Button(this).apply {
            text = "●  CAPTURE JPEG"
            textSize = 15f
            setTextColor(0xFF101318.toInt())
            setBackgroundColor(0xFFF2F4F7.toInt())
            setOnClickListener { capturePhoto() }
        }

        panel.addView(title)
        panel.addView(status)
        panel.addView(topRow)
        panel.addView(portraitPanel)
        panel.addView(proPanel)
        panel.addView(shutter, LinearLayout.LayoutParams(-1, 64).apply { topMargin = 14 })

        root.addView(panel, FrameLayout.LayoutParams(-1, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        setContentView(root)
        texture.surfaceTextureListener = surfaceListener
    }

    private fun weightedParams() = LinearLayout.LayoutParams(0, 48, 1f).apply { marginEnd = 6 }

    private fun makeButton(label: String, action: (View) -> Unit) = Button(this).apply {
        text = label
        textSize = 9.5f
        setTextColor(0xFFFFFFFF.toInt())
        setBackgroundColor(0xFF242A34.toInt())
        setPadding(4, 0, 4, 0)
        setOnClickListener(action)
    }

    private fun startCameraThread() {
        cameraThread = HandlerThread("PureCaptureCamera").also { it.start() }
        cameraHandler = Handler(cameraThread!!.looper)
        if (texture.isAvailable) openCamera() else texture.surfaceTextureListener = surfaceListener
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            if (cameraHandler == null) startCameraThread() else openCamera()
        }
        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    }

    private fun reopenCamera() {
        captureSession?.close()
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
        openCamera()
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        try {
            val desiredFacing = if (useFrontCamera) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val ids = cameraManager.cameraIdList
            cameraId = ids.firstOrNull {
                cameraManager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == desiredFacing
            } ?: ids.first()

            val chars = cameraManager.getCameraCharacteristics(cameraId)
            isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            shutterRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.JPEG).orEmpty()
            val size = sizes.maxByOrNull { it.width.toLong() * it.height } ?: Size(1920, 1080)

            imageReader?.close()
            imageReader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2).also { reader ->
                reader.setOnImageAvailableListener({ r ->
                    val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
                    val buffer: ByteBuffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    image.close()

                    // Always save original untouched JPEG first
                    val baseName = "PureCapture_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}"
                    saveJpeg(bytes, "$baseName.jpg")

                    if (isPortraitMode) {
                        processPortraitBokeh(bytes, "${baseName}_PORTRAIT.jpg")
                    }
                }, cameraHandler)
            }

            val lensName = if (useFrontCamera) "FRONT" else "REAR"
            runOnUiThread { status.text = "$lensName · ${size.width}×${size.height} JPEG · Camera2" }
            cameraManager.openCamera(cameraId, stateCallback, cameraHandler)
        } catch (e: Exception) {
            runOnUiThread { status.text = "Camera error: ${e.message}" }
        }
    }

    private val stateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            cameraDevice = camera
            createPreviewSession()
        }
        override fun onDisconnected(camera: CameraDevice) {
            camera.close(); cameraDevice = null
        }
        override fun onError(camera: CameraDevice, error: Int) {
            camera.close(); cameraDevice = null
            runOnUiThread { status.text = "Camera error $error" }
        }
    }

    private fun createPreviewSession() {
        val device = cameraDevice ?: return
        val st = texture.surfaceTexture ?: return
        st.setDefaultBufferSize(texture.width.coerceAtLeast(640), texture.height.coerceAtLeast(480))
        val previewSurface = Surface(st)
        try {
            previewBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                applyControls(this)
            }
            device.createCaptureSession(listOf(previewSurface, imageReader!!.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        try { session.setRepeatingRequest(previewBuilder!!.build(), null, cameraHandler) } catch (_: Exception) {}
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runOnUiThread { status.text = "Preview configuration failed" }
                    }
                }, cameraHandler)
        } catch (e: Exception) {
            runOnUiThread { status.text = "Preview error: ${e.message}" }
        }
    }

    private fun applyControls(builder: CaptureRequest.Builder) {
        // Focus
        if (manualFocusDist != null && minFocusDist > 0f) {
            setIfSupported(builder, CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            setIfSupported(builder, CaptureRequest.LENS_FOCUS_DISTANCE, manualFocusDist!!)
        } else {
            setIfSupported(builder, CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }

        // Exposure / ISO / Shutter
        if (manualIso != null || manualShutterNs != null) {
            setIfSupported(builder, CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            manualIso?.let { setIfSupported(builder, CaptureRequest.SENSOR_SENSITIVITY, it) }
            manualShutterNs?.let { setIfSupported(builder, CaptureRequest.SENSOR_EXPOSURE_TIME, it) }
        } else {
            setIfSupported(builder, CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            setIfSupported(builder, CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, currentExposureComp)
        }

        // White balance
        setIfSupported(builder, CaptureRequest.CONTROL_AWB_MODE, awbMode)

        // Minimal processing requests
        setIfSupported(builder, CaptureRequest.EDGE_MODE,
            if (naturalProcessing) CaptureRequest.EDGE_MODE_OFF else CaptureRequest.EDGE_MODE_FAST)
        setIfSupported(builder, CaptureRequest.NOISE_REDUCTION_MODE,
            if (naturalProcessing) CaptureRequest.NOISE_REDUCTION_MODE_OFF else CaptureRequest.NOISE_REDUCTION_MODE_FAST)
        setIfSupported(builder, CaptureRequest.HOT_PIXEL_MODE,
            if (naturalProcessing) CaptureRequest.HOT_PIXEL_MODE_OFF else CaptureRequest.HOT_PIXEL_MODE_FAST)
        setIfSupported(builder, CaptureRequest.SHADING_MODE,
            if (naturalProcessing) CaptureRequest.SHADING_MODE_OFF else CaptureRequest.SHADING_MODE_FAST)
    }

    private fun <T> setIfSupported(builder: CaptureRequest.Builder, key: CaptureRequest.Key<T>, value: T) {
        try { builder.set(key, value) } catch (_: Exception) {}
    }

    private fun updatePreview() {
        val b = previewBuilder ?: return
        applyControls(b)
        try { captureSession?.setRepeatingRequest(b.build(), null, cameraHandler) } catch (_: Exception) {}
    }

    private fun changeExposure(delta: Int) {
        try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            val range = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return
            currentExposureComp = (currentExposureComp + delta).coerceIn(range.lower, range.upper)
            manualIso = null
            manualShutterNs = null
            updatePreview()
            status.text = "EV step: $currentExposureComp (range ${range.lower}..${range.upper})"
        } catch (_: Exception) {}
    }

    private fun capturePhoto() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val reader = imageReader ?: return
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                applyControls(this)
                val chars = cameraManager.getCameraCharacteristics(cameraId)
                val stab = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()
                if (stab.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
                    setIfSupported(this, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                }
            }
            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    runOnUiThread { Toast.makeText(this@MainActivity, "Capture failed: ${failure.reason}", Toast.LENGTH_LONG).show() }
                }
            }, cameraHandler)
        } catch (e: Exception) {
            Toast.makeText(this, "Capture error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun processPortraitBokeh(originalBytes: ByteArray, outputName: String) {
        try {
            val src = BitmapFactory.decodeByteArray(originalBytes, 0, originalBytes.size) ?: return
            val image = InputImage.fromBitmap(src, 0)
            segmenter.process(image)
                .addOnSuccessListener { result ->
                    val fg = result.foregroundBitmap
                    if (fg == null) {
                        src.recycle()
                        runOnUiThread { Toast.makeText(this, "No subject detected; original kept", Toast.LENGTH_SHORT).show() }
                        return@addOnSuccessListener
                    }
                    // Memory-safe downscale-upscale bokeh approximation for 8GB RAM devices
                    val scale = (1f / (blurRadius * 0.45f)).coerceIn(0.06f, 0.5f)
                    val small = Bitmap.createScaledBitmap(src, (src.width * scale).toInt().coerceAtLeast(16), (src.height * scale).toInt().coerceAtLeast(16), true)
                    val blurredBg = Bitmap.createScaledBitmap(small, src.width, src.height, true)
                    small.recycle()

                    val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(out)
                    canvas.drawBitmap(blurredBg, 0f, 0f, null)
                    canvas.drawBitmap(fg, 0f, 0f, null)

                    val stream = ByteArrayOutputStream()
                    out.compress(Bitmap.CompressFormat.JPEG, 96, stream)
                    saveJpeg(stream.toByteArray(), outputName)

                    blurredBg.recycle()
                    out.recycle()
                    src.recycle()
                }
                .addOnFailureListener {
                    src.recycle()
                    runOnUiThread { Toast.makeText(this, "Portrait model downloading or failed; original kept", Toast.LENGTH_LONG).show() }
                }
        } catch (e: Exception) {
            runOnUiThread { Toast.makeText(this, "Portrait error: ${e.message}", Toast.LENGTH_LONG).show() }
        }
    }
                 private fun saveJpeg(bytes: ByteArray, fileName: String) {
        try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/PureCapture")
            }
            val uri: Uri? = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            runOnUiThread { Toast.makeText(this, "Saved $fileName", Toast.LENGTH_SHORT).show() }
        } catch (e: Exception) {
            runOnUiThread { Toast.makeText(this, "Save failed: ${e.message}", Toast.LENGTH_LONG).show() }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 10 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startCameraThread()
        } else {
            Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show()
        }
    }

    override fun onPause() {
        super.onPause()
        captureSession?.close(); captureSession = null
        cameraDevice?.close(); cameraDevice = null
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            cameraHandler != null && texture.isAvailable) {
            openCamera()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        imageReader?.close()
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
    }
}
                    

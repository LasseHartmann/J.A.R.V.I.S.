package com.jarvis.assistant.link

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.jarvis.assistant.JarvisApplication
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

/**
 * Lightweight, true-aspect-ratio Camera2 + ZXing QR Scanner Activity for 1-Scan Windows Pairing.
 * Applies exact center-crop Matrix transform on TextureView so preview is never stretched,
 * with a clean Stark HUD corner-bracket reticle matching the user's selected finish.
 */
class QrScannerActivity : ComponentActivity() {

    private lateinit var textureView: TextureView
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var previewSize: Size = Size(1280, 720)
    private var sensorOrientation: Int = 90
    private val decodedOnce = AtomicBoolean(false)

    private val qrReader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true
            )
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val accentColor = runCatching {
            (application as JarvisApplication).container.settingsStore.current().hudColorTheme.primaryArgb
        }.getOrDefault(0xFFF0B44C.toInt())

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        textureView = TextureView(this)
        root.addView(
            textureView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Crisp Stark corner-bracket viewfinder with dimmed outer mask
        val overlay = StarkQrReticleView(this, accentColor)
        root.addView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val d = resources.displayMetrics.density
        val closeBtn = TextView(this).apply {
            text = "Cancel"
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding((18 * d).toInt(), (10 * d).toInt(), (18 * d).toInt(), (10 * d).toInt())
            setBackgroundColor(Color.argb(140, 16, 17, 20))
            setOnClickListener { finish() }
        }
        root.addView(
            closeBtn,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = (46 * d).toInt()
                marginEnd = (18 * d).toInt()
            }
        )

        val label = TextView(this).apply {
            text = "Point at a J.A.R.V.I.S. Mesh QR code"
            setTextColor(Color.WHITE)
            textSize = 14.5f
            gravity = Gravity.CENTER
            setPadding((24 * d).toInt(), (18 * d).toInt(), (24 * d).toInt(), (42 * d).toInt())
        }
        root.addView(
            label,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )

        setContentView(root)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 901)
        }
    }

    override fun onResume() {
        super.onResume()
        startBgThread()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            if (textureView.isAvailable) {
                openCamera()
            } else {
                textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = openCamera()
                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                        configurePreviewTransform(w, h)
                    }
                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                }
            }
        }
    }

    @Deprecated("Handled directly by QrScannerActivity camera permission prompt")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 901 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            if (textureView.isAvailable) openCamera()
        } else {
            finish()
        }
    }

    override fun onPause() {
        closeCamera()
        stopBgThread()
        super.onPause()
    }

    private fun startBgThread() {
        bgThread = HandlerThread("JarvisQrBg").also { it.start() }
        bgHandler = Handler(bgThread!!.looper)
    }

    private fun stopBgThread() {
        bgThread?.quitSafely()
        runCatching { bgThread?.join(500) }
        bgThread = null
        bgHandler = null
    }

    private fun chooseBestPreviewSize(choices: Array<Size>?, viewW: Int, viewH: Int): Size {
        if (choices.isNullOrEmpty()) return Size(1280, 720)
        val rotated = sensorOrientation == 90 || sensorOrientation == 270
        val targetAspect = if (viewW > 0 && viewH > 0) {
            if (rotated) viewH.toDouble() / viewW.toDouble() else viewW.toDouble() / viewH.toDouble()
        } else {
            16.0 / 9.0
        }
        val candidates = choices.filter { it.width in 720..1920 && it.height in 480..1440 }
            .ifEmpty { choices.toList() }
        return candidates.minByOrNull { sz ->
            val aspectDiff = abs((sz.width.toDouble() / sz.height.toDouble()) - targetAspect)
            val areaPenalty = abs(sz.width - 1280) / 4000.0
            aspectDiff + areaPenalty
        } ?: Size(1280, 720)
    }

    /**
     * Applies uniform center-crop Matrix so TextureView renders true 1:1 square pixels
     * with zero vertical/horizontal stretching on any aspect ratio (phones & tablets).
     */
    private fun configurePreviewTransform(viewW: Int, viewH: Int) {
        if (viewW <= 0 || viewH <= 0) return
        val rotated = sensorOrientation == 90 || sensorOrientation == 270
        val naturalW = (if (rotated) previewSize.height else previewSize.width).toFloat()
        val naturalH = (if (rotated) previewSize.width else previewSize.height).toFloat()
        if (naturalW <= 0f || naturalH <= 0f) return

        val scaleX = viewW.toFloat() / naturalW
        val scaleY = viewH.toFloat() / naturalH
        val uniform = max(scaleX, scaleY)

        val matrix = Matrix().apply {
            setScale(uniform / scaleX, uniform / scaleY, viewW / 2f, viewH / 2f)
        }
        runOnUiThread {
            textureView.setTransform(matrix)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        val mgr = getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        val backId = mgr.cameraIdList.firstOrNull { id ->
            mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: mgr.cameraIdList.firstOrNull() ?: return

        runCatching {
            val chars = mgr.getCameraCharacteristics(backId)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(SurfaceTexture::class.java)
            previewSize = chooseBestPreviewSize(sizes, textureView.width, textureView.height)
            configurePreviewTransform(textureView.width, textureView.height)

            mgr.openCamera(backId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    startPreview(camera)
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    finish()
                }
            }, bgHandler)
        }
    }

    private fun startPreview(camera: CameraDevice) {
        val st = textureView.surfaceTexture ?: return
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        configurePreviewTransform(textureView.width, textureView.height)
        val previewSurface = Surface(st)

        val reader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2)
        imageReader = reader
        var frameSkip = 0
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (decodedOnce.get()) return@setOnImageAvailableListener
                frameSkip = (frameSkip + 1) % 3
                if (frameSkip != 0) return@setOnImageAvailableListener

                val plane = img.planes[0]
                val buf = plane.buffer
                val bytes = ByteArray(buf.remaining())
                buf.get(bytes)
                val rowStride = plane.rowStride
                val w = img.width
                val h = img.height

                val yData = if (rowStride == w) {
                    bytes
                } else {
                    ByteArray(w * h).also { out ->
                        for (row in 0 until h) {
                            System.arraycopy(bytes, row * rowStride, out, row * w, w)
                        }
                    }
                }

                val src = PlanarYUVLuminanceSource(yData, w, h, 0, 0, w, h, false)
                val bmp = BinaryBitmap(HybridBinarizer(src))
                val res = runCatching { qrReader.decodeWithState(bmp) }.getOrNull()
                qrReader.reset()
                val txt = res?.text?.trim().orEmpty()
                if ((txt.startsWith("jarvis-mesh://") || txt.startsWith("jarvis-pair://")) && decodedOnce.compareAndSet(false, true)) {
                    runOnUiThread {
                        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_QR_URI, txt))
                        finish()
                    }
                }
            } finally {
                img.close()
            }
        }, bgHandler)

        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(previewSurface)
            addTarget(reader.surface)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }

        @Suppress("DEPRECATION")
        camera.createCaptureSession(
            listOf(previewSurface, reader.surface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    runCatching { session.setRepeatingRequest(builder.build(), null, bgHandler) }
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {}
            },
            bgHandler
        )
    }

    private fun closeCamera() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
    }

    private class StarkQrReticleView(context: Context, accentColor: Int) : View(context) {
        private val d = resources.displayMetrics.density
        private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(145, 0, 0, 0)
            style = Paint.Style.FILL
        }
        private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }
        private val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = Paint.Style.STROKE
            strokeWidth = 3.2f * d
            strokeCap = Paint.Cap.ROUND
        }
        private val frameRect = RectF()

        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val box = minOf(width, height) * 0.66f
            val left = (width - box) / 2f
            val top = (height - box) / 2f - 18f * d
            val right = left + box
            val bottom = top + box
            val r = 22f * d
            frameRect.set(left, top, right, bottom)

            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), maskPaint)
            canvas.drawRoundRect(frameRect, r, r, clearPaint)

            val corner = 28f * d
            // Top-left
            canvas.drawLine(left, top + corner, left, top + r * 0.4f, bracketPaint)
            canvas.drawLine(left + r * 0.4f, top, left + corner, top, bracketPaint)
            // Top-right
            canvas.drawLine(right - corner, top, right - r * 0.4f, top, bracketPaint)
            canvas.drawLine(right, top + r * 0.4f, right, top + corner, bracketPaint)
            // Bottom-left
            canvas.drawLine(left, bottom - corner, left, bottom - r * 0.4f, bracketPaint)
            canvas.drawLine(left + r * 0.4f, bottom, left + corner, bottom, bracketPaint)
            // Bottom-right
            canvas.drawLine(right - corner, bottom, right - r * 0.4f, bottom, bracketPaint)
            canvas.drawLine(right, bottom - r * 0.4f, right, bottom - corner, bracketPaint)
        }
    }

    companion object {
        const val EXTRA_QR_URI = "jarvis_qr_uri"
    }
}

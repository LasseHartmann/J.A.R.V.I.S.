package com.jarvis.assistant.device

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * Headless Camera2 single-frame rear/front camera capture for Jarvis Camera Peek
 * ("What am I looking at?") and the Floating Image Canvas Window (v5.9.0).
 * Opens the requested camera briefly, grabs one properly oriented JPEG <= maxDimension, and closes cleanly.
 */
object CameraPeekHelper {

    private const val TAG = "JarvisCameraPeek"

    fun hasCameraPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    fun normalizeLens(raw: String?): String {
        val clean = raw?.trim()?.lowercase().orEmpty()
        return if (clean in setOf("front", "selfie", "user", "facing_front", "vorne", "frontkamera")) {
            "front"
        } else {
            "back"
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun captureRearCameraJpeg(context: Context, maxDimension: Int = 1080): Pair<ByteArray?, String> =
        captureCameraJpeg(context, lens = "back", maxDimension = maxDimension)

    @SuppressLint("MissingPermission")
    suspend fun captureCameraJpeg(
        context: Context,
        lens: String = "back",
        maxDimension: Int = 1280,
        unmirrorFront: Boolean = false
    ): Pair<ByteArray?, String> =
        withContext(Dispatchers.IO) {
            if (!hasCameraPermission(context)) {
                return@withContext null to "Camera permission is not granted yet. Tap 'Grant permissions' in Jarvis Phone Permissions."
            }

            val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return@withContext null to "Camera service unavailable on this device."

            val normalizedLens = normalizeLens(lens)
            val wantFront = normalizedLens == "front"
            val lensLabel = if (wantFront) "front" else "rear"
            val cameraId = findCameraId(manager, wantFront)
                ?: return@withContext null to "No $lensLabel camera found on this device."

            val characteristics = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
            val sensorOrientation = characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: if (wantFront) 270 else 90
            val deviceRotationDegrees = resolveDisplayRotationDegrees(context)
            val jpegOrientation = computeJpegOrientation(
                sensorOrientation = sensorOrientation,
                deviceRotationDegrees = deviceRotationDegrees,
                isFrontFacing = wantFront
            )
            val afModes = characteristics?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            val supportsContinuousAf = afModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true

            val map = characteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG).orEmpty()
            val targetMax = maxDimension.coerceIn(480, 2048)
            val chosen = jpegSizes
                .filter { maxOf(it.width, it.height) <= maxOf(1600, targetMax) && minOf(it.width, it.height) >= 480 }
                .minByOrNull { kotlin.math.abs(maxOf(it.width, it.height) - targetMax) }
                ?: jpegSizes.minByOrNull { kotlin.math.abs(maxOf(it.width, it.height) - targetMax) }
                ?: jpegSizes.firstOrNull()
            val capW = chosen?.width ?: 1280
            val capH = chosen?.height ?: 720

            val thread = HandlerThread("JarvisCameraPeekThread").apply { start() }
            val handler = Handler(thread.looper)
            val executor = Executors.newSingleThreadExecutor()
            val imageReader = ImageReader.newInstance(capW, capH, ImageFormat.JPEG, 2)
            var cameraDevice: CameraDevice? = null
            var captureSession: CameraCaptureSession? = null

            try {
                val deviceDeferred = CompletableDeferred<CameraDevice?>()
                manager.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            deviceDeferred.complete(camera)
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            camera.close()
                            if (!deviceDeferred.isCompleted) deviceDeferred.complete(null)
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            camera.close()
                            if (!deviceDeferred.isCompleted) deviceDeferred.complete(null)
                        }
                    },
                    handler
                )

                cameraDevice = withTimeoutOrNull(3_500L) { deviceDeferred.await() }
                    ?: return@withContext null to "Unable to open $lensLabel camera (may be busy or blocked in background)."

                val imageDeferred = CompletableDeferred<ByteArray?>()
                imageReader.setOnImageAvailableListener({ reader ->
                    val img = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                    try {
                        val buf = img.planes[0].buffer
                        val raw = ByteArray(buf.remaining())
                        buf.get(raw)
                        if (!imageDeferred.isCompleted) {
                            imageDeferred.complete(raw)
                        }
                    } finally {
                        img.close()
                    }
                }, handler)

                val sessionDeferred = CompletableDeferred<CameraCaptureSession?>()
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(imageReader.surface)),
                    executor,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            sessionDeferred.complete(session)
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            sessionDeferred.complete(null)
                        }
                    }
                )
                cameraDevice.createCaptureSession(sessionConfig)

                captureSession = withTimeoutOrNull(3_000L) { sessionDeferred.await() }
                    ?: return@withContext null to "Unable to configure $lensLabel camera capture session."

                val reqBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(imageReader.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    if (supportsContinuousAf) {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                    set(CaptureRequest.JPEG_QUALITY, 85.toByte())
                }
                captureSession.capture(reqBuilder.build(), null, handler)

                val rawJpeg = withTimeoutOrNull(4_500L) { imageDeferred.await() }
                    ?: return@withContext null to "Timed out waiting for $lensLabel camera frame."

                val normalized = normalizeJpeg(
                    rawJpeg = rawJpeg,
                    maxDim = targetMax,
                    horizontalFlip = wantFront && unmirrorFront
                )
                Log.i(TAG, "Captured $lensLabel camera frame: ${normalized.size / 1024} KB (sensor=${sensorOrientation}deg, jpegOrient=${jpegOrientation}deg)")
                normalized to "Captured $lensLabel camera frame (${normalized.size / 1024} KB)."
            } catch (err: Throwable) {
                Log.w(TAG, "Camera peek ($lensLabel) failed: ${err.message}")
                null to "Failed to capture $lensLabel camera: ${err.message}"
            } finally {
                runCatching { captureSession?.close() }
                runCatching { cameraDevice?.close() }
                runCatching { imageReader.close() }
                runCatching { executor.shutdownNow() }
                runCatching { thread.quitSafely() }
            }
        }

    internal fun computeJpegOrientation(
        sensorOrientation: Int,
        deviceRotationDegrees: Int,
        isFrontFacing: Boolean
    ): Int {
        val normDevice = ((deviceRotationDegrees % 360) + 360) % 360
        return if (isFrontFacing) {
            (sensorOrientation + normDevice) % 360
        } else {
            (sensorOrientation - normDevice + 360) % 360
        }
    }

    private fun resolveDisplayRotationDegrees(context: Context): Int = runCatching {
        @Suppress("DEPRECATION")
        val rot = (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
            ?.defaultDisplay
            ?.rotation
            ?: Surface.ROTATION_0
        when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }.getOrDefault(0)

    private fun findCameraId(manager: CameraManager, front: Boolean): String? = runCatching {
        val targetFacing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        manager.cameraIdList.firstOrNull { id ->
            val facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            facing == targetFacing
        }
    }.getOrNull()

    private fun normalizeJpeg(rawJpeg: ByteArray, maxDim: Int, horizontalFlip: Boolean = false): ByteArray {
        val bmp = BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size) ?: return rawJpeg
        val exifOrientation = runCatching {
            ExifInterface(ByteArrayInputStream(rawJpeg))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val transform = Matrix()
        var needsTransform = false
        when (exifOrientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> {
                transform.postScale(-1f, 1f); needsTransform = true
            }
            ExifInterface.ORIENTATION_ROTATE_180 -> {
                transform.postRotate(180f); needsTransform = true
            }
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                transform.postScale(1f, -1f); needsTransform = true
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                transform.postRotate(90f); transform.postScale(-1f, 1f); needsTransform = true
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> {
                transform.postRotate(90f); needsTransform = true
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                transform.postRotate(270f); transform.postScale(-1f, 1f); needsTransform = true
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> {
                transform.postRotate(270f); needsTransform = true
            }
        }
        if (horizontalFlip) {
            transform.postScale(-1f, 1f)
            needsTransform = true
        }

        val longest = maxOf(bmp.width, bmp.height)
        if (longest > maxDim) {
            val scale = maxDim.toFloat() / longest.toFloat()
            transform.postScale(scale, scale)
            needsTransform = true
        }

        val outBmp = if (needsTransform) {
            Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, transform, true).also {
                if (it !== bmp) bmp.recycle()
            }
        } else {
            bmp
        }

        val baos = ByteArrayOutputStream()
        outBmp.compress(Bitmap.CompressFormat.JPEG, 85, baos)
        outBmp.recycle()
        return baos.toByteArray()
    }
}

package com.velaris.air3.eyes

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import java.io.ByteArrayOutputStream
import kotlin.math.abs

/**
 * The glasses' camera through plain Camera2 (RayNeo documents Camera2 as standard on the X3 Pro).
 *
 * Frames arrive as YUV at about 640x480. For each one, [decide] gets the 32x32 luminance grid and
 * returns the soft-token budget to send it at (70, 140 or 280), or null to skip it. Only frames
 * that will be sent are turned into JPEG, so skipped frames cost almost nothing.
 *
 * Camera choice: the setting's camera id if given; otherwise the colour camera with the largest
 * sensor (the X3 Pro also has a VGA tracking camera, which is not the one he should look through).
 */
class EyesCamera(
    private val context: Context,
    private val cameraSetting: String,
    private val decide: (small: FloatArray, nowS: Double) -> Int?,
    private val onFrame: (jpeg: ByteArray, capturedAtMs: Long, softTokens: Int) -> Unit,
    private val onError: (String) -> Unit,
) {
    companion object {
        private const val TAG = "EyesCamera"
        private val WANT = Size(640, 480)
        private const val JPEG_QUALITY = 85
    }

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var rotation = 0
    @Volatile private var open = false

    @SuppressLint("MissingPermission")   // MainActivity asks for CAMERA before starting eyes
    fun start() {
        if (open) return
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = (try { pickCamera(manager) } catch (_: Exception) { null }) ?: run { onError("no camera found"); return }
        val chars = manager.getCameraCharacteristics(id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val size = map?.getOutputSizes(ImageFormat.YUV_420_888)
            ?.filter { it.width >= 320 }
            ?.minByOrNull { abs(it.width * it.height - WANT.width * WANT.height) } ?: WANT
        rotation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        Log.i(TAG, "camera $id at ${size.width}x${size.height}, sensor orientation $rotation")

        thread = HandlerThread("eyes-camera").also { it.start() }
        handler = Handler(thread!!.looper)
        reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3).apply {
            setOnImageAvailableListener({ r -> r.acquireLatestImage()?.use { handle(it) } }, handler)
        }
        open = true
        try {
            openCamera(manager, id)
        } catch (e: Exception) {   // CameraAccessException, SecurityException
            stop(); onError("camera: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(manager: CameraManager, id: String) {
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(cam: CameraDevice) {
                device = cam
                val surface = reader!!.surface
                @Suppress("DEPRECATION")   // the SessionConfiguration form needs API 28 executors; this works on 12
                cam.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (!open) { s.close(); return }
                        session = s
                        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(surface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        }.build()
                        try { s.setRepeatingRequest(req, null, handler) } catch (e: Exception) { this@EyesCamera.onError("camera: ${e.message}") }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) { this@EyesCamera.onError("camera would not start") }
                }, handler)
            }
            override fun onDisconnected(cam: CameraDevice) { cam.close(); device = null }
            override fun onError(cam: CameraDevice, error: Int) { cam.close(); device = null; this@EyesCamera.onError("camera error $error") }
        }, handler)
    }

    fun stop() {
        open = false
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        session = null; device = null; reader = null
        thread?.quitSafely(); thread = null; handler = null
    }

    private fun pickCamera(manager: CameraManager): String? {
        val ids = manager.cameraIdList.toList()
        if (cameraSetting != "auto" && cameraSetting in ids) return cameraSetting
        return ids.filter { id ->
            val c = manager.getCameraCharacteristics(id)
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val mono = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME)
            val yuv = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.YUV_420_888)?.isNotEmpty() == true
            yuv && !mono && c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_FRONT
        }.maxByOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                ?.let { it.width.toLong() * it.height } ?: 0L
        } ?: ids.firstOrNull()
    }

    private fun handle(image: Image) {
        if (!open) return
        val captured = SystemClock.elapsedRealtime()
        val y = image.planes[0]
        val small = lumaBlocks(y.buffer, image.width, image.height, y.rowStride, y.pixelStride)
        val tokens = decide(small, captured / 1000.0) ?: return
        val jpeg = try { toJpeg(image) } catch (e: Exception) { Log.w(TAG, "jpeg: ${e.message}"); return }
        onFrame(jpeg, captured, tokens)
    }

    private fun toJpeg(image: Image): ByteArray {
        val w = image.width; val h = image.height
        val nv21 = ByteArray(w * h * 3 / 2)
        val yp = image.planes[0]; val up = image.planes[1]; val vp = image.planes[2]
        val yb = yp.buffer; var o = 0
        for (row in 0 until h) {
            val base = row * yp.rowStride
            for (col in 0 until w) nv21[o++] = yb.get(base + col * yp.pixelStride)
        }
        val ub = up.buffer; val vb = vp.buffer
        for (row in 0 until h / 2) {
            for (col in 0 until w / 2) {
                nv21[o++] = vb.get(row * vp.rowStride + col * vp.pixelStride)
                nv21[o++] = ub.get(row * up.rowStride + col * up.pixelStride)
            }
        }
        val out = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), JPEG_QUALITY, out)
        if (rotation == 0) return out.toByteArray()
        // Sensor mounted sideways: turn the picture upright before he sees it. Unverified on the X3 Pro.
        val bmp = BitmapFactory.decodeByteArray(out.toByteArray(), 0, out.size())
        val upright = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
        val rotated = ByteArrayOutputStream()
        upright.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, rotated)
        bmp.recycle(); upright.recycle()
        return rotated.toByteArray()
    }
}

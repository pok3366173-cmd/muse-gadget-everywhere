package ai.muse.gadgeteverywhere

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import org.json.JSONObject
import java.io.File

/**
 * One photo without a screen of its own. The camera screen ([CameraActivity])
 * stays the visible route, with its preview and its own permission ask; this
 * is for the two places that already have the user's intent in hand: the
 * standby screen's camera button and the speech screen's "show Muse" words
 * (see [VisualAsk]). A short preview run on a throwaway surface lets the
 * exposure settle first, as a visible preview would. The photo lands in the
 * workspace's camera folder, where the camera screen saves and the chat
 * page's last-photo button already looks, and is announced the same way.
 */
object StandbyCamera {
    const val NO_CAMERA = "No camera on this device"
    const val NO_PERMISSION = "camera permission"
    const val FAILED = "Camera unavailable or capture failed. Try reopening this screen."

    private const val PREFS = "standby_camera"
    private const val KEY_FRONT = "front"
    private const val SETTLE_MS = 900L
    private const val TIMEOUT_MS = 8_000L

    /** The lens the standby camera button uses; the speech screen's photo uses the same one. */
    fun frontSelected(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_FRONT, false)

    fun setFrontSelected(context: Context, front: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_FRONT, front).apply()
    }

    /** The JPEG orientation of a still: the camera screen's arithmetic, with the front lens turning the other way. */
    fun jpegOrientation(sensor: Int, displayDegrees: Int, front: Boolean): Int =
        if (front) (sensor + displayDegrees) % 360 else (sensor - displayDegrees + 360) % 360

    /**
     * Takes one photo with the chosen lens and calls [done] on the main thread
     * with the saved file, or with null and one of the fixed error sentences.
     * Callers that can ask for the camera permission do so first; without it
     * this simply fails with [NO_PERMISSION].
     */
    fun capture(context: Context, front: Boolean, displayRotation: Int, done: (File?, String?) -> Unit) {
        val app = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        if (!app.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            main.post { done(null, NO_CAMERA) }
            return
        }
        if (app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            main.post { done(null, NO_PERMISSION) }
            return
        }
        val displayDegrees = when (displayRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val thread = HandlerThread("muse-standby-camera")
        thread.start()
        val worker = Handler(thread.looper)
        val capture = Capture(app, front, displayDegrees, worker, thread) { file, error ->
            main.post { done(file, error) }
        }
        worker.post { capture.start() }
    }

    private class Capture(
        private val app: Context,
        private val front: Boolean,
        private val displayDegrees: Int,
        private val worker: Handler,
        private val thread: HandlerThread,
        private val done: (File?, String?) -> Unit,
    ) {
        private var camera: CameraDevice? = null
        private var session: CameraCaptureSession? = null
        private var reader: ImageReader? = null
        private var dummy: SurfaceTexture? = null
        private var dummySurface: Surface? = null
        private var sensor = 0
        @Volatile private var finished = false

        fun start() {
            worker.postDelayed({ finish(null, FAILED) }, TIMEOUT_MS)
            try {
                val manager = app.getSystemService(CameraManager::class.java)
                val wanted = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
                val id = manager.cameraIdList.firstOrNull {
                    manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == wanted
                } ?: manager.cameraIdList.firstOrNull() ?: run { finish(null, NO_CAMERA); return }
                val info = manager.getCameraCharacteristics(id)
                sensor = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                val map = requireNotNull(info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP))
                val sizes = map.getOutputSizes(ImageFormat.JPEG)
                val size = sizes.filter { it.width <= 1920 && it.height <= 1920 }.maxByOrNull { it.width * it.height }
                    ?: sizes.minBy { it.width * it.height }
                reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2).apply {
                    setOnImageAvailableListener({ source -> onImage(source) }, worker)
                }
                // In the shape of the photo, as the camera screen sizes its preview.
                val texture = SurfaceTexture(0)
                val previews = map.getOutputSizes(SurfaceTexture::class.java).filter { it.width <= 1280 }
                val previewSize = previews.filter { it.width * size.height == it.height * size.width }
                    .ifEmpty { previews }.maxByOrNull { it.width * it.height }
                if (previewSize != null) texture.setDefaultBufferSize(previewSize.width, previewSize.height)
                dummy = texture
                dummySurface = Surface(texture)
                open(manager, id)
            } catch (_: Exception) {
                finish(null, FAILED)
            }
        }

        @SuppressLint("MissingPermission")   // capture() checked before this runs
        private fun open(manager: CameraManager, id: String) {
            try {
                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (finished) { device.close(); return }
                        camera = device
                        try {
                            device.createCaptureSession(listOfNotNull(dummySurface, reader?.surface),
                                object : CameraCaptureSession.StateCallback() {
                                    override fun onConfigured(value: CameraCaptureSession) {
                                        if (finished) { value.close(); return }
                                        session = value
                                        try {
                                            val preview = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                                addTarget(requireNotNull(dummySurface))
                                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                            }
                                            value.setRepeatingRequest(preview.build(), null, worker)
                                            worker.postDelayed({ takeStill() }, SETTLE_MS)
                                        } catch (_: Exception) { finish(null, FAILED) }
                                    }
                                    override fun onConfigureFailed(value: CameraCaptureSession) { finish(null, FAILED) }
                                }, worker)
                        } catch (_: Exception) { finish(null, FAILED) }
                    }
                    override fun onDisconnected(device: CameraDevice) { device.close(); finish(null, FAILED) }
                    override fun onError(device: CameraDevice, error: Int) { device.close(); finish(null, FAILED) }
                }, worker)
            } catch (_: Exception) {
                finish(null, FAILED)
            }
        }

        private fun takeStill() {
            if (finished) return
            try {
                val device = camera ?: run { finish(null, FAILED); return }
                val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(requireNotNull(reader).surface)
                    set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation(sensor, displayDegrees, front))
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                }
                requireNotNull(session).capture(request.build(), null, worker)
            } catch (_: Exception) {
                finish(null, FAILED)
            }
        }

        private fun onImage(source: ImageReader) {
            try {
                source.acquireLatestImage()?.use { image ->
                    if (finished) return@use
                    try {
                        val buffer = image.planes[0].buffer
                        require(buffer.remaining() <= 16 * 1024 * 1024)
                        val bytes = ByteArray(buffer.remaining()); buffer.get(bytes)
                        val relative = "camera/photo-${System.currentTimeMillis()}.jpg"
                        val file = DeviceBridge.workspaceFile(app, relative)
                        file.parentFile?.mkdirs()
                        file.writeBytes(bytes)
                        DeviceBridge.current?.emit("camera.captured", JSONObject().put("path", relative))
                        finish(file, null)
                    } catch (_: Exception) { finish(null, FAILED) }
                }
            } catch (_: IllegalStateException) { /* the reader closed while finishing */ }
        }

        private fun finish(file: File?, error: String?) {
            if (finished) return
            finished = true
            try { session?.close() } catch (_: Exception) { }
            try { camera?.close() } catch (_: Exception) { }
            try { reader?.close() } catch (_: Exception) { }
            try { dummySurface?.release() } catch (_: Exception) { }
            try { dummy?.release() } catch (_: Exception) { }
            session = null; camera = null; reader = null; dummySurface = null; dummy = null
            thread.quitSafely()
            done(file, error)
        }
    }
}

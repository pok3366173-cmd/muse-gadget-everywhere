package ai.muse.gadgeteverywhere

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Matrix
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
import android.util.Size
import android.view.Surface
import android.view.TextureView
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

    /**
     * A live preview of the chosen lens on a real [TextureView], for framing a
     * standby photo before taking it: the headless [capture] above cannot be
     * aimed. Same lens arithmetic, same photo sizes and the same save-and-
     * announce landing as the one-shot capture; the picture is fitted with
     * [PreviewFit], as the camera screen fits its own. One instance serves one
     * showing: [close] it and make another to change lenses. Callbacks arrive
     * on the main thread.
     */
    class Preview(context: Context) {
        private val app = context.applicationContext
        private val main = Handler(Looper.getMainLooper())
        private var thread: HandlerThread? = null
        private var worker: Handler? = null
        private var camera: CameraDevice? = null
        private var session: CameraCaptureSession? = null
        private var reader: ImageReader? = null
        private var surface: Surface? = null
        private var view: TextureView? = null
        private var previewSize: Size? = null
        private var sensor = 0
        private var displayDegrees = 0
        private var front = false
        @Volatile private var closed = false
        @Volatile private var capturing = false
        private var failed: (() -> Unit)? = null
        private var failedSent = false
        private var pending: ((File?, String?) -> Unit)? = null

        private val listener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                val handler = worker
                if (handler != null) handler.post { openOnWorker(texture, width, height) } else openOnWorker(texture, width, height)
            }
            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = fit(width, height)
            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { close(); return true }
            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
        }

        /** Shows the [front] (or back) lens on [view]; [failed] runs if the camera cannot be opened at all. */
        fun show(view: TextureView, front: Boolean, displayRotation: Int, failed: () -> Unit) {
            this.view = view
            this.front = front
            this.failed = failed
            displayDegrees = when (displayRotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            if (!app.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) ||
                app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                fail()
                return
            }
            val workerThread = HandlerThread("muse-standby-preview")
            workerThread.start()
            thread = workerThread
            worker = Handler(workerThread.looper)
            view.surfaceTextureListener = listener
            if (view.isAvailable) view.surfaceTexture?.let { texture ->
                val handler = worker
                if (handler != null) handler.post { openOnWorker(texture, view.width, view.height) } else openOnWorker(texture, view.width, view.height)
            }
        }

        private fun openOnWorker(texture: SurfaceTexture, width: Int, height: Int) {
            val worker = worker ?: return
            if (closed) return
            try {
                val manager = app.getSystemService(CameraManager::class.java)
                val wanted = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
                val id = manager.cameraIdList.firstOrNull {
                    manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == wanted
                } ?: manager.cameraIdList.firstOrNull() ?: run { fail(); return }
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
                val previews = map.getOutputSizes(SurfaceTexture::class.java).filter { it.width <= 1280 }
                previewSize = previews.filter { it.width * size.height == it.height * size.width }
                    .ifEmpty { previews }.maxByOrNull { it.width * it.height }
                previewSize?.let { texture.setDefaultBufferSize(it.width, it.height) }
                surface = Surface(texture)
                fit(width, height)
                openCamera(manager, id)
            } catch (_: Exception) { fail() }
        }

        @SuppressLint("MissingPermission")   // show() checked before this runs
        private fun openCamera(manager: CameraManager, id: String) {
            val worker = worker ?: return
            try {
                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (closed) { device.close(); return }
                        camera = device
                        try {
                            device.createCaptureSession(listOfNotNull(surface, reader?.surface),
                                object : CameraCaptureSession.StateCallback() {
                                    override fun onConfigured(value: CameraCaptureSession) {
                                        if (closed) { value.close(); return }
                                        session = value
                                        try {
                                            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                                addTarget(requireNotNull(surface))
                                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                            }
                                            value.setRepeatingRequest(request.build(), null, worker)
                                        } catch (_: Exception) { fail() }
                                    }
                                    override fun onConfigureFailed(value: CameraCaptureSession) { fail() }
                                }, worker)
                        } catch (_: Exception) { fail() }
                    }
                    override fun onDisconnected(device: CameraDevice) { device.close(); fail() }
                    override fun onError(device: CameraDevice, error: Int) { device.close(); fail() }
                }, worker)
            } catch (_: Exception) { fail() }
        }

        /** Stands the preview upright in its view, the camera screen's own fit. */
        private fun fit(width: Int, height: Int) {
            val size = previewSize ?: return
            val view = view ?: return
            val fit = PreviewFit.of(width, height, size.width, size.height, sensor, displayDegrees)
            val matrix = Matrix().apply {
                setScale(fit.scaleX, fit.scaleY, width / 2f, height / 2f)
                postRotate(fit.degrees.toFloat(), width / 2f, height / 2f)
            }
            main.post { if (!closed) view.setTransform(matrix) }
        }

        /** Takes the framed photo; [done] gets the saved file, or null with a fixed error sentence. */
        fun capture(done: (File?, String?) -> Unit) {
            val worker = worker
            val device = camera
            val active = session
            if (closed || capturing || worker == null || device == null || active == null) {
                main.post { done(null, FAILED) }
                return
            }
            capturing = true
            pending = done
            worker.post {
                try {
                    val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(requireNotNull(reader).surface)
                        set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation(sensor, displayDegrees, front))
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    }
                    active.capture(request.build(), null, worker)
                } catch (_: Exception) { deliver(null, FAILED) }
            }
        }

        private fun onImage(source: ImageReader) {
            try {
                source.acquireLatestImage()?.use { image ->
                    if (closed) return@use
                    try {
                        val buffer = image.planes[0].buffer
                        require(buffer.remaining() <= 16 * 1024 * 1024)
                        val bytes = ByteArray(buffer.remaining()); buffer.get(bytes)
                        val relative = "camera/photo-${System.currentTimeMillis()}.jpg"
                        val file = DeviceBridge.workspaceFile(app, relative)
                        file.parentFile?.mkdirs()
                        file.writeBytes(bytes)
                        DeviceBridge.current?.emit("camera.captured", JSONObject().put("path", relative))
                        deliver(file, null)
                    } catch (_: Exception) { deliver(null, FAILED) }
                }
            } catch (_: IllegalStateException) { /* the reader closed while closing */ }
        }

        private fun deliver(file: File?, error: String?) {
            val done = pending ?: return
            pending = null
            capturing = false
            main.post { done(file, error) }
        }

        private fun fail() {
            if (closed || failedSent) return
            failedSent = true
            val run = failed ?: return
            main.post { run() }
        }

        /** Releases the camera and its thread. A capture still waiting hears that it failed. */
        fun close() {
            if (closed) return
            closed = true
            deliver(null, FAILED)
            try { session?.close() } catch (_: Exception) { }
            try { camera?.close() } catch (_: Exception) { }
            try { reader?.close() } catch (_: Exception) { }
            try { surface?.release() } catch (_: Exception) { }
            session = null; camera = null; reader = null; surface = null
            thread?.quitSafely()
            thread = null; worker = null
        }
    }
}

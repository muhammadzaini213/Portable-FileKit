package id.filekit.app.ui

import android.annotation.SuppressLint
import android.content.Context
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
import kotlin.math.abs
import kotlin.math.min

/**
 * The back camera in a [TextureView], without any library: Camera2, with the screen held upright.
 * [start] needs the CAMERA permission; the caller asks for it first. Shared by the document
 * scanner and the code scanner.
 */
class CameraBox(
    context: Context,
    private val view: TextureView,
    private val onError: (String) -> Unit,
) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var photos: ImageReader? = null
    private var surface: Surface? = null
    private var preview = Size(1920, 1080)

    /** How far the sensor is turned from the upright screen, in degrees. */
    var sensorTurn = 90
        private set

    /** Whether pictures can be taken now. */
    val ready get() = session != null

    fun start() {
        if (thread != null) return
        thread = HandlerThread("camera").also { it.start() }
        handler = Handler(thread!!.looper)
        if (view.isAvailable) open()
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) { if (device == null) open() }
            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = fit()
            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
        }
    }

    fun stop() {
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { photos?.close() }
        surface?.release()
        session = null
        device = null
        photos = null
        surface = null
        thread?.quitSafely()
        thread = null
        handler = null
    }

    /** Takes a photo; [done] gets its JPEG bytes on the main thread. */
    fun takePicture(done: (ByteArray) -> Unit) {
        val session = session ?: return
        val device = device ?: return
        val reader = photos ?: return
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            val bytes = try {
                val buffer = image.planes[0].buffer
                ByteArray(buffer.remaining()).also { buffer.get(it) }
            } finally {
                image.close()
            }
            main.post { done(bytes) }
        }, handler)
        try {
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.JPEG_QUALITY, 95.toByte())
            }
            session.capture(request.build(), null, handler)
        } catch (e: Exception) {
            onError(e.message ?: e.javaClass.simpleName)
        }
    }

    @SuppressLint("MissingPermission")
    private fun open() {
        try {
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull() ?: return onError("no camera")
            val about = manager.getCameraCharacteristics(id)
            sensorTurn = about.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = about.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return onError("no camera sizes")
            val jpegs = map.getOutputSizes(ImageFormat.JPEG).orEmpty()
            // 12 MP is plenty for a page, and larger photos are slow to straighten on a phone.
            val photo = jpegs.filter { it.width.toLong() * it.height <= 13_000_000 }.maxByOrNull { it.width.toLong() * it.height }
                ?: jpegs.minByOrNull { it.width.toLong() * it.height } ?: return onError("no photo size")
            val ratio = photo.width.toDouble() / photo.height
            preview = map.getOutputSizes(SurfaceTexture::class.java).orEmpty()
                .filter { it.width <= 1920 && it.height <= 1440 }
                .sortedWith(compareBy<Size>({ abs(it.width.toDouble() / it.height - ratio) > 0.02 }, { -it.width.toLong() * it.height }))
                .firstOrNull() ?: Size(1280, 720)
            photos = ImageReader.newInstance(photo.width, photo.height, ImageFormat.JPEG, 2)
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    begin(camera)
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    device = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    device = null
                    main.post { onError("camera error $error") }
                }
            }, handler)
        } catch (e: Exception) {
            onError(e.message ?: e.javaClass.simpleName)
        }
    }

    @Suppress("DEPRECATION") // the session API of Android 9+ needs an executor and output configurations; this one works on 8 too
    private fun begin(camera: CameraDevice) {
        val texture = view.surfaceTexture ?: return
        texture.setDefaultBufferSize(preview.width, preview.height)
        val shown = Surface(texture).also { surface = it }
        val reader = photos ?: return
        main.post(::fit)
        camera.createCaptureSession(listOf(shown, reader.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (device == null) return s.close()
                session = s
                try {
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(shown)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }
                    s.setRepeatingRequest(request.build(), null, handler)
                } catch (e: Exception) {
                    main.post { onError(e.message ?: e.javaClass.simpleName) }
                }
            }
            override fun onConfigureFailed(s: CameraCaptureSession) {
                main.post { onError("the camera cannot start") }
            }
        }, handler)
    }

    /** Shows the whole picture, as large as it fits, without stretching it. */
    private fun fit() {
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        if (vw == 0f || vh == 0f) return
        val sideways = sensorTurn % 180 != 0
        val bw = (if (sideways) preview.height else preview.width).toFloat()
        val bh = (if (sideways) preview.width else preview.height).toFloat()
        val scale = min(vw / bw, vh / bh)
        view.setTransform(Matrix().apply { setScale(bw * scale / vw, bh * scale / vh, vw / 2, vh / 2) })
    }
}

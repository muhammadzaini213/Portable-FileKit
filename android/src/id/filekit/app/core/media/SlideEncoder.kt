package id.filekit.app.core.media

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.SystemClock
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Writes a video of still pictures: each picture is drawn with OpenGL ES onto the encoder's
 * input surface, and every frame gets its own time, so no picture is ever converted to YUV by
 * hand. H.264 in MP4, or VP9 (VP8 where there is none) in WebM. Not thread-safe: one thread
 * calls everything.
 */
internal class SlideEncoder(
    private val width: Int,
    private val height: Int,
    webm: Boolean,
    dest: File,
    private val check: () -> Unit,
) {
    private val encoder: MediaCodec
    private val surface: Surface
    private var muxer: MediaMuxer? = null
    /** GL reads the corners from here while it draws. */
    private var corners: FloatBuffer? = null
    private var released = false
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var texture = 0
    private var track = -1
    private var started = false
    private var wrote = false
    private val info = MediaCodec.BufferInfo()

    /** The encoder's format, with its codec data, once the first frame is out. */
    var format: MediaFormat? = null
        private set

    init {
        val mimes = if (webm) listOf(MediaFormat.MIMETYPE_VIDEO_VP9, MediaFormat.MIMETYPE_VIDEO_VP8) else listOf(MediaFormat.MIMETYPE_VIDEO_AVC)
        var made: Pair<MediaCodec, Surface>? = null
        var why = ""
        for (mime in mimes) {
            var codec: MediaCodec? = null
            try {
                codec = MediaCodec.createEncoderByType(mime)
                codec.configure(MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, (width.toLong() * height * FramePlan.SLIDESHOW_FPS * 0.07).toInt().coerceIn(500_000, 20_000_000))
                    setInteger(MediaFormat.KEY_FRAME_RATE, FramePlan.SLIDESHOW_FPS)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val input = codec.createInputSurface()
                codec.start()
                made = codec to input
                break
            } catch (e: Exception) {
                why = "$mime at ${width}x$height: ${e.message ?: e.javaClass.simpleName}"
                try { codec?.release() } catch (_: Exception) { }
            }
        }
        val (codec, input) = made ?: throw MediaUnsupported("no video encoder for $why")
        encoder = codec
        surface = input
        muxer = try {
            MediaMuxer(dest.absolutePath, if (webm) MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (e: Exception) {
            release()
            throw MediaUnreadable("cannot write video: ${e.message ?: e.javaClass.simpleName}")
        }
        try {
            setUpEgl()
            setUpGl()
        } catch (e: Exception) {
            release()
            throw if (e is MediaUnsupported) e else MediaUnsupported("OpenGL: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** The picture of the next frames: [width] × [height]. */
    fun show(picture: Bitmap) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, picture, 0)
        glCheck("texture")
    }

    /** One frame of the picture, at [timeUs]. */
    fun frame(timeUs: Long) {
        check()
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        glCheck("draw")
        EGLExt.eglPresentationTimeANDROID(display, window, timeUs * 1000)
        if (!EGL14.eglSwapBuffers(display, window)) throw MediaUnsupported("eglSwapBuffers: ${EGL14.eglGetError()}")
        drain(false)
    }

    fun finish() {
        encoder.signalEndOfInputStream()
        drain(true)
        if (!wrote) throw MediaUnreadable("no video frames were written")
        try {
            muxer!!.stop()
        } catch (e: Exception) {
            throw MediaUnreadable("cannot finish video: ${e.message ?: e.javaClass.simpleName}")
        }
        started = false
    }

    fun release() {
        if (released) return
        released = true
        if (display != EGL14.EGL_NO_DISPLAY) {
            if (program != 0) GLES20.glDeleteProgram(program)
            if (texture != 0) GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
            display = EGL14.EGL_NO_DISPLAY
        }
        try { encoder.stop() } catch (_: Exception) { }
        try { encoder.release() } catch (_: Exception) { }
        try { surface.release() } catch (_: Exception) { }
        if (started) try { muxer?.stop() } catch (_: Exception) { }
        try { muxer?.release() } catch (_: Exception) { }
        muxer = null
    }

    /** Hands what the encoder made to the muxer; at the [end], until the last piece. */
    private fun drain(all: Boolean) = try {
        pump(all)
    } catch (e: IllegalStateException) {
        // An encoder that refuses the size says so only now.
        throw MediaUnsupported("video encoder at ${width}x$height: ${e.message ?: e.javaClass.simpleName}")
    }

    private fun pump(end: Boolean) {
        var idle = SystemClock.uptimeMillis()
        while (true) {
            check()
            val index = encoder.dequeueOutputBuffer(info, if (end) 10_000L else 0L)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!end) return
                    if (SystemClock.uptimeMillis() - idle > 20_000) throw MediaUnsupported("video encoder stalled")
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!started) {
                        format = encoder.outputFormat
                        track = muxer!!.addTrack(encoder.outputFormat)
                        muxer!!.start()
                        started = true
                    }
                }
                index >= 0 -> {
                    idle = SystemClock.uptimeMillis()
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (info.size > 0 && !config && started) {
                        val buffer = encoder.getOutputBuffer(index)!!
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        muxer!!.writeSampleData(track, buffer, info)
                        wrote = true
                    }
                    encoder.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    private fun setUpEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) throw MediaUnsupported("no EGL display")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) throw MediaUnsupported("EGL cannot start")
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val found = IntArray(1)
        if (!EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, found, 0) || found[0] == 0) {
            throw MediaUnsupported("no EGL configuration for video")
        }
        val config = configs[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        if (context == EGL14.EGL_NO_CONTEXT) throw MediaUnsupported("no EGL context: ${EGL14.eglGetError()}")
        window = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (window == EGL14.EGL_NO_SURFACE) throw MediaUnsupported("no EGL surface: ${EGL14.eglGetError()}")
        if (!EGL14.eglMakeCurrent(display, window, window, context)) throw MediaUnsupported("eglMakeCurrent: ${EGL14.eglGetError()}")
    }

    private fun setUpGl() {
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VERTEX))
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT))
        GLES20.glLinkProgram(program)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        if (linked[0] == 0) throw MediaUnsupported("OpenGL program: ${GLES20.glGetProgramInfoLog(program)}")
        GLES20.glUseProgram(program)
        // The top row of a bitmap is the first row of the texture: t = 0 at the top of the picture.
        val corners = floats(-1f, -1f, 0f, 1f, 1f, -1f, 1f, 1f, -1f, 1f, 0f, 0f, 1f, 1f, 1f, 0f).also { this.corners = it }
        val position = GLES20.glGetAttribLocation(program, "aPosition")
        val coordinate = GLES20.glGetAttribLocation(program, "aTexture")
        corners.position(0)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 16, corners)
        GLES20.glEnableVertexAttribArray(position)
        corners.position(2)
        GLES20.glVertexAttribPointer(coordinate, 2, GLES20.GL_FLOAT, false, 16, corners)
        GLES20.glEnableVertexAttribArray(coordinate)
        val names = IntArray(1)
        GLES20.glGenTextures(1, names, 0)
        texture = names[0]
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uPicture"), 0)
        glCheck("set up")
    }

    private fun shader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) throw MediaUnsupported("OpenGL shader: ${GLES20.glGetShaderInfoLog(shader)}")
        return shader
    }

    private fun floats(vararg values: Float): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(values); position(0) }

    private fun glCheck(what: String) {
        val error = GLES20.glGetError()
        if (error != GLES20.GL_NO_ERROR) throw MediaUnsupported("OpenGL $what: error $error")
    }

    private companion object {
        const val EGL_RECORDABLE_ANDROID = 0x3142
        const val VERTEX = """
            attribute vec4 aPosition;
            attribute vec2 aTexture;
            varying vec2 vTexture;
            void main() {
                gl_Position = aPosition;
                vTexture = aTexture;
            }
        """
        const val FRAGMENT = """
            precision mediump float;
            varying vec2 vTexture;
            uniform sampler2D uPicture;
            void main() {
                gl_FragColor = texture2D(uPicture, vTexture);
            }
        """
    }
}

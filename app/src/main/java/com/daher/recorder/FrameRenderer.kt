package com.daher.recorder

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Stands between the screen and the encoder. The screen draws into [input]; the GPU copies each frame to
 * the encoder with an even timestamp from [FramePacer]. The frame never passes through the CPU.
 */
class FrameRenderer(private val target: Surface, private val spec: VideoSpec, private val onError: (Exception) -> Unit) {
    lateinit var input: Surface
        private set

    /** Frames per second now; lower than asked for if the encoder could not keep up. */
    val fps get() = pacer.fps

    /** True if the frame rate was lowered because of the battery. */
    @Volatile
    var batteryLimited = false
        private set

    fun limitForBattery() {
        handler.post {
            if (pacer.fps > BATTERY_FPS) {
                batteryLimited = true
                pacer.slowTo(BATTERY_FPS)
            }
        }
    }

    private val pacer = FramePacer(spec.fps)
    private val load = LoadMonitor()
    private val thread = HandlerThread("frame-renderer", Process.THREAD_PRIORITY_URGENT_DISPLAY)
    private val handler: Handler
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private lateinit var texture: SurfaceTexture
    private var matrixLocation = 0
    private val matrix = FloatArray(16)
    private var hasFrame = false
    private var paused = false
    private var failed = false
    private var frames = 0

    /** A still screen sends no frames; repeat the last one so that the video keeps moving. */
    private val repeatLast = Runnable { guarded { draw(System.nanoTime()) } }

    init {
        thread.start()
        handler = Handler(thread.looper)
        var problem: Exception? = null
        runAndWait {
            try {
                setUp()
            } catch (e: Exception) {
                problem = e
                tearDown()
            }
        }
        problem?.let {
            thread.quitSafely()
            throw it
        }
    }

    private fun setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "No EGL display" }
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8, // Unused, but some old encoders only accept RGBA.
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, count, 0)
        val config = checkNotNull(configs[0]) { "No recordable EGL configuration" }
        val contextVersion = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextVersion, 0)
        surface = EGL14.eglCreateWindowSurface(display, config, target, intArrayOf(EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) {
            "EGL error ${EGL14.eglGetError()}"
        }

        val program = createProgram()
        GLES20.glUseProgram(program)
        matrixLocation = GLES20.glGetUniformLocation(program, "matrix")
        GLES20.glViewport(0, 0, spec.width, spec.height)
        val corners = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val vertices = ByteBuffer.allocateDirect(corners.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        vertices.put(corners).position(0)
        val position = GLES20.glGetAttribLocation(program, "position")
        GLES20.glEnableVertexAttribArray(position)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, vertices)

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val kind = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        GLES20.glBindTexture(kind, ids[0])
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        texture = SurfaceTexture(ids[0])
        texture.setDefaultBufferSize(spec.width, spec.height)
        texture.setOnFrameAvailableListener({ guarded { onFrame() } }, handler)
        input = Surface(texture)
    }

    private fun onFrame() {
        texture.updateTexImage() // Always take the frame, so the screen never waits for the encoder.
        hasFrame = true
        val now = System.nanoTime()
        // Normally the time the frame was composed. Some devices leave it empty or use another clock.
        val composed = texture.timestamp
        draw(if (now - composed in 0..MAX_FRAME_AGE_NS) composed else now)
    }

    private fun draw(timeNs: Long) {
        if (paused || failed || !hasFrame) return
        handler.removeCallbacks(repeatLast)
        handler.postDelayed(repeatLast, REPEAT_AFTER_MS)
        val placedNs = pacer.place(timeNs)
        if (placedNs < 0) return

        val startNs = System.nanoTime()
        texture.getTransformMatrix(matrix)
        GLES20.glUniformMatrix4fv(matrixLocation, 1, false, matrix, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        EGLExt.eglPresentationTimeANDROID(display, surface, placedNs)
        // Blocks while the encoder has no free input buffer.
        check(EGL14.eglSwapBuffers(display, surface)) { "EGL error ${EGL14.eglGetError()}" }
        frames++

        val endNs = System.nanoTime()
        if (load.onFrame(endNs, endNs - startNs, 1_000_000_000L / pacer.fps)) {
            val lower = VideoSpecs.nextLowerRate(pacer.fps) ?: return
            Log.w(TAG, "The encoder cannot keep up with ${pacer.fps} fps, continuing with $lower")
            pacer.slowTo(lower)
        }
    }

    fun pause() = runAndWait {
        paused = true
        handler.removeCallbacks(repeatLast)
    }

    fun resume() = runAndWait { paused = false }

    /** Draws the last frame once more, so the video lasts until [endNs], and frees the GPU objects. */
    fun finish(endNs: Long) {
        runAndWait {
            guarded { draw(endNs) }
            handler.removeCallbacks(repeatLast)
            Log.i(TAG, "$frames frames, finished at ${pacer.fps} fps")
            tearDown()
        }
        thread.quitSafely()
    }

    private fun tearDown() {
        failed = true // Ignores callbacks that are still waiting.
        if (::texture.isInitialized) {
            texture.setOnFrameAvailableListener(null)
            input.release()
            texture.release()
        }
        if (display == EGL14.EGL_NO_DISPLAY) return
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
    }

    private fun guarded(action: () -> Unit) {
        if (failed) return
        try {
            action()
        } catch (e: RuntimeException) {
            failed = true
            onError(e)
        }
    }

    private fun runAndWait(action: () -> Unit) {
        val done = CountDownLatch(1)
        handler.post {
            action()
            done.countDown()
        }
        if (!done.await(10, TimeUnit.SECONDS)) Log.e(TAG, "The renderer is stuck")
    }

    private fun createProgram(): Int {
        fun shader(type: Int, source: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, source)
            GLES20.glCompileShader(id)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "Shader: ${GLES20.glGetShaderInfoLog(id)}" }
            return id
        }
        val id = GLES20.glCreateProgram()
        GLES20.glAttachShader(id, shader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER))
        GLES20.glAttachShader(id, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER))
        GLES20.glLinkProgram(id)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "Program: ${GLES20.glGetProgramInfoLog(id)}" }
        return id
    }

    private companion object {
        const val TAG = "FrameRenderer"
        const val BATTERY_FPS = 30
        const val EGL_RECORDABLE_ANDROID = 0x3142
        const val REPEAT_AFTER_MS = 100L
        const val MAX_FRAME_AGE_NS = 500_000_000L
        const val VERTEX_SHADER = """
            attribute vec4 position;
            uniform mat4 matrix;
            varying vec2 coordinate;
            void main() {
                gl_Position = position;
                coordinate = (matrix * vec4(position.xy * 0.5 + 0.5, 0.0, 1.0)).xy;
            }"""
        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            varying highp vec2 coordinate;
            #else
            varying vec2 coordinate;
            #endif
            uniform samplerExternalOES image;
            void main() { gl_FragColor = texture2D(image, coordinate); }"""
    }
}

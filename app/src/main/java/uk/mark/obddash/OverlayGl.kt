package uk.mark.obddash

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Burns the dash cam's data strip (time, speed, revs…) into the video itself.
 *
 * Camera -> [cameraSurface] (a SurfaceTexture) -> drawn with OpenGL onto the recorder's input surface,
 * turned the right way up, with the latest strip from [setOverlay] drawn along the bottom.
 * So the saved MP4 shows the data in any player, and needs no rotation flag.
 */
class OverlayGl(
    private val encoder: Surface,
    val outW: Int,
    val outH: Int,
    private val camW: Int,
    private val camH: Int,
    /** How far to turn the camera picture (clockwise, degrees) so it comes out upright. */
    private val rotation: Int,
) {
    private val thread = HandlerThread("dashcam-gl").apply { start() }
    private val h = Handler(thread.looper)

    private var display = EGL14.EGL_NO_DISPLAY
    private var context = EGL14.EGL_NO_CONTEXT
    private var eglSurface = EGL14.EGL_NO_SURFACE
    private var camTex = 0
    private var ovTex = 0
    private var camProg = 0
    private var ovProg = 0
    private var st: SurfaceTexture? = null
    private var camSurface: Surface? = null

    /** Where the camera sends its frames. */
    val cameraSurface: Surface get() = camSurface ?: throw IllegalStateException("not started")

    /** Only draw into the recorder once it has started. */
    @Volatile var encoding = false
    @Volatile private var pending: Bitmap? = null
    private var hasOverlay = false

    private val texM = FloatArray(16)
    private val rotM = FloatArray(16)
    private val mvp = FloatArray(16)
    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val fullQuad = quad(-1f, 1f, floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
    private var ovQuad = fullQuad

    /** Sets everything up on the GL thread; throws if this phone's GL won't do it (caller falls back). */
    fun start() {
        val latch = CountDownLatch(1)
        var err: Throwable? = null
        h.post {
            try { setup() } catch (t: Throwable) { err = t }
            latch.countDown()
        }
        if (!latch.await(3, TimeUnit.SECONDS)) err = RuntimeException("GL set-up timed out")
        err?.let { release(); throw it }
    }

    /** New data strip; drawn from the next frame on. Width should be [outW]. */
    fun setOverlay(b: Bitmap) {
        pending = b
    }

    private fun setup() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0) { "eglChooseConfig" }
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        eglSurface = EGL14.eglCreateWindowSurface(display, configs[0], encoder, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface" }
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent" }

        val t = IntArray(2)
        GLES20.glGenTextures(2, t, 0)
        camTex = t[0]; ovTex = t[1]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
        texParams(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ovTex)
        texParams(GLES20.GL_TEXTURE_2D)

        camProg = program(VERTEX, FRAG_OES)
        ovProg = program(VERTEX, FRAG_2D)

        // Turn the picture: rotate the texture coordinates about the middle.
        Matrix.setIdentityM(rotM, 0)
        Matrix.translateM(rotM, 0, 0.5f, 0.5f, 0f)
        Matrix.rotateM(rotM, 0, rotation.toFloat(), 0f, 0f, 1f)
        Matrix.translateM(rotM, 0, -0.5f, -0.5f, 0f)

        val s = SurfaceTexture(camTex)
        s.setDefaultBufferSize(camW, camH)
        s.setOnFrameAvailableListener({ draw() }, h)
        st = s
        camSurface = Surface(s)
    }

    private fun draw() {
        val s = st ?: return
        try { s.updateTexImage() } catch (_: Exception) { return }
        if (!encoding) return
        try {
            s.getTransformMatrix(texM)
            Matrix.multiplyMM(mvp, 0, texM, 0, rotM, 0)
            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glDisable(GLES20.GL_BLEND)
            drawQuad(camProg, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex, mvp, fullQuad)

            val b = pending
            if (b != null) {
                pending = null
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ovTex)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0)
                // Strip along the bottom, as tall as the picture is (bitmap row 0 at the top).
                val top = -1f + 2f * b.height / outH
                ovQuad = quad(-1f, top, floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))
                hasOverlay = true
            }
            if (hasOverlay) {
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                drawQuad(ovProg, GLES20.GL_TEXTURE_2D, ovTex, identity, ovQuad)
            }
            EGLExt.eglPresentationTimeANDROID(display, eglSurface, System.nanoTime())
            EGL14.eglSwapBuffers(display, eglSurface)
        } catch (_: Exception) {}
    }

    private fun drawQuad(prog: Int, target: Int, tex: Int, m: FloatArray, buf: FloatBuffer) {
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, tex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "sTex"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTex"), 1, false, m, 0)
        val aPos = GLES20.glGetAttribLocation(prog, "aPos")
        val aUv = GLES20.glGetAttribLocation(prog, "aUv")
        buf.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, buf)
        GLES20.glEnableVertexAttribArray(aPos)
        buf.position(2)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, buf)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)
    }

    /** Stops drawing and frees everything (waits up to a second for the GL thread). */
    fun release() {
        encoding = false
        val latch = CountDownLatch(1)
        val posted = h.post {
            try { st?.setOnFrameAvailableListener(null) } catch (_: Exception) {}
            try { camSurface?.release() } catch (_: Exception) {}
            try { st?.release() } catch (_: Exception) {}
            st = null; camSurface = null
            try {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglReleaseThread()
                    EGL14.eglTerminate(display)
                }
            } catch (_: Exception) {}
            display = EGL14.EGL_NO_DISPLAY; context = EGL14.EGL_NO_CONTEXT; eglSurface = EGL14.EGL_NO_SURFACE
            latch.countDown()
        }
        if (posted) try { latch.await(1, TimeUnit.SECONDS) } catch (_: Exception) {}
        thread.quitSafely()
    }

    private fun texParams(target: Int) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun shader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(s)
            GLES20.glDeleteShader(s)
            throw RuntimeException("shader: $log")
        }
        return s
    }

    private fun program(vs: String, fs: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("link: " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        /** Quad from the bottom of the frame (y = -1) up to [top], with texture coords for its 4 corners
         *  (bottom-left, bottom-right, top-left, top-right). Interleaved x, y, u, v. */
        private fun quad(bottom: Float, top: Float, uv: FloatArray): FloatBuffer {
            val d = floatArrayOf(
                -1f, bottom, uv[0], uv[1],
                 1f, bottom, uv[2], uv[3],
                -1f, top,    uv[4], uv[5],
                 1f, top,    uv[6], uv[7],
            )
            return ByteBuffer.allocateDirect(d.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(d); position(0) }
        }

        private const val VERTEX = """
            uniform mat4 uTex;
            attribute vec4 aPos;
            attribute vec4 aUv;
            varying vec2 vUv;
            void main() {
                gl_Position = aPos;
                vUv = (uTex * aUv).xy;
            }
        """

        private const val FRAG_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vUv;
            uniform samplerExternalOES sTex;
            void main() { gl_FragColor = texture2D(sTex, vUv); }
        """

        private const val FRAG_2D = """
            precision mediump float;
            varying vec2 vUv;
            uniform sampler2D sTex;
            void main() { gl_FragColor = texture2D(sTex, vUv); }
        """
    }
}

package com.jastasma.filmcam

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Renders the camera feed through the current film-sim LUT, plus vignette and
 * animated grain, so the viewfinder matches the baked JPEG.
 */
class PreviewRenderer(
    private val view: GLSurfaceView,
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit,
) : GLSurfaceView.Renderer {

    @Volatile var surfaceTexture: SurfaceTexture? = null
        private set

    private var program = 0
    private var camTex = 0
    private var lutTex = 0
    private val texMatrix = FloatArray(16)
    private var pendingLut: ByteBuffer? = null
    private var lastLut: ByteBuffer? = null
    @Volatile private var grain = 0f
    @Volatile private var vignette = 0f
    private var viewW = 1
    private var viewH = 1

    private val quad: FloatBuffer = floatBuffer(
        // x, y, u, v
        -1f, -1f, 0f, 0f,
        1f, -1f, 1f, 0f,
        -1f, 1f, 0f, 1f,
        1f, 1f, 1f, 1f,
    )

    fun setSim(sim: FilmSim, grainOn: Boolean) {
        val n = FilmSim.LUT_SIZE
        val lut = sim.lut()
        // Texture layout: width = N*N (blue slices side by side), height = N (green)
        val buf = ByteBuffer.allocateDirect(n * n * n * 4).order(ByteOrder.nativeOrder())
        for (g in 0 until n) for (b in 0 until n) for (r in 0 until n) {
            val i = ((b * n + g) * n + r) * 3
            buf.put((lut[i] * 255f + 0.5f).toInt().coerceIn(0, 255).toByte())
            buf.put((lut[i + 1] * 255f + 0.5f).toInt().coerceIn(0, 255).toByte())
            buf.put((lut[i + 2] * 255f + 0.5f).toInt().coerceIn(0, 255).toByte())
            buf.put(255.toByte())
        }
        buf.position(0)
        grain = if (grainOn) sim.grain else 0f
        vignette = sim.vignette
        view.queueEvent { pendingLut = buf }
    }

    fun setGrain(sim: FilmSim, on: Boolean) { grain = if (on) sim.grain else 0f }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        program = buildProgram(VERTEX, FRAGMENT)

        val ids = IntArray(2)
        GLES20.glGenTextures(2, ids, 0)
        camTex = ids[0]; lutTex = ids[1]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        // identity LUT until a sim is set
        val n = FilmSim.LUT_SIZE
        val id = ByteBuffer.allocateDirect(n * n * n * 4).order(ByteOrder.nativeOrder())
        for (g in 0 until n) for (b in 0 until n) for (r in 0 until n) {
            id.put((r * 255 / (n - 1)).toByte()); id.put((g * 255 / (n - 1)).toByte())
            id.put((b * 255 / (n - 1)).toByte()); id.put(255.toByte())
        }
        id.position(0)
        uploadLut(pendingLut ?: lastLut ?: id)
        pendingLut = null

        surfaceTexture?.release()
        val st = SurfaceTexture(camTex)
        st.setOnFrameAvailableListener { view.requestRender() }
        surfaceTexture = st
        view.post { onSurfaceTextureReady(st) }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewW = width; viewH = height
        GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        pendingLut?.let { uploadLut(it); pendingLut = null }
        val st = surfaceTexture ?: return
        try {
            st.updateTexImage()
        } catch (e: RuntimeException) {
            return // surface abandoned during rebinding
        }
        st.getTransformMatrix(texMatrix)

        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        val aPos = GLES20.glGetAttribLocation(program, "aPos")
        val aTex = GLES20.glGetAttribLocation(program, "aTex")
        quad.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aPos)
        quad.position(2)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aTex)

        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTexMatrix"), 1, false, texMatrix, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uCam"), 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uLut"), 1)

        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uLutSize"), FilmSim.LUT_SIZE.toFloat())
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uGrain"), grain)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uVignette"), vignette)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uTime"),
            (SystemClock.uptimeMillis() % 100000L) / 1000f)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uRes"), viewW.toFloat(), viewH.toFloat())

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aTex)
    }

    private fun uploadLut(buf: ByteBuffer) {
        val n = FilmSim.LUT_SIZE
        lastLut = buf
        buf.position(0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, n * n, n, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
    }

    fun release() {
        surfaceTexture?.release()
        surfaceTexture = null
    }

    companion object {
        private fun floatBuffer(vararg v: Float): FloatBuffer =
            ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                .apply { put(v); position(0) }

        private fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw RuntimeException("Shader: " + GLES20.glGetShaderInfoLog(s))
            return s
        }

        private fun buildProgram(vs: String, fs: String): Int {
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(p)
            return p
        }

        private const val VERTEX = """
attribute vec4 aPos;
attribute vec4 aTex;
uniform mat4 uTexMatrix;
varying vec2 vTex;
varying vec2 vPos;
void main() {
    gl_Position = aPos;
    vTex = (uTexMatrix * aTex).xy;
    vPos = aPos.xy;
}
"""

        private const val FRAGMENT = """
#extension GL_OES_EGL_image_external : require
precision highp float;
uniform samplerExternalOES uCam;
uniform sampler2D uLut;
uniform float uLutSize;
uniform float uGrain;
uniform float uVignette;
uniform float uTime;
uniform vec2 uRes;
varying vec2 vTex;
varying vec2 vPos;

vec3 applyLut(vec3 c) {
    float n = uLutSize;
    float bz = c.b * (n - 1.0);
    float b0 = floor(bz);
    float b1 = min(b0 + 1.0, n - 1.0);
    float f = bz - b0;
    float x = (c.r * (n - 1.0) + 0.5) / (n * n);
    float y = (c.g * (n - 1.0) + 0.5) / n;
    vec3 s0 = texture2D(uLut, vec2(x + b0 / n, y)).rgb;
    vec3 s1 = texture2D(uLut, vec2(x + b1 / n, y)).rgb;
    return mix(s0, s1, f);
}

float hash(vec2 p) {
    p = fract(p * vec2(443.897, 441.423));
    p += dot(p, p.yx + 19.19);
    return fract((p.x + p.y) * p.x);
}

void main() {
    vec3 c = clamp(texture2D(uCam, vTex).rgb, 0.0, 1.0);
    c = applyLut(c);

    float r = length(vPos) / 1.41421356;
    float t = clamp((r - 0.3) / 0.7, 0.0, 1.0);
    c *= 1.0 - uVignette * t * t * (3.0 - 2.0 * t);

    if (uGrain > 0.0) {
        float Y = dot(c, vec3(0.2126, 0.7152, 0.0722));
        vec2 px = floor(gl_FragCoord.xy / max(1.0, uRes.x / 1100.0));
        float nz = hash(px + fract(uTime) * 91.7) * 2.0 - 1.0;
        c += nz * uGrain * 0.12 * (0.25 + 3.0 * Y * (1.0 - Y));
    }
    gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
"""
    }
}

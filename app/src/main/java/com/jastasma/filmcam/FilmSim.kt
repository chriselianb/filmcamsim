package com.jastasma.filmcam

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.*

/**
 * One film simulation. All parameters come from assets/sims.json.
 *
 * Pipeline (per colour, input sRGB 0..1):
 *  1. sRGB -> linear, exposure + white balance
 *  2. 3x3 colour matrix (sensor / CCD "crosstalk")
 *  3. highlight shoulder (knee) -> soft or hard clip
 *  4. linear -> sRGB, per-channel gamma
 *  5. S-curve (separate shadow / highlight contrast) + output levels
 *  6. hue-band hue shift & saturation (or monochrome channel mix)
 *  7. split toning (shadow / highlight tint)
 *
 * The function is baked into a 33^3 3D LUT that is used by BOTH the live GPU
 * preview and the full-resolution CPU JPEG render, so what you see is what you get.
 */
class FilmSim(
    val id: String,
    val name: String,
    val camera: String,
    val tag: String,
    private val exposure: Float,
    private val wb: FloatArray,
    private val matrix: FloatArray,
    private val knee: Float,
    private val gamma: FloatArray,
    private val pivot: Float,
    private val shadowContrast: Float,
    private val highlightContrast: Float,
    private val black: Float,
    private val white: Float,
    private val saturation: Float,
    private val satRolloff: Float,
    private val bandSat: FloatArray,
    private val bandHue: FloatArray,
    private val shadowTint: FloatArray,
    private val highlightTint: FloatArray,
    val mono: Boolean,
    private val monoWeights: FloatArray,
    val grain: Float,
    val vignette: Float,
    val dateStamp: Boolean,
) {
    @Volatile private var cachedLut: FloatArray? = null

    fun lut(): FloatArray = cachedLut ?: buildLut().also { cachedLut = it }

    /** LUT layout: index = ((b * N + g) * N + r) * 3 */
    private fun buildLut(): FloatArray {
        val n = LUT_SIZE
        val out = FloatArray(n * n * n * 3)
        val tmp = FloatArray(3)
        var i = 0
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            tmp[0] = r / (n - 1f); tmp[1] = g / (n - 1f); tmp[2] = b / (n - 1f)
            process(tmp)
            out[i++] = tmp[0]; out[i++] = tmp[1]; out[i++] = tmp[2]
        }
        return out
    }

    /** In-place transform of an sRGB triple. */
    fun process(c: FloatArray) {
        val expMul = 2f.pow(exposure)
        // 1. linearise + exposure + WB
        val l0 = s2l(c[0]) * expMul * wb[0]
        val l1 = s2l(c[1]) * expMul * wb[1]
        val l2 = s2l(c[2]) * expMul * wb[2]
        // 2. matrix
        var r = max(0f, matrix[0] * l0 + matrix[1] * l1 + matrix[2] * l2)
        var g = max(0f, matrix[3] * l0 + matrix[4] * l1 + matrix[5] * l2)
        var b = max(0f, matrix[6] * l0 + matrix[7] * l1 + matrix[8] * l2)
        // 3. shoulder
        r = shoulder(r); g = shoulder(g); b = shoulder(b)
        // 4. display + per channel gamma
        r = l2s(r).coerceIn(0f, 1f).pow(gamma[0])
        g = l2s(g).coerceIn(0f, 1f).pow(gamma[1])
        b = l2s(b).coerceIn(0f, 1f).pow(gamma[2])
        // 5. tone curve + levels
        r = black + (white - black) * curve(r)
        g = black + (white - black) * curve(g)
        b = black + (white - black) * curve(b)

        // 6. colour
        if (mono) {
            val ws = monoWeights[0] + monoWeights[1] + monoWeights[2]
            val y = (r * monoWeights[0] + g * monoWeights[1] + b * monoWeights[2]) / ws
            r = y; g = y; b = y
        } else {
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
            val dl = mx - mn + 1e-9f
            var h = when {
                mx - mn < 1e-6f -> 0f
                mx == r -> (((g - b) / dl) % 6f + 6f) % 6f
                mx == g -> (b - r) / dl + 2f
                else -> (r - g) / dl + 4f
            }
            if (h >= 6f) h -= 6f
            val i0 = floor(h).toInt().mod(6); val i1 = (i0 + 1) % 6
            val t = h - floor(h)
            val sat = bandSat[i0] * (1 - t) + bandSat[i1] * t
            val hue = Math.toRadians((bandHue[i0] * (1 - t) + bandHue[i1] * t).toDouble()).toFloat()

            // rotate chroma around the grey axis
            val mean = (r + g + b) / 3f
            val vr = r - mean; val vg = g - mean; val vb = b - mean
            val inv3 = 1f / sqrt(3f)
            val kr = (vb - vg) * inv3; val kg = (vr - vb) * inv3; val kb = (vg - vr) * inv3
            val cs = cos(hue); val sn = sin(hue)
            r = mean + vr * cs + kr * sn
            g = mean + vg * cs + kg * sn
            b = mean + vb * cs + kb * sn

            val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
            val roT = ((y - 0.75f) / 0.25f).coerceIn(0f, 1f)
            val s = saturation * sat * (1f - satRolloff * roT * roT)
            r = y + (r - y) * s; g = y + (g - y) * s; b = y + (b - y) * s
        }
        // 7. split tone
        val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
        val sw = (1 - y) * (1 - y); val hw = y * y
        c[0] = (r + shadowTint[0] * sw + highlightTint[0] * hw).coerceIn(0f, 1f)
        c[1] = (g + shadowTint[1] * sw + highlightTint[1] * hw).coerceIn(0f, 1f)
        c[2] = (b + shadowTint[2] * sw + highlightTint[2] * hw).coerceIn(0f, 1f)
    }

    private fun shoulder(x: Float): Float =
        if (knee >= 1f) min(x, 1f)
        else if (x > knee) knee + (1 - knee) * (1 - exp(-(x - knee) / (1 - knee)))
        else x

    private fun curve(x: Float): Float =
        if (x < pivot) pivot * (x / pivot).pow(shadowContrast)
        else 1 - (1 - pivot) * ((1 - x) / (1 - pivot)).pow(highlightContrast)

    companion object {
        const val LUT_SIZE = 33

        fun s2l(x: Float) = if (x <= 0.04045f) x / 12.92f else ((x + 0.055f) / 1.055f).pow(2.4f)
        fun l2s(x: Float) = if (x <= 0.0031308f) x * 12.92f else 1.055f * max(x, 0f).pow(1f / 2.4f) - 0.055f

        fun loadAll(ctx: Context): List<FilmSim> {
            val txt = ctx.assets.open("sims.json").bufferedReader().use { it.readText() }
            val arr = JSONArray(txt)
            return (0 until arr.length()).map { parse(arr.getJSONObject(it)) }
        }

        private fun JSONObject.f(k: String, d: Float) = if (has(k)) getDouble(k).toFloat() else d
        private fun JSONObject.fa(k: String, d: FloatArray): FloatArray {
            if (!has(k)) return d
            val a = getJSONArray(k)
            return FloatArray(a.length()) { a.getDouble(it).toFloat() }
        }

        private fun parse(o: JSONObject) = FilmSim(
            id = o.getString("id"),
            name = o.getString("name"),
            camera = o.optString("camera", ""),
            tag = o.optString("tag", o.getString("name").take(3).uppercase()),
            exposure = o.f("exposure", 0f),
            wb = o.fa("wb", floatArrayOf(1f, 1f, 1f)),
            matrix = o.fa("matrix", floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)),
            knee = o.f("knee", 0.8f),
            gamma = o.fa("gamma", floatArrayOf(1f, 1f, 1f)),
            pivot = o.f("pivot", 0.45f),
            shadowContrast = o.f("shadowContrast", 1f),
            highlightContrast = o.f("highlightContrast", 1f),
            black = o.f("black", 0f),
            white = o.f("white", 1f),
            saturation = o.f("saturation", 1f),
            satRolloff = o.f("satRolloff", 0.3f),
            bandSat = o.fa("bandSat", FloatArray(6) { 1f }),
            bandHue = o.fa("bandHue", FloatArray(6)),
            shadowTint = o.fa("shadowTint", FloatArray(3)),
            highlightTint = o.fa("highlightTint", FloatArray(3)),
            mono = o.optBoolean("mono", false),
            monoWeights = o.fa("monoWeights", floatArrayOf(0.299f, 0.587f, 0.114f)),
            grain = o.f("grain", 0f),
            vignette = o.f("vignette", 0f),
            dateStamp = o.optBoolean("dateStamp", false),
        )
    }
}

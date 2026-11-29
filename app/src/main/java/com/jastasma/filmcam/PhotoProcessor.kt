package com.jastasma.filmcam

import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Bakes a film simulation into a full-resolution JPEG and saves it to the gallery. */
object PhotoProcessor {

    data class Options(val grain: Boolean, val dateStamp: Boolean, val mirror: Boolean)
    data class Result(val uri: Uri, val thumbnail: Bitmap)

    suspend fun process(
        ctx: Context, jpeg: ByteArray, rotationDegrees: Int, sim: FilmSim, opt: Options
    ): Result {
        // 1. decode + rotate
        var bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size,
            BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inMutable = true })
            ?: error("Could not decode camera JPEG")
        if (rotationDegrees != 0 || opt.mirror) {
            val m = Matrix().apply {
                postRotate(rotationDegrees.toFloat())
                if (opt.mirror) postScale(-1f, 1f)
            }
            val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (r !== bmp) bmp.recycle()
            bmp = r
        }
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        if (!bmp.isMutable) {
            bmp.recycle()
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }

        // 2. LUT + vignette + grain, multi-threaded by row bands
        val lut = sim.lut()
        val grainAmt = if (opt.grain) sim.grain else 0f
        val noise = if (grainAmt > 0f) NoiseField(w, h, Random().nextLong()) else null
        val bands = Runtime.getRuntime().availableProcessors().coerceIn(2, 8) * 2
        coroutineScope {
            (0 until bands).map { band ->
                async(Dispatchers.Default) {
                    val y0 = h * band / bands; val y1 = h * (band + 1) / bands
                    renderRows(px, w, h, y0, y1, lut, sim.vignette, grainAmt, noise)
                }
            }.awaitAll()
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)

        // 3. date stamp
        if (opt.dateStamp) drawDateStamp(bmp)

        // 4. encode + EXIF + save
        val time = System.currentTimeMillis()
        val name = "FILMCAM_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(time)) +
                "_" + sim.tag + ".jpg"
        val tmp = File(ctx.cacheDir, name)
        FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        writeExif(tmp, sim, w, h, time)

        val thumb = Bitmap.createScaledBitmap(bmp, 240, 240 * h / w, true)
        bmp.recycle()
        val uri = saveToGallery(ctx, tmp, name, time)
        tmp.delete()
        return Result(uri, thumb)
    }

    // ---------------------------------------------------------------- pixel work

    private val toCoord = FloatArray(256) { it / 255f * (FilmSim.LUT_SIZE - 1) }

    private fun renderRows(
        px: IntArray, w: Int, h: Int, y0: Int, y1: Int, lut: FloatArray,
        vignette: Float, grain: Float, noise: NoiseField?
    ) {
        val n = FilmSim.LUT_SIZE
        val dR = 3; val dG = n * 3; val dB = n * n * 3
        val out = FloatArray(3)
        val invDiag = 1f / sqrt(2f)
        for (y in y0 until y1) {
            val py = (y + 0.5f) / h * 2f - 1f
            var idx = y * w
            for (x in 0 until w) {
                val c = px[idx]
                val a = c ushr 24
                // --- tetrahedral 3D LUT interpolation
                val fr0 = toCoord[(c shr 16) and 0xFF]
                val fg0 = toCoord[(c shr 8) and 0xFF]
                val fb0 = toCoord[c and 0xFF]
                val ir = min(fr0.toInt(), n - 2); val ig = min(fg0.toInt(), n - 2); val ib = min(fb0.toInt(), n - 2)
                val fr = fr0 - ir; val fg = fg0 - ig; val fb = fb0 - ib
                val c000 = ((ib * n + ig) * n + ir) * 3
                val c111 = c000 + dR + dG + dB
                for (k in 0 until 3) {
                    val v000 = lut[c000 + k]; val v111 = lut[c111 + k]
                    out[k] = if (fr > fg) {
                        if (fg > fb) {        // r > g > b
                            val v100 = lut[c000 + dR + k]; val v110 = lut[c000 + dR + dG + k]
                            v000 + fr * (v100 - v000) + fg * (v110 - v100) + fb * (v111 - v110)
                        } else if (fr > fb) { // r > b > g
                            val v100 = lut[c000 + dR + k]; val v101 = lut[c000 + dR + dB + k]
                            v000 + fr * (v100 - v000) + fb * (v101 - v100) + fg * (v111 - v101)
                        } else {              // b > r > g
                            val v001 = lut[c000 + dB + k]; val v101 = lut[c000 + dR + dB + k]
                            v000 + fb * (v001 - v000) + fr * (v101 - v001) + fg * (v111 - v101)
                        }
                    } else {
                        if (fb > fg) {        // b > g > r
                            val v001 = lut[c000 + dB + k]; val v011 = lut[c000 + dG + dB + k]
                            v000 + fb * (v001 - v000) + fg * (v011 - v001) + fr * (v111 - v011)
                        } else if (fb > fr) { // g > b > r
                            val v010 = lut[c000 + dG + k]; val v011 = lut[c000 + dG + dB + k]
                            v000 + fg * (v010 - v000) + fb * (v011 - v010) + fr * (v111 - v011)
                        } else {              // g > r > b
                            val v010 = lut[c000 + dG + k]; val v110 = lut[c000 + dR + dG + k]
                            v000 + fg * (v010 - v000) + fr * (v110 - v010) + fb * (v111 - v110)
                        }
                    }
                }
                var r = out[0]; var g = out[1]; var b = out[2]

                // --- vignette
                if (vignette > 0f) {
                    val pxn = (x + 0.5f) / w * 2f - 1f
                    val rr = sqrt(pxn * pxn + py * py) * invDiag
                    val t = ((rr - 0.3f) / 0.7f).coerceIn(0f, 1f)
                    val v = 1f - vignette * t * t * (3f - 2f * t)
                    r *= v; g *= v; b *= v
                }
                // --- luminance-weighted film grain
                if (noise != null) {
                    val yl = 0.2126f * r + 0.7152f * g + 0.0722f * b
                    val d = noise.sample(x, y) * grain * 0.12f * (0.25f + 3f * yl * (1f - yl))
                    r += d; g += d; b += d
                }
                px[idx] = (a shl 24) or (to8(r) shl 16) or (to8(g) shl 8) or to8(b)
                idx++
            }
        }
    }

    private fun to8(v: Float): Int = (v * 255f + 0.5f).toInt().coerceIn(0, 255)

    /**
     * Smooth value noise in [-1, 1]. Grain "size" scales with image resolution so a
     * 50 MP shot has the same visual grain as a 12 MP one.
     */
    private class NoiseField(w: Int, h: Int, seed: Long) {
        private val cell = max(1f, min(w, h) / 1500f)
        private val gw = (w / cell).toInt() + 2
        private val gh = (h / cell).toInt() + 2
        private val grid = FloatArray(gw * gh).also {
            val rnd = Random(seed)
            for (i in it.indices) it[i] = rnd.nextFloat() * 2f - 1f
        }

        fun sample(x: Int, y: Int): Float {
            val gx = x / cell; val gy = y / cell
            val ix = gx.toInt(); val iy = gy.toInt()
            val tx = gx - floor(gx); val ty = gy - floor(gy)
            val i = iy * gw + ix
            val a = grid[i]; val b = grid[i + 1]; val c = grid[i + gw]; val d = grid[i + gw + 1]
            // re-normalise variance lost by interpolation when cells are large
            val v = (a + (b - a) * tx) * (1 - ty) + (c + (d - c) * tx) * ty
            return if (cell > 1f) v * 1.4f else v
        }
    }

    // ---------------------------------------------------------------- date stamp

    private fun drawDateStamp(bmp: Bitmap) {
        val canvas = Canvas(bmp)
        val text = SimpleDateFormat("''yy MM dd", Locale.US).format(Date())
        val size = min(bmp.width, bmp.height) * 0.045f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = size
            color = Color.rgb(255, 138, 30)
            letterSpacing = 0.08f
        }
        val glow = Paint(paint).apply {
            color = Color.argb(150, 255, 90, 0)
            maskFilter = BlurMaskFilter(size * 0.35f, BlurMaskFilter.Blur.NORMAL)
        }
        val tw = paint.measureText(text)
        val x = bmp.width - tw - size * 1.4f
        val y = bmp.height - size * 1.3f
        canvas.drawText(text, x, y, glow)
        canvas.drawText(text, x, y, paint)
    }

    // ---------------------------------------------------------------- output

    private fun writeExif(file: File, sim: FilmSim, w: Int, h: Int, time: Long) {
        try {
            val exif = ExifInterface(file)
            val dt = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(time))
            exif.setAttribute(ExifInterface.TAG_MAKE, "FilmCam")
            exif.setAttribute(ExifInterface.TAG_MODEL, "${sim.name} (${sim.camera})")
            exif.setAttribute(ExifInterface.TAG_SOFTWARE, "FilmCam 1.0 — ${sim.name}")
            exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, "Film simulation: ${sim.name}")
            exif.setAttribute(ExifInterface.TAG_DATETIME, dt)
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dt)
            exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, dt)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            exif.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, w.toString())
            exif.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, h.toString())
            exif.saveAttributes()
        } catch (_: Exception) { /* EXIF is best-effort */ }
    }

    private fun saveToGallery(ctx: Context, file: File, name: String, time: Long): Uri {
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.DATE_TAKEN, time)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/FilmCam")
            values.put(MediaStore.Images.Media.IS_PENDING, 1)
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore insert failed")
            resolver.openOutputStream(uri)!!.use { os -> file.inputStream().use { it.copyTo(os) } }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "FilmCam")
            dir.mkdirs()
            val dest = File(dir, name)
            file.copyTo(dest, overwrite = true)
            @Suppress("DEPRECATION")
            values.put(MediaStore.Images.Media.DATA, dest.absolutePath)
            return resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: Uri.fromFile(dest)
        }
    }
}

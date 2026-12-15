package mygo_core.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import mygo_core.ui.LyricsShareLayout as L

/**
 * A lyric card's QR code in the manner of Instagram's: no tile, the code drawn straight on the
 * card in a gradient running from its bottom-left to its top-right, with round dots and rounded
 * finders ([LyricsShareQrMarks]). The gradient is the album's own: an analogous sweep of hues
 * around the cover's seed color (or the card palette's, without a cover), made vivid enough to
 * read as a gradient; a gray cover gets a near-neutral one.
 *
 * The card is the code's ground, so polarity follows it: dark ink on a light card, light ink on
 * a dark one (inverted codes, which Google Lens / ML Kit, iOS and WeChat read). Each
 * gradient stop keeps its hue but is darkened or lightened until it holds [CONTRAST] against the
 * card's actual pixels under the code (sampled), so the code scans through recompression and
 * downscaling while keeping as much color as the ground allows.
 */
internal object LyricsShareQr {
    /** The smallest module (px) that still scans from a recompressed card (up to 49 a side). */
    const val MODULE_MIN = 4
    /** Ink to ground contrast for every gradient stop. */
    const val CONTRAST = 5.0
    /** Ground sampling step (px) over the code's square. */
    private const val SAMPLE_STEP = 3
    /** The sweep: hue offsets (degrees) of the stops around the seed, bottom-left to top-right. */
    val SWEEP = doubleArrayOf(-40.0, 0.0, 40.0)
    /** Chroma bounds for a colorful seed (vivid but in gamut), and the cap for a gray one. */
    private const val CHROMA_MIN = 0.11
    private const val CHROMA_MAX = 0.19
    private const val CHROMA_MONO = 0.025

    /** The gradient's stops, from the code's bottom-left to its top-right. */
    data class Style(val stops: IntArray)

    /**
     * Whole pixels per module, as large as keeps the code no bigger than the cover (at least 1):
     * 6..7px for usual titles, 5px for long ones. The card's padding is its clear ground.
     */
    fun modulePx(size: Int): Int = max(1, floor(L.COVER / size).toInt())

    /** The drawn code's side (px). */
    fun side(size: Int): Float = (modulePx(size) * size).toFloat()

    /**
     * The stops for a card: seed is the album's color (cover seed, else the palette's), dark a
     * dark card that gets light ink, grounds the colors the code sits on (its
     * square's darkest and lightest sampled pixels). Each stop keeps its hue and chroma and moves
     * only in lightness until it holds [CONTRAST] on every ground.
     */
    fun style(seed: AlbumColorMath.Seed, dark: Boolean, grounds: List<Int>): Style {
        val chroma = if (seed.monochrome) min(seed.c, CHROMA_MONO) else (seed.c * 1.4).coerceIn(CHROMA_MIN, CHROMA_MAX)
        val start = if (dark) 0.82 else 0.42
        return Style(IntArray(SWEEP.size) { i ->
            val hue = ((seed.h + if (seed.monochrome) 0.0 else SWEEP[i]) % 360.0 + 360.0) % 360.0
            AlbumColorMath.ensureContrast(AlbumColorMath.Lch(start, chroma, hue), grounds, CONTRAST, lighter = dark)
        })
    }

    /** The album's seed: the cover's when there is one, else the card palette's (top) color. */
    fun seed(cover: Bitmap?, paletteTop: Int): AlbumColorMath.Seed {
        if (cover != null && !cover.isRecycled) {
            val small = Bitmap.createScaledBitmap(cover, 48, 48, true)
            val px = IntArray(48 * 48)
            small.getPixels(px, 0, 48, 0, 0, 48, 48)
            if (small !== cover) small.recycle()
            AlbumColorMath.extractSeed(px)?.let { return it }
        }
        val lch = AlbumColorMath.toLch(paletteTop or L.BLACK)
        return AlbumColorMath.Seed(lch.l, lch.c, lch.h, monochrome = lch.c < 0.02)
    }

    /** The darkest and lightest opaque pixels of pixels (row-major, width w) inside [x0, x1) x [y0, y1). */
    fun extremes(pixels: IntArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int, step: Int = SAMPLE_STEP): List<Int> {
        var dark = L.WHITE
        var light = L.BLACK
        var dl = 2.0
        var ll = -1.0
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val p = pixels[y * w + x] or L.BLACK
                val l = AlbumColorMath.relativeLuminance(p)
                if (l < dl) { dl = l; dark = p }
                if (l > ll) { ll = l; light = p }
                x += step
            }
            y += step
        }
        return listOf(dark, light)
    }

    /** Draws the code onto out (through canvas) with its bottom-right corner at (right, bottom). */
    fun draw(canvas: Canvas, out: Bitmap, size: Int, modules: List<Boolean>, right: Float, bottom: Float, dark: Boolean, seed: AlbumColorMath.Seed) {
        val m = modulePx(size).toFloat()
        val side = side(size)
        val ox = floor(right - side)
        val oy = floor(bottom - side)
        val x0 = ox.toInt().coerceIn(0, out.width - 1)
        val y0 = oy.toInt().coerceIn(0, out.height - 1)
        val w = (side.toInt()).coerceAtMost(out.width - x0)
        val h = (side.toInt()).coerceAtMost(out.height - y0)
        val pixels = IntArray(w * h)
        out.getPixels(pixels, 0, w, x0, y0, w, h)
        val style = style(seed, dark, extremes(pixels, w, 0, 0, w, h))
        val ink = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        ink.shader = LinearGradient(ox, oy + side, ox + side, oy, style.stops, null, Shader.TileMode.CLAMP)
        LyricsShareQrMarks.draw(canvas, size, modules, ox, oy, m, ink)
    }
}

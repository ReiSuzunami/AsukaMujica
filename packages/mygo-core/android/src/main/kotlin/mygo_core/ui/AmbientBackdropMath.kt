package mygo_core.ui

import android.graphics.RenderEffect
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow

/**
 * The ambient backdrop's arithmetic as plain JVM code: the separable box blur
 * (API 24–30's whole blur, API 31+'s pre-blur under RenderEffect), the
 * artwork / legibility alphas for a scrim strength, and the contrast-safe
 * artwork alphas, checked against the backdrop as it is actually composed
 * (gradient, tint, both crossfade layers, veiled edges and the veil-free
 * band) for every foreground role drawn over it.
 */
object AmbientBackdropMath {
    /** The decoded artwork is a square this many px on a side (16 KiB). */
    const val SAMPLE_MAX_DIM_PX = 64
    /** API 24–30: the whole blur, on the 64px square (two separable passes). */
    const val LEGACY_BLUR_RADIUS = 6
    /** API 31+: a light pre-blur so RenderEffect's upscaled result has no blocky texels. */
    const val PRE_BLUR_RADIUS = 2
    /** API 31+: the hardware blur's visual radius over the full-size, upscaled artwork (px). */
    const val RENDER_EFFECT_RADIUS_PX = 48f
    /**
     * API 31+: the blur layers are laid out at 1/DOWNSCALE of the backdrop
     * and scaled back up, so the GPU blurs 64× fewer pixels for the same look.
     */
    const val DOWNSCALE = 8
    /** API 31+: RenderEffect's radius on a downscaled layer ([RENDER_EFFECT_RADIUS_PX] once scaled up). */
    const val DOWNSCALED_RENDER_EFFECT_RADIUS_PX = RENDER_EFFECT_RADIUS_PX / DOWNSCALE
    /** Samples across a crossfade at which [crossfadeScaleTable] checks the joint composite. */
    const val CROSSFADE_TABLE_STEPS = 8
    /** The scrim strength at which the artwork reaches its quietest (lyrics / queue). */
    const val SCRIM_FULL = 0.55f
    const val CROSSFADE_MS = 320L
    const val BLUR_CACHE_CAPACITY = 8

    // Artwork alpha at scrim 0 → at SCRIM_FULL.
    const val DARK_ART_ALPHA = 0.58f
    const val DARK_ART_ALPHA_SCRIMMED = 0.34f
    const val LIGHT_ART_ALPHA = 0.36f
    const val LIGHT_ART_ALPHA_SCRIMMED = 0.20f

    /** The legibility veil's strongest edge (its bottom edge at the full scrim). */
    const val MAX_VEIL_ALPHA = 0.70f
    /** Gradient positions (bgTop → bgBottom) sampled for the wash's pixels. */
    private const val WASH_SAMPLES = 4

    /** 0..1 progress toward the full scrim (NaN / negative → 0). */
    fun scrimProgress(scrimStrength: Float): Float =
        if (scrimStrength.isNaN()) 0f else (scrimStrength / SCRIM_FULL).coerceIn(0f, 1f)

    /** The nominal artwork alpha for a scrim strength (linear between the two stops, clamped beyond them). */
    fun artworkAlpha(dark: Boolean, scrimStrength: Float): Float {
        val t = scrimProgress(scrimStrength)
        return if (dark) {
            DARK_ART_ALPHA + (DARK_ART_ALPHA_SCRIMMED - DARK_ART_ALPHA) * t
        } else {
            LIGHT_ART_ALPHA + (LIGHT_ART_ALPHA_SCRIMMED - LIGHT_ART_ALPHA) * t
        }
    }

    /** The legibility gradient's (top edge, bottom edge) alphas toward bgBottom for a scrim strength. */
    fun legibilityAlphas(scrimStrength: Float): FloatArray =
        floatArrayOf(legibilityTopAlpha(scrimStrength), legibilityBottomAlpha(scrimStrength))

    /** [legibilityAlphas]' top edge, allocation-free (the veil reads it every scrim frame). */
    fun legibilityTopAlpha(scrimStrength: Float): Float = 0.30f + 0.15f * scrimProgress(scrimStrength)

    /** [legibilityAlphas]' bottom edge, allocation-free. */
    fun legibilityBottomAlpha(scrimStrength: Float): Float = 0.50f + 0.20f * scrimProgress(scrimStrength)

    /** A downscaled blur layer's side for a backdrop side of fullPx (rounded up, at least 1). */
    fun downscaledSide(fullPx: Int): Int = max(1, (fullPx + DOWNSCALE - 1) / DOWNSCALE)

    /** The scale bringing a layerPx side back to exactly fullPx (no seam at the right / bottom edge). */
    fun upscale(fullPx: Int, layerPx: Int): Float = if (fullPx <= 0 || layerPx <= 0) 1f else fullPx.toFloat() / layerPx

    /** The radial tint's alpha: a breath of the accent, never a wash. */
    fun tintAlpha(dark: Boolean): Float = if (dark) 0.10f else 0.08f

    fun crossfadeMs(reduceMotion: Boolean): Long = if (reduceMotion) 0L else CROSSFADE_MS

    /**
     * A separable box blur of radius on a w×h ARGB image (edges clamped),
     * each iteration a horizontal then a vertical pass (two iterations
     * approach a Gaussian). Returns a new array; radius <= 0 copies.
     */
    fun boxBlur(src: IntArray, w: Int, h: Int, radius: Int, iterations: Int = 2): IntArray {
        if (w <= 0 || h <= 0) return IntArray(0)
        require(src.size >= w * h) { "pixels" }
        val a = src.copyOf(w * h)
        if (radius <= 0 || iterations <= 0) return a
        val b = IntArray(w * h)
        repeat(iterations) {
            pass(a, b, w, h, radius, horizontal = true)
            pass(b, a, w, h, radius, horizontal = false)
        }
        return a
    }

    private fun pass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val lines = if (horizontal) h else w
        val len = if (horizontal) w else h
        val step = if (horizontal) 1 else w
        val div = 2 * r + 1
        val half = div / 2
        for (line in 0 until lines) {
            val base = if (horizontal) line * w else line
            var sa = 0
            var sr = 0
            var sg = 0
            var sb = 0
            for (i in -r..r) {
                val p = src[base + i.coerceIn(0, len - 1) * step]
                sa += p ushr 24
                sr += (p shr 16) and 0xFF
                sg += (p shr 8) and 0xFF
                sb += p and 0xFF
            }
            for (i in 0 until len) {
                dst[base + i * step] = (((sa + half) / div) shl 24) or (((sr + half) / div) shl 16) or
                    (((sg + half) / div) shl 8) or ((sb + half) / div)
                val out = src[base + (i - r).coerceIn(0, len - 1) * step]
                val inn = src[base + (i + r + 1).coerceIn(0, len - 1) * step]
                sa += (inn ushr 24) - (out ushr 24)
                sr += ((inn shr 16) and 0xFF) - ((out shr 16) and 0xFF)
                sg += ((inn shr 8) and 0xFF) - ((out shr 8) and 0xFF)
                sb += (inn and 0xFF) - (out and 0xFF)
            }
        }
    }

    /** The (brightest, darkest) opaque pixels by relative luminance (black and white for none). */
    fun tones(pixels: IntArray): IntArray {
        var bright = 0xFF000000.toInt()
        var dark = 0xFFFFFFFF.toInt()
        var lb = -1.0
        var ld = 2.0
        for (p in pixels) {
            if ((p ushr 24) < 128) continue
            val l = AlbumColorMath.relativeLuminance(p)
            if (l > lb) {
                lb = l
                bright = p
            }
            if (l < ld) {
                ld = l
                dark = p
            }
        }
        return intArrayOf(bright or (0xFF shl 24), dark or (0xFF shl 24))
    }

    // ---- contrast over the composed backdrop ----------------------------------------------------------

    /** One foreground role drawn over the backdrop: its color, the alpha it is drawn at, and the ratio it keeps. */
    class TextRole(val color: Int, val alpha: Float, val minRatio: Double)

    /**
     * The roles drawn over the backdrop for an onSurface / onSurfaceVariant
     * pair: the active synced line and primary text (onSurface, 7:1),
     * unsynced lyrics (onSurface at 0.88, 4.5:1), secondary text
     * (onSurfaceVariant, 4.5:1) and the active credit line (onSurface at
     * 0.72, 3:1). Inactive synced lines (0.52 / 0.34) are depth of field and
     * deliberately recede.
     */
    fun textRoles(onSurface: Int, onSurfaceVariant: Int): List<TextRole> = listOf(
        TextRole(onSurface, LyricsController.ALPHA_ACTIVE, AlbumColorMath.TEXT_STRONG),
        TextRole(onSurface, LyricsController.ALPHA_UNSYNCED, AlbumColorMath.TEXT_MIN),
        TextRole(onSurfaceVariant, 1f, AlbumColorMath.TEXT_MIN),
        TextRole(onSurface, LyricsController.ALPHA_CREDIT_ACTIVE, AlbumColorMath.NON_TEXT_MIN),
    )

    private val neutralRoles = arrayOfNulls<AlbumColorMath.Roles>(2)

    /**
     * Every foreground role that may be drawn over a dark / light backdrop:
     * the album palettes' least contrasting onSurface / onSurfaceVariant (the
     * neutral palette's: synthesis only ever pushes them further from the
     * wash) and the shell theme's own live pair.
     */
    fun worstCaseTextRoles(dark: Boolean, themeOnSurface: Int, themeOnSurfaceVariant: Int): List<TextRole> {
        val i = if (dark) 1 else 0
        val n = neutralRoles[i] ?: AlbumColorMath.neutral(dark).also { neutralRoles[i] = it }
        return textRoles(n.onSurface, n.onSurfaceVariant) + textRoles(themeOnSurface, themeOnSurfaceVariant)
    }

    /**
     * The backdrop as composed under and over the artwork: the wash's pixels
     * (the bgTop → bgBottom gradient sampled along its length, each with and
     * without the accent tint at its peak alpha), the veil drawn over the
     * artwork toward bgBottom (0 in the veil-free middle band, up to
     * [MAX_VEIL_ALPHA] at the edges), and the roles drawn on top.
     */
    class Surface(val washes: IntArray, val veil: Int, val veilAlphas: FloatArray, val roles: List<TextRole>)

    fun surface(bgTop: Int, bgBottom: Int, tint: Int, tintAlpha: Float, roles: List<TextRole>): Surface {
        val top = bgTop or (0xFF shl 24)
        val bottom = bgBottom or (0xFF shl 24)
        val washes = IntArray(2 * (WASH_SAMPLES + 1))
        for (i in 0..WASH_SAMPLES) {
            val g = AlbumColorMath.compositeOver(bottom, i.toDouble() / WASH_SAMPLES, top)
            washes[2 * i] = g
            washes[2 * i + 1] = AlbumColorMath.compositeOver(tint or (0xFF shl 24), tintAlpha.toDouble(), g)
        }
        return Surface(washes, bottom, floatArrayOf(0f, MAX_VEIL_ALPHA / 2f, MAX_VEIL_ALPHA), roles)
    }

    /** sRGB channel → linear light (WCAG 2.1), tabulated: the checks run per animation frame. */
    private val LINEAR = DoubleArray(256) {
        val c = it / 255.0
        if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    /** WCAG 2.1 relative luminance (equal to [AlbumColorMath.relativeLuminance], tabulated). */
    fun luminance(argb: Int): Double =
        0.2126 * LINEAR[(argb shr 16) and 0xFF] + 0.7152 * LINEAR[(argb shr 8) and 0xFF] + 0.0722 * LINEAR[argb and 0xFF]

    /**
     * Whether every role keeps its ratio on every pixel the backdrop can show
     * with spots (opaque colors, bottom layer first) drawn at alphas over each
     * wash pixel, under each veil alpha.
     */
    fun passes(surface: Surface, spots: IntArray, alphas: FloatArray): Boolean {
        for (wash in surface.washes) {
            var x = wash
            for (i in spots.indices) {
                if (alphas[i] > 0f) x = AlbumColorMath.compositeOver(spots[i] or (0xFF shl 24), alphas[i].toDouble(), x)
            }
            for (v in surface.veilAlphas) {
                val bg = if (v > 0f) AlbumColorMath.compositeOver(surface.veil, v.toDouble(), x) else x
                val lb = luminance(bg)
                for (role in surface.roles) {
                    val lf = luminance(AlbumColorMath.compositeOver(role.color or (0xFF shl 24), role.alpha.toDouble(), bg))
                    if ((max(lf, lb) + 0.05) / (minOf(lf, lb) + 0.05) < role.minRatio) return false
                }
            }
        }
        return true
    }

    /**
     * The largest artwork alpha (0..upTo, in 0.01 steps) such that the
     * cover's brightest and darkest spots, at that alpha and at every lower
     * one (a fade passes through them all), keep every role over the composed
     * backdrop; 0 when there are no tones or the wash itself fails. upTo (the
     * mode's highest nominal alpha) bounds the work: nothing above it shows.
     */
    fun contrastSafeCap(tones: IntArray, surface: Surface, upTo: Float = 1f): Float {
        if (tones.isEmpty()) return 0f
        val one = IntArray(1)
        val alpha = FloatArray(1)
        val last = ceil(upTo.coerceIn(0f, 1f) * 100f - 1e-3f).toInt()
        for (step in 0..last) {
            alpha[0] = step / 100f
            for (t in tones) {
                one[0] = t
                if (!passes(surface, one, alpha)) return ((step - 1).coerceAtLeast(0)) / 100f
            }
        }
        return last / 100f
    }

    /**
     * A crossfade's shared scale (0..1, in 0.05 steps) for two layers drawn
     * at bottomAlpha and topAlpha: the largest at which every pairing of
     * their spots, at that scale and every lower one, keeps every role over
     * the composed backdrop (a bright cover leaving under a bright one
     * arriving included). 1 when only one layer shows.
     */
    fun crossfadeScale(bottomTones: IntArray, bottomAlpha: Float, topTones: IntArray, topAlpha: Float, surface: Surface): Float {
        if (bottomAlpha <= 0f || topAlpha <= 0f) return 1f
        if (bottomTones.isEmpty() || topTones.isEmpty()) return 0f
        val spots = IntArray(2)
        val alphas = FloatArray(2)
        for (step in 0..20) {
            val k = step / 20f
            alphas[0] = bottomAlpha * k
            alphas[1] = topAlpha * k
            for (b in bottomTones) for (t in topTones) {
                spots[0] = b
                spots[1] = t
                if (!passes(surface, spots, alphas)) return ((step - 1).coerceAtLeast(0)) / 20f
            }
        }
        return 1f
    }

    /**
     * [crossfadeScale] sampled across a crossfade, once (off the main thread
     * where it can be) instead of per frame: entry i is the scale with the
     * top layer at topMaxAlpha × i/steps and the bottom one at
     * bottomMaxAlpha × (1 − i/steps).
     */
    fun crossfadeScaleTable(
        bottomTones: IntArray, bottomMaxAlpha: Float, topTones: IntArray, topMaxAlpha: Float, surface: Surface,
        steps: Int = CROSSFADE_TABLE_STEPS,
    ): FloatArray {
        val n = steps.coerceAtLeast(1)
        return FloatArray(n + 1) { i ->
            val t = i.toFloat() / n
            crossfadeScale(bottomTones, bottomMaxAlpha * (1f - t), topTones, topMaxAlpha * t, surface)
        }
    }

    /**
     * A [crossfadeScaleTable]'s scale where the top layer's share is t
     * (0..1): the lesser of the samples either side, so every pixel between
     * them stays as conservative as the stricter one.
     */
    fun crossfadeScaleAt(table: FloatArray, t: Float): Float {
        if (table.isEmpty()) return 1f
        val n = table.size - 1
        val pos = (if (t.isNaN()) 0f else t.coerceIn(0f, 1f)) * n
        return minOf(table[floor(pos).toInt().coerceIn(0, n)], table[ceil(pos).toInt().coerceIn(0, n)])
    }

    /** The shown artwork alpha: the nominal one, capped for contrast. */
    fun shownArtworkAlpha(dark: Boolean, scrimStrength: Float, cap: Float): Float =
        minOf(artworkAlpha(dark, scrimStrength), cap.coerceIn(0f, 1f))

    /** Blur radius on the 64px square for an SDK level (the pre-blur where RenderEffect finishes it). */
    fun bitmapBlurRadius(sdkInt: Int): Int = if (sdkInt >= 31) PRE_BLUR_RADIUS else LEGACY_BLUR_RADIUS
}

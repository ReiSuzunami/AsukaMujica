package mygo_core.ui

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import mygo_core.AlbumPalette

/** `#rrggbb` / `#rrggbbaa` (Asuka's `Color.parse` order) ⇄ ARGB ints. */
object ColorHex {
    /** `#rrggbb` (alpha dropped). */
    fun rgb(argb: Int): String = "#" + hex6(argb)

    /** `#rrggbbaa`: the CSS / Asuka `Color.parse` order. */
    fun rgba(argb: Int): String = "#" + hex6(argb) + Integer.toHexString(0x100 or (argb ushr 24)).substring(1)

    private fun hex6(argb: Int): String = Integer.toHexString(0x1000000 or (argb and 0xFFFFFF)).substring(1)

    /** `#rgb`, `#rrggbb` or `#rrggbbaa` (null for "" or anything else). */
    fun parse(text: String?): Int? {
        val s = text?.trim()?.removePrefix("#") ?: return null
        if (s.isEmpty() || s.any { Character.digit(it, 16) < 0 }) return null
        return when (s.length) {
            3 -> {
                val r = Character.digit(s[0], 16) * 17
                val g = Character.digit(s[1], 16) * 17
                val b = Character.digit(s[2], 16) * 17
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            6 -> (0xFF shl 24) or s.toLong(16).toInt()
            8 -> {
                val v = s.toLong(16)
                (((v and 0xFF).toInt()) shl 24) or ((v ushr 8).toInt() and 0xFFFFFF)
            }
            else -> null
        }
    }
}

/**
 * Perceptual color math (OKLab / OKLCH, WCAG 2.1 contrast) and the album
 * palette synthesis, as plain JVM code (no Android types), so every contrast
 * invariant is unit-tested.
 */
object AlbumColorMath {
    data class Lch(val l: Double, val c: Double, val h: Double)

    /** The artwork's seed: its dominant expressive color (monochrome: near-neutral). */
    data class Seed(val l: Double, val c: Double, val h: Double, val monochrome: Boolean)

    const val TEXT_STRONG = 7.0
    const val TEXT_MIN = 4.5
    const val NON_TEXT_MIN = 3.0
    private const val SCRIM_ALPHA = 0.8
    /** The neutral fallback's hue (the shell's violet accent family), at near-zero chroma. */
    private const val NEUTRAL_HUE = 300.0

    // ---- sRGB / linear / OKLab -------------------------------------------------------

    private fun toLinear(c8: Int): Double {
        val c = c8 / 255.0
        return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun toGamma(lin: Double): Double =
        if (lin <= 0.0031308) lin * 12.92 else 1.055 * lin.pow(1.0 / 2.4) - 0.055

    fun relativeLuminance(argb: Int): Double =
        0.2126 * toLinear((argb shr 16) and 0xFF) + 0.7152 * toLinear((argb shr 8) and 0xFF) + 0.0722 * toLinear(argb and 0xFF)

    fun contrastRatio(a: Int, b: Int): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    fun toLch(argb: Int): Lch {
        val r = toLinear((argb shr 16) and 0xFF)
        val g = toLinear((argb shr 8) and 0xFF)
        val b = toLinear(argb and 0xFF)
        val l = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        val okL = 0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s
        val okA = 1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s
        val okB = 0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s
        val h = Math.toDegrees(atan2(okB, okA)).let { if (it < 0) it + 360.0 else it }
        return Lch(okL, hypot(okA, okB), h)
    }

    /** Linear sRGB of an OKLCH color (may be out of gamut). */
    private fun linearOf(l: Double, c: Double, h: Double): DoubleArray {
        val hr = Math.toRadians(h)
        val a = c * cos(hr)
        val b = c * sin(hr)
        val l1 = (l + 0.3963377774 * a + 0.2158037573 * b).pow(3)
        val m1 = (l - 0.1055613458 * a - 0.0638541728 * b).pow(3)
        val s1 = (l - 0.0894841775 * a - 1.2914855480 * b).pow(3)
        return doubleArrayOf(
            4.0767416621 * l1 - 3.3077115913 * m1 + 0.2309699292 * s1,
            -1.2684380046 * l1 + 2.6097574011 * m1 - 0.3413193965 * s1,
            -0.0041960863 * l1 - 0.7034186147 * m1 + 1.7076147010 * s1,
        )
    }

    private fun inGamut(rgb: DoubleArray): Boolean = rgb.all { it >= -1e-4 && it <= 1.0 + 1e-4 }

    /** Opaque ARGB of an OKLCH color, chroma reduced (binary search) until it fits sRGB. */
    fun fromLch(l: Double, c: Double, h: Double): Int {
        val lc = l.coerceIn(0.0, 1.0)
        var rgb = linearOf(lc, c, h)
        if (!inGamut(rgb)) {
            var lo = 0.0
            var hi = c
            repeat(24) {
                val mid = (lo + hi) / 2
                if (inGamut(linearOf(lc, mid, h))) lo = mid else hi = mid
            }
            rgb = linearOf(lc, lo, h)
        }
        fun ch(v: Double) = (toGamma(v.coerceIn(0.0, 1.0)) * 255.0).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(rgb[0]) shl 16) or (ch(rgb[1]) shl 8) or ch(rgb[2])
    }

    /** src drawn at alpha over an opaque dst (sRGB compositing, as Android's Canvas does). */
    fun compositeOver(src: Int, alpha: Double, dst: Int): Int {
        fun mix(shift: Int) = (((src shr shift) and 0xFF) * alpha + ((dst shr shift) and 0xFF) * (1 - alpha))
            .roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
    }

    // ---- seed extraction ------------------------------------------------------------

    /**
     * The dominant expressive color of pixels (ARGB): colors are bucketed (4
     * bits per channel), each bucket scored by its frequency × chroma (with a
     * gentle preference for mid lightness), skipping near-gray, near-white and
     * near-black buckets; the winner is refined by averaging nearby hues.
     * Artwork with (almost) no colorful pixels yields its most common color as
     * a monochrome seed. Null for no opaque pixels.
     */
    fun extractSeed(pixels: IntArray): Seed? {
        val counts = IntArray(4096)
        val sumR = LongArray(4096)
        val sumG = LongArray(4096)
        val sumB = LongArray(4096)
        var opaque = 0
        for (p in pixels) {
            if ((p ushr 24) < 128) continue
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val k = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
            counts[k]++
            sumR[k] += r.toLong()
            sumG[k] += g.toLong()
            sumB[k] += b.toLong()
            opaque++
        }
        if (opaque == 0) return null

        data class Bucket(val count: Int, val lch: Lch)
        val buckets = ArrayList<Bucket>()
        for (k in 0 until 4096) {
            val n = counts[k]
            if (n == 0) continue
            val argb = (0xFF shl 24) or ((sumR[k] / n).toInt() shl 16) or ((sumG[k] / n).toInt() shl 8) or (sumB[k] / n).toInt()
            buckets += Bucket(n, toLch(argb))
        }
        val colorful = buckets.filter { it.lch.c >= 0.045 && it.lch.l in 0.18..0.95 }
        val colorfulShare = colorful.sumOf { it.count }.toDouble() / opaque
        if (colorful.isEmpty() || colorfulShare < 0.05) {
            val common = buckets.maxBy { it.count }.lch
            return Seed(common.l, min(common.c, 0.02), if (common.c < 0.005) NEUTRAL_HUE else common.h, monochrome = true)
        }
        val best = colorful.maxBy { b ->
            b.count * min(b.lch.c, 0.3) * (1.0 - 0.6 * abs(b.lch.l - 0.62))
        }.lch
        // Refine: the count-weighted OKLab mean of the colorful buckets within 25° of the winner.
        var wa = 0.0
        var wb = 0.0
        var wl = 0.0
        var w = 0.0
        for (b in colorful) {
            if (hueDistance(b.lch.h, best.h) > 25.0) continue
            val hr = Math.toRadians(b.lch.h)
            wa += b.count * b.lch.c * cos(hr)
            wb += b.count * b.lch.c * sin(hr)
            wl += b.count * b.lch.l
            w += b.count
        }
        val h = Math.toDegrees(atan2(wb, wa)).let { if (it < 0) it + 360.0 else it }
        return Seed(wl / w, max(hypot(wa, wb) / w, best.c * 0.8), h, monochrome = false)
    }

    fun hueDistance(a: Double, b: Double): Double {
        val d = abs(a - b) % 360.0
        return if (d > 180.0) 360.0 - d else d
    }

    // ---- palette synthesis -------------------------------------------------------------

    /** The palette's roles as ARGB ints (scrim is translucent: [SCRIM_ALPHA]). */
    data class Roles(
        val hasColor: Boolean,
        val bgTop: Int,
        val bgBottom: Int,
        val scrim: Int,
        val surfaceContainer: Int,
        val primary: Int,
        val onPrimary: Int,
        val primaryContainer: Int,
        val onPrimaryContainer: Int,
        val onSurface: Int,
        val onSurfaceVariant: Int,
        val trackInactive: Int,
    ) {
        /** The scrim as seen over the worst cases beneath it (pure white and pure black). */
        val scrimComposites: List<Int>
            get() = listOf(
                compositeOver(scrim, SCRIM_ALPHA, 0xFFFFFFFF.toInt()),
                compositeOver(scrim, SCRIM_ALPHA, 0xFF000000.toInt()),
            )

        /** Every surface text may sit on. */
        val textSurfaces: List<Int> get() = listOf(bgTop, bgBottom, surfaceContainer) + scrimComposites

        fun toAlbumPalette(): AlbumPalette = AlbumPalette(
            hasColor = hasColor,
            bgTop = ColorHex.rgb(bgTop),
            bgBottom = ColorHex.rgb(bgBottom),
            scrim = ColorHex.rgba(scrim),
            surfaceContainer = ColorHex.rgb(surfaceContainer),
            primary = ColorHex.rgb(primary),
            onPrimary = ColorHex.rgb(onPrimary),
            primaryContainer = ColorHex.rgb(primaryContainer),
            onPrimaryContainer = ColorHex.rgb(onPrimaryContainer),
            onSurface = ColorHex.rgb(onSurface),
            onSurfaceVariant = ColorHex.rgb(onSurfaceVariant),
            trackInactive = ColorHex.rgb(trackInactive),
        )
    }

    /**
     * Moves an OKLCH color's lightness toward white (lighter) or black until it
     * reaches minRatio against every surface; pure white / black (whichever
     * contrasts more) if even the extreme of its hue can't.
     */
    fun ensureContrast(start: Lch, surfaces: List<Int>, minRatio: Double, lighter: Boolean): Int {
        fun worst(c: Int) = surfaces.minOf { contrastRatio(c, it) }
        var l = start.l
        var c = fromLch(l, start.c, start.h)
        while (worst(c) < minRatio) {
            l += if (lighter) 0.01 else -0.01
            if (l > 1.0 || l < 0.0) break
            c = fromLch(l, start.c, start.h)
        }
        if (worst(c) >= minRatio) return c
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        return if (worst(white) >= worst(black)) white else black
    }

    /** The neutral fallback (hasColor = false): the shell's violet family at near-zero chroma. */
    fun neutral(dark: Boolean): Roles = synthesize(Seed(0.6, 0.0, NEUTRAL_HUE, monochrome = true), dark).copy(hasColor = false)

    /** The palette for pixels (the neutral fallback for none). */
    fun fromPixels(pixels: IntArray, dark: Boolean): Roles = extractSeed(pixels)?.let { synthesize(it, dark) } ?: neutral(dark)

    /**
     * A tonal palette around seed's hue: dark mode deep backgrounds (bgTop L
     * 0.30 → bgBottom L 0.15, a slightly richer wash) with a restrained primary (chroma ≤ 0.12);
     * light mode an airy album wash (L 0.88 → 0.96) with a rich deep primary. Every text and control role is
     * then pushed (lightness only) until it meets its WCAG 2.1 ratio against
     * every surface it may sit on: onSurface ≥ 7:1, onSurfaceVariant / onPrimary
     * / onPrimaryContainer ≥ 4.5:1, primary ≥ 3:1 (non-text).
     */
    fun synthesize(seed: Seed, dark: Boolean): Roles {
        val h = seed.h
        val c = if (seed.monochrome) min(seed.c, 0.02) else seed.c
        // Dark mode keeps the accent tasteful (0.10..0.18 turned pinks bubblegum).
        val accentC = when {
            seed.monochrome -> min(c, 0.03)
            dark -> c.coerceIn(0.08, 0.12)
            else -> c.coerceIn(0.10, 0.16)
        }
        // The ambient wash: visible enough that the backdrop reads as the album's, never loud.
        val tc = if (dark) min(c * 0.60, 0.105) else min(c * 0.48, 0.07)

        val bgTop: Int
        val bgBottom: Int
        val scrim: Int
        val surfaceContainer: Int
        val trackInactive: Int
        if (dark) {
            bgTop = fromLch(0.30, tc, h)
            bgBottom = fromLch(0.15, tc * 0.65, h)
            scrim = (fromLch(0.13, tc * 0.6, h) and 0xFFFFFF) or (0xCC shl 24)
            surfaceContainer = fromLch(0.31, tc * 0.9, h)
            trackInactive = fromLch(0.42, min(tc * 1.2, 0.08), h)
        } else {
            bgTop = fromLch(0.88, tc, h)
            bgBottom = fromLch(0.96, tc * 0.55, h)
            scrim = (fromLch(0.95, tc * 0.5, h) and 0xFFFFFF) or (0xCC shl 24)
            surfaceContainer = fromLch(0.885, tc * 1.1, h)
            trackInactive = fromLch(0.82, min(tc * 1.4, 0.06), h)
        }
        val base = Roles(true, bgTop, bgBottom, scrim, surfaceContainer, 0, 0, 0, 0, 0, 0, trackInactive)
        val textSurfaces = base.textSurfaces
        val controlSurfaces = listOf(bgBottom) + base.scrimComposites

        val primary = ensureContrast(Lch(if (dark) 0.80 else 0.45, accentC, h), controlSurfaces, NON_TEXT_MIN, lighter = dark)
        val onPrimary = ensureContrast(
            Lch(if (dark) 0.22 else 0.99, if (dark) min(c * 0.4, 0.06) else 0.01, h),
            listOf(primary), TEXT_MIN, lighter = !dark,
        )
        val primaryContainer = fromLch(if (dark) 0.38 else 0.87, min(c * if (dark) 0.7 else 0.5, if (dark) 0.11 else 0.08), h)
        val onPrimaryContainer = ensureContrast(
            Lch(if (dark) 0.93 else 0.30, min(c * if (dark) 0.25 else 0.6, if (dark) 0.04 else 0.09), h),
            listOf(primaryContainer), TEXT_MIN, lighter = dark,
        )
        val onSurface = ensureContrast(Lch(if (dark) 0.96 else 0.20, min(tc * 0.3, 0.02), h), textSurfaces, TEXT_STRONG, lighter = dark)
        val onSurfaceVariant = ensureContrast(Lch(if (dark) 0.84 else 0.38, min(tc * 0.6, 0.03), h), textSurfaces, TEXT_MIN, lighter = dark)
        return base.copy(
            primary = primary,
            onPrimary = onPrimary,
            primaryContainer = primaryContainer,
            onPrimaryContainer = onPrimaryContainer,
            onSurface = onSurface,
            onSurfaceVariant = onSurfaceVariant,
        )
    }

    /** Exponential approach of value to target over dtMs with time constant tauMs (snaps within eps). */
    fun approach(value: Float, target: Float, dtMs: Float, tauMs: Float, eps: Float = 0.005f): Float {
        if (dtMs <= 0f) return value
        val next = value + (target - value) * (1f - exp(-dtMs / tauMs))
        return if (abs(target - next) < eps) target else next
    }
}

/** A small thread-safe LRU of album palettes. */
class PaletteCache(private val capacity: Int = 32) {
    data class Key(val canonicalPath: String, val lastModified: Long, val dark: Boolean)

    private val map = object : LinkedHashMap<Key, AlbumPalette>(capacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, AlbumPalette>?): Boolean = size > capacity
    }

    @Synchronized fun get(key: Key): AlbumPalette? = map[key]

    @Synchronized fun put(key: Key, value: AlbumPalette) {
        map[key] = value
    }

    @Synchronized fun size(): Int = map.size
}

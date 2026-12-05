package mygo_core.ui

import kotlin.math.min

/**
 * The artwork frame's sizes, glow and generative fallback as plain JVM code:
 * a seed key picks one of eight curated low-chroma triads (deterministically,
 * by FNV-1a), each with a light and a dark rendition whose glyph stays at
 * least 3:1 against every color under it.
 */
object ArtworkFrameSpec {
    const val DEFAULT_SIZE_DP = 168f
    const val DEFAULT_CORNER_DP = 24f
    const val MAX_SIZE_DP = 1024f
    const val GLOW_ELEVATION_DP = 18f
    /** API 24–27 can't tint a shadow: a softer neutral elevation instead. */
    const val LEGACY_GLOW_ELEVATION_DP = 10f
    const val FADE_IN_MS = 180L
    /** The decode sides (px) a frame's side is rounded up to, so nearby sizes share one cached decode. */
    val DECODE_BUCKETS_PX = intArrayOf(128, 256, 384, 512, 768, 1024)
    /** The 1px inner specular hairline: white 0x22 on dark, black 0x14 on light. */
    const val HAIRLINE_DARK = 0x22FFFFFF
    const val HAIRLINE_LIGHT = 0x14000000

    /** Blob anchors (fractions of the side) and their shared radius. */
    val BLOB_ANCHORS = floatArrayOf(0.18f, 0.22f, 0.84f, 0.18f, 0.52f, 0.88f)
    const val BLOB_RADIUS = 0.72f
    /** The vinyl grooves' alpha and the note glyph's share of the side. */
    const val GROOVE_ALPHA = 0.06f
    const val NOTE_SCALE = 0.32f

    val PALETTE_NAMES = listOf(
        "slate-indigo", "dusty-rose", "sage-teal", "warm-amber",
        "plum-dusk", "ocean-mist", "terracotta-clay", "twilight-violet",
    )

    /** Each palette's triad hues (OKLCH degrees) and chroma. */
    private val TRIADS = arrayOf(
        doubleArrayOf(265.0, 285.0, 230.0, 0.060),
        doubleArrayOf(10.0, 350.0, 40.0, 0.070),
        doubleArrayOf(150.0, 185.0, 120.0, 0.060),
        doubleArrayOf(70.0, 50.0, 95.0, 0.080),
        doubleArrayOf(320.0, 300.0, 350.0, 0.070),
        doubleArrayOf(220.0, 200.0, 245.0, 0.060),
        doubleArrayOf(40.0, 25.0, 60.0, 0.080),
        doubleArrayOf(290.0, 270.0, 320.0, 0.080),
    )

    fun sizeDp(requested: Double): Float =
        if (requested.isNaN() || requested <= 0.0) DEFAULT_SIZE_DP else requested.toFloat().coerceAtMost(MAX_SIZE_DP)

    /** Longest corner / glow morph honored (ms). */
    const val MAX_MOTION_MS = 2000L

    /**
     * A critically damped spring's progress at fraction f (0..1), settled
     * (≈ 0.9 % short) at f = 1: the curve of Asuka's AsukaSpring at damping 1.0.
     */
    fun springDamped(f: Float): Float {
        if (f.isNaN() || f <= 0f) return 0f
        if (f >= 1f) return 1f
        val k = 6.9 * f
        return (1.0 - kotlin.math.exp(-k) * (1.0 + k)).toFloat()
    }

    /** The corner / glow morph's duration (ms): 0 (instant) for none, NaN or negative, at most [MAX_MOTION_MS]. */
    fun motionDurationMs(requested: Double): Long =
        if (requested.isNaN() || requested <= 0.0) 0L else requested.coerceAtMost(MAX_MOTION_MS.toDouble()).toLong()

    fun cornerDp(requested: Double): Float =
        if (requested.isNaN() || requested < 0.0) DEFAULT_CORNER_DP else requested.toFloat().coerceAtMost(MAX_SIZE_DP / 2)

    /** The smallest on-screen scale honored: a radius divided by it stays bounded. */
    const val MIN_VISUAL_SCALE = 0.05f

    /** The frame's on-screen scale: 1 for none, NaN or non-positive, else within [MIN_VISUAL_SCALE]..10. */
    fun visualScale(requested: Double): Float =
        if (requested.isNaN() || requested <= 0.0) 1f else requested.toFloat().coerceIn(MIN_VISUAL_SCALE, 10f)

    /**
     * The layout-space corner (dp) at morph progress p while both the on-screen
     * radius and the on-screen scale move: the screen radius (drawn × scale)
     * follows a straight lerp of the visual radii, so it never overshoots when
     * the frame shrinks and its radius changes together.
     */
    fun interpolatedCornerDp(fromVisualR: Float, toVisualR: Float, fromScale: Float, toScale: Float, progress: Float): Float {
        val p = if (progress.isNaN()) 0f else progress.coerceIn(0f, 1f)
        val visualR = fromVisualR + (toVisualR - fromVisualR) * p
        val scale = (fromScale + (toScale - fromScale) * p).coerceAtLeast(MIN_VISUAL_SCALE)
        return (visualR / scale).coerceIn(0f, MAX_SIZE_DP / 2f)
    }

    /** The corner radius drawn (px): never more than half the shorter side. */
    fun cornerPx(cornerPx: Float, width: Int, height: Int): Float =
        cornerPx.coerceIn(0f, min(width, height) / 2f)

    /**
     * The decoded square's side (px) for a frame side: the smallest of
     * [DECODE_BUCKETS_PX] at least as large (the smallest for none), at most
     * [ArtworkBitmaps.FRAME_MAX_DIM_PX].
     */
    fun decodeSidePx(framePx: Int): Int {
        for (b in DECODE_BUCKETS_PX) if (framePx <= b) return min(b, ArtworkBitmaps.FRAME_MAX_DIM_PX)
        return ArtworkBitmaps.FRAME_MAX_DIM_PX
    }

    fun elevationDp(sdkInt: Int, showGlow: Boolean): Float = when {
        !showGlow -> 0f
        sdkInt >= 28 -> GLOW_ELEVATION_DP
        else -> LEGACY_GLOW_ELEVATION_DP
    }

    fun hairline(dark: Boolean): Int = if (dark) HAIRLINE_DARK else HAIRLINE_LIGHT

    /** FNV-1a (32-bit) over the key's UTF-16 units: stable across runs, devices and JVMs. */
    fun fnv1a(key: String): Int {
        var h = 0x811C9DC5.toInt()
        for (ch in key) {
            h = h xor ch.code
            h *= 0x01000193
        }
        return h
    }

    /** Which of the eight palettes a seed key gets. */
    fun paletteIndex(seedKey: String): Int {
        val h = fnv1a(seedKey)
        return (h xor (h ushr 16)) and 7
    }

    /** A palette's colors for a mode: [base, blob 1, blob 2, blob 3, glyph] (opaque ARGB). */
    fun fallbackColors(index: Int, dark: Boolean): IntArray {
        val t = TRIADS[Math.floorMod(index, TRIADS.size)]
        val c = t[3]
        return if (dark) {
            intArrayOf(
                AlbumColorMath.fromLch(0.27, c * 0.5, t[0]),
                AlbumColorMath.fromLch(0.44, c, t[0]),
                AlbumColorMath.fromLch(0.38, c, t[1]),
                AlbumColorMath.fromLch(0.50, c * 0.9, t[2]),
                AlbumColorMath.fromLch(0.93, c * 0.25, t[0]),
            )
        } else {
            intArrayOf(
                AlbumColorMath.fromLch(0.91, c * 0.35, t[0]),
                AlbumColorMath.fromLch(0.80, c, t[0]),
                AlbumColorMath.fromLch(0.74, c, t[1]),
                AlbumColorMath.fromLch(0.86, c * 0.9, t[2]),
                AlbumColorMath.fromLch(0.38, c * 0.6, t[0]),
            )
        }
    }

    /** The monogram drawn: the first one or two code points of the trimmed text ("" for none). */
    fun monogram(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return ""
        val count = min(2, s.codePointCount(0, s.length))
        return s.substring(0, s.offsetByCodePoints(0, count))
    }

    /** CJK scripts sit optically high in their em box: nudged down 1dp. */
    fun isCjk(codePoint: Int): Boolean = when (Character.UnicodeScript.of(codePoint)) {
        Character.UnicodeScript.HAN,
        Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.HANGUL,
        Character.UnicodeScript.BOPOMOFO,
        -> true
        else -> false
    }

    /** The monogram's text size as a share of the side (two glyphs smaller). */
    fun monogramScale(monogram: String): Float =
        if (monogram.codePointCount(0, monogram.length) >= 2) 0.30f else 0.38f
}

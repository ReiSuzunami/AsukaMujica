package mygo_core.ui

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** The flowing backdrop's arithmetic as plain JVM code: the cover's tones, its turning copies, their contrast cap and the pulse. */
object FlowBackdropMath {
    /** The decoded, blurred and feathered cover is a square this many px on a side. */
    const val SIDE_PX = 64
    /** The twisted copies are drawn on a mesh of this many cells a side. */
    const val MESH = 8
    const val VERTS = (MESH + 1) * (MESH + 1) * 2
    const val CROSSFADE_MS = 800f
    /** How strongly the moving cover shows at most, before the contrast cap. */
    const val MAX_ALPHA_DARK = 0.85f
    const val MAX_ALPHA_LIGHT = 0.80f
    /** At rest the cover shows at this share of its cap; a beat brings the remainder. */
    const val REST_ALPHA = 0.95f
    const val BEAT_SCALE = 0.03f
    const val BEAT_SPEED = 0.6f
    const val BEAT_TWIST = 0.22f

    /**
     * One copy of the cover: its diameter and center in units of the view's longer side / its two sides, how
     * far the center circles, and its turning and circling periods (s; negative: the other way).
     */
    class Copy(val size: Float, val x: Float, val y: Float, val orbit: Float, val turnS: Float, val orbitS: Float, val beat: Float)

    /** Largest first: the two big ones turn in place, the two small ones circle as they turn. */
    val COPIES = listOf(
        Copy(1.75f, 0.50f, 0.50f, 0.00f, 96f, 1f, 1f),
        Copy(1.15f, 0.26f, 0.42f, 0.00f, -74f, 1f, 1f),
        Copy(0.78f, 0.72f, 0.52f, 0.15f, 62f, -88f, 0.6f),
        Copy(0.46f, 0.38f, 0.60f, 0.24f, -60f, 70f, 0.4f),
    )

    // ---- the cover's pixels --------------------------------------------------------------------------

    /**
     * Pulls the cover into the half its theme's text can sit on, then saturates it: a dark theme dims it, a
     * light one lifts it. Without this a cover at odds with the theme would be capped to near nothing.
     */
    fun toned(pixels: IntArray, dark: Boolean): IntArray {
        val sat = if (dark) 1.35f else 1.25f
        return IntArray(pixels.size) { i ->
            val p = pixels[i]
            fun ch(shift: Int): Float {
                val v = ((p ushr shift) and 0xFF) / 255f
                return if (dark) v * 0.62f else 0.48f + v * 0.52f
            }
            val r = ch(16)
            val g = ch(8)
            val b = ch(0)
            val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
            fun out(v: Float) = ((l + (v - l) * sat).coerceIn(0f, 1f) * 255f).roundToInt()
            (0xFF shl 24) or (out(r) shl 16) or (out(g) shl 8) or out(b)
        }
    }

    /**
     * The cover's (darkest, brightest, mean) colors, the first two per channel: every mix of its pixels lies
     * between them in each channel, so what holds for both holds for any overlap, blur or feather. A mix can
     * be darker than its darkest pixel (red over green), which a per-pixel extreme would miss.
     */
    fun range(pixels: IntArray): IntArray {
        if (pixels.isEmpty()) return IntArray(0)
        val lo = intArrayOf(255, 255, 255)
        val hi = intArrayOf(0, 0, 0)
        val sum = LongArray(3)
        for (p in pixels) for (c in 0..2) {
            val v = (p ushr (16 - 8 * c)) and 0xFF
            lo[c] = min(lo[c], v)
            hi[c] = max(hi[c], v)
            sum[c] += v.toLong()
        }
        fun rgb(a: Int, b: Int, c: Int) = (0xFF shl 24) or (a shl 16) or (b shl 8) or c
        val n = pixels.size
        return intArrayOf(
            rgb(lo[0], lo[1], lo[2]), rgb(hi[0], hi[1], hi[2]),
            rgb((sum[0] / n).toInt(), (sum[1] / n).toInt(), (sum[2] / n).toInt()),
        )
    }

    /** The pixels faded out toward the inscribed circle's edge (straight alpha), so no copy shows a corner. */
    fun feathered(pixels: IntArray, side: Int): IntArray {
        val c = (side - 1) / 2f
        return IntArray(pixels.size) { i ->
            val dx = (i % side - c) / (side / 2f)
            val dy = (i / side - c) / (side / 2f)
            val t = ((sqrt(dx * dx + dy * dy) - FEATHER_FROM) / (0.98f - FEATHER_FROM)).coerceIn(0f, 1f)
            val a = 1f - t * t * (3f - 2f * t)
            ((a * 255f).roundToInt() shl 24) or (pixels[i] and 0xFFFFFF)
        }
    }

    private const val FEATHER_FROM = 0.35f

    fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(s: Int): Int {
            val x = (a ushr s) and 0xFF
            val y = (b ushr s) and 0xFF
            return (x + (y - x) * t).roundToInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    // ---- contrast -------------------------------------------------------------------------------------

    const val CAP_STEPS = 8

    /**
     * The most the moving cover may show through a change from one range to the next (entry i at i / steps):
     * the new one, whole and opaque, is laid over the old at that share, so each pixel lies between the two
     * ranges' mixes. Null: no cover.
     */
    fun capTable(from: IntArray?, to: IntArray?, surface: AmbientBackdropMath.Surface, upTo: Float): FloatArray {
        val a = from ?: to
        val b = to ?: from
        if (a == null || b == null) return FloatArray(CAP_STEPS + 1)
        return FloatArray(CAP_STEPS + 1) { i ->
            val t = i.toFloat() / CAP_STEPS
            AmbientBackdropMath.contrastSafeCap(intArrayOf(mix(a[0], b[0], t), mix(a[1], b[1], t)), surface, upTo)
        }
    }

    fun maxAlpha(dark: Boolean): Float = if (dark) MAX_ALPHA_DARK else MAX_ALPHA_LIGHT

    // ---- motion ----------------------------------------------------------------------------------------

    /**
     * [copy]'s mesh (x, y pairs) in a w × h view at phase seconds: turned, twisted about its middle and
     * placed on its circle. beat (0..1) swells it and tightens the twist.
     */
    fun mesh(copy: Copy, w: Float, h: Float, phase: Float, beat: Float, out: FloatArray) {
        val long = max(w, h)
        val half = long * copy.size / 2f * (1f + BEAT_SCALE * beat * copy.beat)
        val turn = TAU * phase / copy.turnS
        val orbit = TAU * phase / copy.orbitS
        val cx = w * copy.x + long * copy.orbit * cos(orbit)
        val cy = h * copy.y + long * copy.orbit * sin(orbit) * 0.6f
        val twist = TWIST * (0.75f + 0.25f * sin(phase * 0.11f + copy.size * 5f)) + BEAT_TWIST * beat * copy.beat
        var k = 0
        for (j in 0..MESH) for (i in 0..MESH) {
            val u = 2f * i / MESH - 1f
            val v = 2f * j / MESH - 1f
            val reach = 1f - min(1f, sqrt(u * u + v * v))
            val angle = turn + twist * reach * reach
            val c = cos(angle)
            val s = sin(angle)
            out[k++] = cx + half * (u * c - v * s)
            out[k++] = cy + half * (u * s + v * c)
        }
    }

    private const val TWIST = 2.2f
    private const val TAU = (2.0 * PI).toFloat()

    /** value eased toward target over dtMs, with the time constant tauMs. */
    fun ease(value: Float, target: Float, dtMs: Float, tauMs: Float): Float {
        if (dtMs <= 0f) return value
        val next = value + (target - value) * (1f - exp(-dtMs / tauMs))
        return if (abs(next - target) < 0.002f) target else next
    }
}

/**
 * The beat in a run of low-frequency levels: how far each stands out of the last second and a half, against
 * the recent hardest hit, so a quiet track moves as much as a loud one and a steady hum not at all. The hit
 * rises over about a tenth of a second and falls over half.
 */
class BeatPulse {
    private var mean = 0f
    private var spread = 0f
    private var seen = false
    var value = 0f
        private set

    fun reset() {
        mean = 0f
        spread = 0f
        seen = false
        value = 0f
    }

    /** The next frame: [level] null when there is no audio to follow, which lets the pulse fall. */
    fun step(level: Float?, dtMs: Float): Float {
        var target = 0f
        if (level != null) {
            if (!seen) {
                mean = level
                seen = true
            }
            val over = level - mean
            mean += over * (1f - exp(-dtMs / MEAN_MS))
            spread = if (over > spread) over else spread * exp(-dtMs / SPREAD_MS)
            val floor = max(MIN_SPREAD, mean * RELATIVE_SPREAD)
            target = ((over / max(spread, floor) - 0.15f) / 0.85f).coerceIn(0f, 1f)
        }
        value = FlowBackdropMath.ease(value, target, dtMs, if (target > value) ATTACK_MS else RELEASE_MS)
        return value
    }

    companion object {
        private const val MEAN_MS = 1500f
        private const val SPREAD_MS = 4000f
        /** Below this a level's swing is noise, not a beat (absolute, and against the level itself). */
        private const val MIN_SPREAD = 0.006f
        private const val RELATIVE_SPREAD = 0.18f
        /** Time constants: about 120 ms up and 500 ms down to the eye. */
        private const val ATTACK_MS = 45f
        private const val RELEASE_MS = 190f
        /** Read this far ahead of the playhead, which the rise then uses up. */
        const val LEAD_MS = 50L
    }
}

package mygo_core.ui

import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import org.json.JSONArray
import org.json.JSONException

data class LyricLine(val id: String, val startMs: Long, val text: String, val translation: String)

/**
 * The lyrics' logic as plain JVM code: parsing, synced/unsynced, credit
 * header lines, the active line (binary search), row opacity, scale and
 * depth-of-field blur per [Style], interludes, the optimistic tap-to-seek
 * highlight and the text-only tap target.
 */
class LyricsController {
    /**
     * How the lines recede around the active one (never a glow in either):
     * both are a 4-tier focus lens (size and weight step down by distance
     * 0 / 1 / 2 / >= 3) at a constant row pitch. [SPOTIFY] is compact and
     * crisp; [APPLE] is heroic, with API 31+ depth-of-field blur and a
     * transient cascade wave on each advance.
     */
    enum class Style { SPOTIFY, APPLE }

    /** A drawn text line's bounds in its row (px, unscaled local space). */
    data class TextBox(val left: Float, val top: Float, val right: Float, val bottom: Float)

    companion object {
        // A focus lens: the active line is onSurface itself (>= 7:1 on the Now
        // Playing backdrop and its scrim); the others recede by distance tier
        // (1 / 2 / >= 3), upcoming above past; unsynced lyrics have no active
        // line and stay near-full for reading (see ThemePaletteTest).
        const val ALPHA_UNSYNCED = 0.88f
        const val ALPHA_ACTIVE = 1.0f
        /** A credit header line while active: still compact metadata, never a headline (both styles). */
        const val ALPHA_CREDIT_ACTIVE = 0.72f
        /** Spotify: crisp contrast, upcoming tiers >= 0.58 (2.75:1), past tiers >= 0.36 (1.95:1). */
        const val SPOTIFY_ALPHA_UPCOMING_1 = 0.74f
        const val SPOTIFY_ALPHA_UPCOMING_2 = 0.64f
        const val SPOTIFY_ALPHA_UPCOMING_3 = 0.58f
        const val SPOTIFY_ALPHA_PAST_1 = 0.46f
        const val SPOTIFY_ALPHA_PAST_2 = 0.40f
        const val SPOTIFY_ALPHA_PAST_3 = 0.36f
        /** Credit header lines while not active: no louder than the faintest past tier. */
        const val SPOTIFY_ALPHA_CREDIT_INACTIVE = 0.36f
        /** Apple: deeper recession (carried by scale and blur as well), upcoming >= 0.50, past >= 0.34. */
        const val APPLE_ALPHA_UPCOMING_1 = 0.62f
        const val APPLE_ALPHA_UPCOMING_2 = 0.54f
        const val APPLE_ALPHA_UPCOMING_3 = 0.50f
        const val APPLE_ALPHA_PAST_1 = 0.38f
        const val APPLE_ALPHA_PAST_2 = 0.34f
        const val APPLE_ALPHA_PAST_3 = 0.34f
        const val APPLE_ALPHA_CREDIT_INACTIVE = 0.34f
        /**
         * A lyric row's main text size at tier 0 (the active line, Black), sp:
         * Spotify compact, Apple heroic. Credit header lines are compact (14sp
         * Medium) in both styles.
         */
        const val SPOTIFY_TEXT_SP = 28f
        const val APPLE_TEXT_SP = 31f
        const val CREDIT_TEXT_SP = 14f
        /**
         * A translation is 0.8 of its line, read along with it: QQ Music sets 16 under 20 (measured),
         * YesPlayMusic 0.925em; Apple-likes go to 0.5 (AMLL), a footnote that read too small here.
         */
        const val SPOTIFY_TRANSLATION_SP = 22f
        const val APPLE_TRANSLATION_SP = 25f
        /** A lyric row's vertical padding per side (dp): a constant pitch; credit header lines are compact. */
        const val SPOTIFY_PAD_V_DP = 5f
        const val APPLE_PAD_V_DP = 6f
        const val CREDIT_PAD_V_DP = 4f
        /** The gap between a line and its translation (dp): wider than a wrap's, so a wrap reads with its line. */
        const val SPOTIFY_TRANSLATION_GAP_DP = 7f
        const val APPLE_TRANSLATION_GAP_DP = 8f
        /**
         * Font weight by emphasis tier: Black (active), SemiBold (±1), Medium
         * (±2), Regular (±3 and beyond, unsynced); credits Medium always;
         * translations Regular.
         */
        const val WEIGHT_TIER_0 = 900
        const val WEIGHT_TIER_1 = 600
        const val WEIGHT_TIER_2 = 500
        const val WEIGHT_TIER_3 = 400
        const val WEIGHT_CREDIT = 500
        const val WEIGHT_TRANSLATION = 400
        /** The deepest emphasis tier (distance >= 3, unsynced). */
        const val MAX_TIER = 3
        /**
         * Rows scale about their leading edge by tier (never above 1: the list
         * never clips an enlarged row), inside a slot measured at tier 0, so
         * the row pitch stays constant while the active line magnifies in
         * place. Spotify 28 / 21.8 / 19.3 / 17.4sp; Apple 31 / 23.6 / 20.8 / 18.6sp.
         */
        const val SPOTIFY_SCALE_1 = 0.78f
        const val SPOTIFY_SCALE_2 = 0.69f
        const val SPOTIFY_SCALE_3 = 0.62f
        const val SPOTIFY_UNSYNCED_SCALE = 0.76f
        const val APPLE_SCALE_1 = 0.76f
        const val APPLE_SCALE_2 = 0.67f
        const val APPLE_SCALE_3 = 0.60f
        const val APPLE_UNSYNCED_SCALE = 0.72f
        /** Scale / opacity / resting-offset transitions per style. */
        const val SPOTIFY_ROW_ANIM_MS = 240L
        const val APPLE_ROW_ANIM_MS = 320L
        /** Apple: the transient elastic wave rippling down the upcoming rows on a forward line advance (back to 0). */
        const val APPLE_CASCADE_AMPLITUDE_DP = 10f
        const val APPLE_CASCADE_STAGGER_MS = 45L
        const val APPLE_CASCADE_MAX_DELAY_MS = 180L
        const val APPLE_CASCADE_DURATION_MS = 560L
        /** The wave reaches this many rows below the active one. */
        const val APPLE_CASCADE_MAX_ROWS = 5
        private const val CASCADE_PEAK = 0.24f
        private const val CASCADE_TAPER = 0.15f
        /** Taps this close (dp) to a drawn text line count as on it. */
        const val TEXT_TOUCH_SLOP_DP = 4f
        /** The active line's center sits this far down the viewport (no canyon above the first line). */
        const val FOCUS_FRACTION = 0.24f
        /** The space before the first row, as a share of the viewport. */
        const val LEADING_FRACTION = 0.22f
        const val FADING_EDGE_DP = 72f
        /** The interlude's breathing dots get a lane of their own this tall (dp). */
        const val INTERLUDE_LANE_DP = 28f
        const val INTERLUDE_GAP_MS = 5000L
        const val INTERLUDE_ELAPSED_MS = 4000L
        const val SEEK_LOCK_MS = 1500L
        /** Credit header lines are looked for among this many opening lines. */
        const val CREDIT_SCAN_LINES = 6

        private val CREDIT = Regex(
            "^\\s*(?:作词|作詞|作曲|编曲|編曲|词|詞|曲|制作人|製作人|Lyricist|Composer|Arranger|Producer|Written by|Lyrics by)(?:\\s*[:：]|\\s+\\S)",
            RegexOption.IGNORE_CASE,
        )

        fun isCreditText(text: String): Boolean = CREDIT.containsMatchIn(text)

        fun textSizeSp(style: Style, credit: Boolean): Float = when {
            credit -> CREDIT_TEXT_SP
            style == Style.APPLE -> APPLE_TEXT_SP
            else -> SPOTIFY_TEXT_SP
        }

        fun translationSizeSp(style: Style): Float = if (style == Style.APPLE) APPLE_TRANSLATION_SP else SPOTIFY_TRANSLATION_SP

        fun translationGapDp(style: Style): Float = if (style == Style.APPLE) APPLE_TRANSLATION_GAP_DP else SPOTIFY_TRANSLATION_GAP_DP

        fun rowAnimMs(style: Style): Long = if (style == Style.APPLE) APPLE_ROW_ANIM_MS else SPOTIFY_ROW_ANIM_MS

        /** The main text's weight at an emphasis tier (0..3): credits Medium always, else 900 / 600 / 500 / 400. */
        fun fontWeight(tier: Int, credit: Boolean): Int = when {
            credit -> WEIGHT_CREDIT
            tier <= 0 -> WEIGHT_TIER_0
            tier == 1 -> WEIGHT_TIER_1
            tier == 2 -> WEIGHT_TIER_2
            else -> WEIGHT_TIER_3
        }

        /** The wave's start delay for a row this far below the active line: the next row at once, then staggered (capped). */
        fun cascadeDelayMs(distanceBelowActive: Int): Long =
            if (distanceBelowActive <= 0) 0L else min((distanceBelowActive - 1).toLong() * APPLE_CASCADE_STAGGER_MS, APPLE_CASCADE_MAX_DELAY_MS)

        /**
         * The wave's offset (in amplitude's unit) elapsedMs into the animation of
         * a row delayed by delayMs: 0 until the delay, a spring impulse peaking at
         * the amplitude 24% in, tapered to exactly 0 over the last 15%.
         */
        fun cascadeOffsetDp(elapsedMs: Long, delayMs: Long, amplitudeDp: Float = APPLE_CASCADE_AMPLITUDE_DP): Float {
            if (elapsedMs <= delayMs || elapsedMs >= delayMs + APPLE_CASCADE_DURATION_MS || amplitudeDp <= 0f) return 0f
            val u = (elapsedMs - delayMs).toFloat() / APPLE_CASCADE_DURATION_MS
            val raw = (u / CASCADE_PEAK) * exp((1f - u / CASCADE_PEAK).toDouble()).toFloat()
            val taper = ((1f - u) / CASCADE_TAPER).coerceIn(0f, 1f)
            return amplitudeDp * raw * taper
        }

        /** `"apple"` (any case) is [Style.APPLE]; anything else is [Style.SPOTIFY]. */
        fun normalizeStyle(raw: String): Style = if (raw.trim().equals("apple", ignoreCase = true)) Style.APPLE else Style.SPOTIFY

        /**
         * API 31+ depth of field (dp), [Style.APPLE] only: rows sharpen toward
         * the active line, 1 / 2 / 3dp at distance 1 / 2 / ≥ 3; none for the
         * active line, while browsing, for unsynced lyrics or under reduce
         * motion. [Style.SPOTIFY] never blurs.
         */
        fun blurRadiusDp(style: Style, distance: Int, active: Boolean, browsing: Boolean, unsynced: Boolean, reduceMotion: Boolean): Float =
            if (style != Style.APPLE || active || browsing || unsynced || reduceMotion || distance <= 0) 0f else min(distance, 3).toFloat()

        /** Whether (x, y) lands on a drawn text line, give or take slopPx on every side. */
        fun hitTextBoxes(x: Float, y: Float, boxes: List<TextBox>, slopPx: Float): Boolean = boxes.any {
            x >= it.left - slopPx && x <= it.right + slopPx && y >= it.top - slopPx && y <= it.bottom + slopPx
        }

        /**
         * Whether (x, y), in the parent's coordinates, lands inside a child laid out at
         * [left, right) × [top, bottom) as drawn: translated by (tx, ty) and scaled about
         * (pivotX, pivotY) in its own coordinates, the way ViewGroup touch dispatch sees it
         * (RecyclerView.findChildViewUnder ignores scale). A zero scale or an empty box never hits.
         */
        fun hitTransformedBounds(
            x: Float,
            y: Float,
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            tx: Float = 0f,
            ty: Float = 0f,
            scaleX: Float = 1f,
            scaleY: Float = 1f,
            pivotX: Float = 0f,
            pivotY: Float = 0f,
        ): Boolean {
            if (scaleX == 0f || scaleY == 0f) return false
            val w = right - left
            val h = bottom - top
            if (w <= 0f || h <= 0f) return false
            val lx = (x - left - tx - pivotX) / scaleX + pivotX
            val ly = (y - top - ty - pivotY) / scaleY + pivotY
            return lx >= 0f && lx < w && ly >= 0f && ly < h
        }

        /** Where the scale pivots: the text's leading edge (the right one in RTL). */
        fun pivotX(width: Int, padH: Float, rtl: Boolean): Float = if (rtl) width - padH else padH

        /** The active line's center, px down a viewport this tall. */
        fun focusOffset(viewportHeight: Int, fraction: Float = FOCUS_FRACTION): Int = (viewportHeight * fraction).toInt()

        /**
         * The height the focus and the leading space are measured against: the host's anchor when
         * set and shorter than the viewport (a view grown taller keeps its focus line where it was),
         * else the viewport itself.
         */
        fun focusBoxHeight(viewportHeight: Int, anchorHeight: Int): Int =
            if (anchorHeight in 1 until viewportHeight) anchorHeight else viewportHeight

        /**
         * The row under the seek baseline at [focusY]: the one whose [tops]..[bottoms] span holds it,
         * else the one whose center is nearest; -1 with no rows. Rows are given in any order.
         */
        fun indexAtFocus(positions: IntArray, tops: IntArray, bottoms: IntArray, focusY: Int): Int {
            var best = -1
            var bestDist = Int.MAX_VALUE
            for (i in positions.indices) {
                if (positions[i] < 0) continue
                if (focusY >= tops[i] && focusY < bottoms[i]) return positions[i]
                val d = kotlin.math.abs((tops[i] + bottoms[i]) / 2 - focusY)
                if (d < bestDist) {
                    bestDist = d
                    best = positions[i]
                }
            }
            return best
        }

        /** A line's start for the seek baseline: m:ss (h:mm:ss past an hour). */
        fun formatTimestamp(ms: Long): String {
            val total = (ms.coerceAtLeast(0L) / 1000L)
            val h = total / 3600L
            val m = (total % 3600L) / 60L
            val s = total % 60L
            return if (h > 0) String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s) else String.format(java.util.Locale.ROOT, "%d:%02d", m, s)
        }

        /**
         * The horizontal squeeze (textScaleX) that fits a tier's widest forced
         * line into the row: 1 when it already fits, else just under the ratio
         * (0.5% margin for subpixel shaping), never below 0.5.
         */
        fun fitScaleX(maxLineWidthPx: Float, availableWidthPx: Float): Float {
            if (availableWidthPx <= 0f || maxLineWidthPx <= availableWidthPx) return 1f
            return ((availableWidthPx / maxLineWidthPx) * 0.995f).coerceIn(0.5f, 1f)
        }

        fun verticalPaddingDp(style: Style, credit: Boolean): Float = when {
            credit -> CREDIT_PAD_V_DP
            style == Style.APPLE -> APPLE_PAD_V_DP
            else -> SPOTIFY_PAD_V_DP
        }

        /** Tap ripple corner radius (dp): rows never flash a sharp rectangle. */
        const val ROW_RIPPLE_CORNER_DP = 12f

        /** The fading edge, capped at a fifth of the viewport so short in-place stages keep a readable middle. */
        fun fadingEdgePx(maxPx: Int, viewportPx: Int): Int = minOf(maxPx, (viewportPx / 5).coerceAtLeast(0))

        /**
         * Where the interlude's dot lane goes for the row at position: below
         * the active (anchor) row, or above the first row before any line is
         * active; nowhere outside an interlude.
         */
        fun interludeLaneSide(position: Int, shownActive: Int, interlude: Boolean): LaneSide = when {
            !interlude || position < 0 -> LaneSide.NONE
            shownActive < 0 -> if (position == 0) LaneSide.TOP else LaneSide.NONE
            position == shownActive -> LaneSide.BOTTOM
            else -> LaneSide.NONE
        }

        /** `[{id, startMs, text, translation}]`; garbage or a non-array gives no lines. */
        fun parse(json: String): List<LyricLine> {
            val arr = try {
                JSONArray(json)
            } catch (_: JSONException) {
                return emptyList()
            }
            val out = ArrayList<LyricLine>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                fun str(key: String) = if (o.isNull(key)) "" else o.optString(key)
                out += LyricLine(
                    id = str("id").ifEmpty { "$i" },
                    startMs = o.optLong("startMs", 0L),
                    text = str("text"),
                    translation = str("translation"),
                )
            }
            return out
        }

        /**
         * The space before the first row (an item decoration, not list
         * padding: padding that large leaves TalkBack's page scroll no
         * room): the first row starts just above the focus, without a canyon.
         */
        fun leadingSpace(viewportHeight: Int, paddingTop: Int, fraction: Float = LEADING_FRACTION): Int =
            max(0, (viewportHeight * fraction).toInt() - paddingTop)

        /**
         * The intro dot lane (above the first row, before any line is active):
         * the lane wanted, capped by the leading space it is carved out of so
         * a short viewport never pushes the first row down.
         */
        fun introLaneHeight(leadingSpace: Int, desiredLane: Int): Int = min(desiredLane, leadingSpace).coerceAtLeast(0)

        /** The space after the last row, so it can reach the focus (measured in a [boxHeight] box) too. */
        fun trailingSpace(viewportHeight: Int, paddingBottom: Int, boxHeight: Int = viewportHeight, fraction: Float = FOCUS_FRACTION): Int =
            max(0, viewportHeight - focusOffset(boxHeight, fraction) - paddingBottom)

        /** The scroll that puts a view's center at the focus of the box (a smooth scroller's dt). */
        fun focusDelta(viewStart: Int, viewEnd: Int, boxStart: Int, boxEnd: Int, fraction: Float = FOCUS_FRACTION): Int {
            val center = viewStart + (viewEnd - viewStart) / 2
            val focus = boxStart + focusOffset(boxEnd - boxStart, fraction)
            return focus - center
        }
    }

    var lines: List<LyricLine> = emptyList()
        private set
    var isUnsynced: Boolean = false
        private set
    var creditIndices: Set<Int> = emptySet()
        private set
    var style: Style = Style.SPOTIFY
    var geometry = LyricsGeometry.PORTRAIT

    /** Which side of a row the interlude's dot lane is on. */
    enum class LaneSide { NONE, TOP, BOTTOM }

    fun isCredit(index: Int): Boolean = index in creditIndices
    private var json: String? = null

    /** Optimistic highlight after a tap: the line, until the player reaches it or [SEEK_LOCK_MS] pass. */
    var lockIndex: Int = -1
        private set
    private var lockSince = 0L

    /** Whether json changed the lines. */
    fun setLinesJson(value: String): Boolean {
        if (value == json) return false
        json = value
        val parsed = parse(value)
        isUnsynced = parsed.size > 1 && parsed.all { it.startMs <= 0L }
        lines = if (isUnsynced) parsed else parsed.sortedBy { it.startMs }
        creditIndices = (0 until min(lines.size, CREDIT_SCAN_LINES)).filterTo(HashSet()) { isCreditText(lines[it].text) }
        clearLock()
        return true
    }

    /** The line playing at positionMs: -1 when unsynced, empty, or before the first line. */
    fun activeIndex(positionMs: Long): Int {
        if (isUnsynced || lines.isEmpty()) return -1
        var lo = 0
        var hi = lines.size - 1
        var found = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].startMs <= positionMs) {
                found = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return found
    }

    fun lockTo(index: Int, now: Long) {
        if (index !in lines.indices) return
        lockIndex = index
        lockSince = now
    }

    fun clearLock() {
        lockIndex = -1
    }

    /** The highlighted line: the tapped one while its lock holds, else the playing one. */
    fun effectiveActive(positionMs: Long, now: Long): Int {
        val playingIndex = activeIndex(positionMs)
        if (lockIndex >= 0) {
            if (playingIndex == lockIndex || now - lockSince >= SEEK_LOCK_MS) clearLock() else return lockIndex
        }
        return playingIndex
    }

    /**
     * The focus-lens tier of a row (0..3): its distance from the active line,
     * capped at 3. Before any line is active, row 0 is primed at tier 1 (no
     * row falsely active); unsynced lyrics have no focus (all tier 3).
     */
    fun emphasisTier(index: Int, active: Int): Int = when {
        isUnsynced -> MAX_TIER
        active < 0 -> min(MAX_TIER, index + 1)
        else -> min(MAX_TIER, abs(index - active))
    }

    fun rowAlpha(index: Int, active: Int): Float {
        val apple = style == Style.APPLE
        return when {
            isUnsynced -> ALPHA_UNSYNCED
            index == active -> if (index in creditIndices) ALPHA_CREDIT_ACTIVE else ALPHA_ACTIVE
            index in creditIndices -> if (apple) APPLE_ALPHA_CREDIT_INACTIVE else SPOTIFY_ALPHA_CREDIT_INACTIVE
            else -> {
                val tier = emphasisTier(index, active)
                // Before the first line every row is upcoming.
                val past = active >= 0 && index < active
                when {
                    apple && past -> when (tier) { 1 -> APPLE_ALPHA_PAST_1; 2 -> APPLE_ALPHA_PAST_2; else -> APPLE_ALPHA_PAST_3 }
                    apple -> when (tier) { 1 -> APPLE_ALPHA_UPCOMING_1; 2 -> APPLE_ALPHA_UPCOMING_2; else -> APPLE_ALPHA_UPCOMING_3 }
                    past -> when (tier) { 1 -> SPOTIFY_ALPHA_PAST_1; 2 -> SPOTIFY_ALPHA_PAST_2; else -> SPOTIFY_ALPHA_PAST_3 }
                    else -> when (tier) { 1 -> SPOTIFY_ALPHA_UPCOMING_1; 2 -> SPOTIFY_ALPHA_UPCOMING_2; else -> SPOTIFY_ALPHA_UPCOMING_3 }
                }
            }
        }
    }

    /**
     * Full size for the active line and credit lines; the other lyric lines
     * recede by tier (1 / 2 / >= 3), unsynced lines at one reading size.
     */
    fun rowScale(index: Int, active: Int): Float {
        val apple = style == Style.APPLE
        if (index in creditIndices) return 1f
        if (isUnsynced) return if (apple) APPLE_UNSYNCED_SCALE else SPOTIFY_UNSYNCED_SCALE
        return when (emphasisTier(index, active)) {
            0 -> 1f
            1 -> if (apple) APPLE_SCALE_1 else SPOTIFY_SCALE_1
            2 -> if (apple) APPLE_SCALE_2 else SPOTIFY_SCALE_2
            else -> if (apple) APPLE_SCALE_3 else SPOTIFY_SCALE_3
        }
    }

    /**
     * The resting offset (dp): always 0 in both styles, so N-1, N and N+1
     * keep a constant center-to-center pitch while N magnifies in place. Only
     * Apple's transient cascade wave moves rows, and it returns to 0.
     */
    @Suppress("UNUSED_PARAMETER")
    fun restingOffsetDp(index: Int, active: Int): Float = 0f

    /** How many rows away from the active line (from row 0's slot before any is active). */
    fun blurDistance(index: Int, active: Int): Int = if (active < 0) index else abs(index - active)

    /**
     * An instrumental gap at positionMs: before a first line starting ≥ 5 s
     * in, or within a ≥ 5 s gap to the next line once the active line is
     * blank or 4 s old.
     */
    fun isInterlude(positionMs: Long): Boolean {
        if (isUnsynced || lines.isEmpty()) return false
        val idx = activeIndex(positionMs)
        if (idx < 0) return lines[0].startMs >= INTERLUDE_GAP_MS && positionMs < lines[0].startMs
        val cur = lines[idx]
        val next = lines.getOrNull(idx + 1) ?: return false
        if (next.startMs - cur.startMs < INTERLUDE_GAP_MS) return false
        return cur.text.isBlank() || positionMs - cur.startMs >= INTERLUDE_ELAPSED_MS
    }

    /** The next time after positionMs at which the active line or the interlude may change (null: none). */
    fun nextBoundary(positionMs: Long): Long? {
        if (isUnsynced || lines.isEmpty()) return null
        val idx = activeIndex(positionMs)
        val nextStart = lines.getOrNull(idx + 1)?.startMs
        val interludeAt = if (idx >= 0) lines[idx].startMs + INTERLUDE_ELAPSED_MS else null
        return listOfNotNull(nextStart, interludeAt).filter { it > positionMs }.minOrNull()
    }
}

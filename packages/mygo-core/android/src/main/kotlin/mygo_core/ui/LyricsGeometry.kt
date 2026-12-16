package mygo_core.ui

import kotlin.math.max
import kotlin.math.min

/**
 * Where one lyrics view puts its lines, set by its host: the focus line (and with it the room before
 * the first row and after the last, the seek baseline and the intro dots), the edge fades and the text
 * scale. [PORTRAIT] is the portrait page's. A landscape stage ([stage]) is short, so its focus sits
 * just above the middle and its fades are shallow enough to leave a wrapped line and its translation whole.
 */
data class LyricsGeometry(
    val focusFraction: Float = LyricsController.FOCUS_FRACTION,
    val leadingFraction: Float = LyricsController.LEADING_FRACTION,
    val fadingEdgeDp: Float = LyricsController.FADING_EDGE_DP,
    /** The fade's cap as a share of the viewport. */
    val fadingShare: Float = 0.2f,
    val textScale: Float = 1f,
) {
    fun focusOffset(viewportHeight: Int): Int = LyricsController.focusOffset(viewportHeight, focusFraction)

    fun leadingSpace(viewportHeight: Int, paddingTop: Int): Int = LyricsController.leadingSpace(viewportHeight, paddingTop, leadingFraction)

    fun trailingSpace(viewportHeight: Int, paddingBottom: Int, boxHeight: Int = viewportHeight): Int =
        LyricsController.trailingSpace(viewportHeight, paddingBottom, boxHeight, focusFraction)

    fun focusDelta(viewStart: Int, viewEnd: Int, boxStart: Int, boxEnd: Int): Int =
        LyricsController.focusDelta(viewStart, viewEnd, boxStart, boxEnd, focusFraction)

    fun fadingEdgePx(maxPx: Int, viewportPx: Int): Int = min(maxPx, (viewportPx * fadingShare).toInt().coerceAtLeast(0))

    /**
     * What an sp size is multiplied by: the larger of [textScale] and the system's font scale wins, never their
     * product, so a large system font on a large stage doesn't fill the screen with one line.
     * Unscaled (portrait) text keeps to the system's scale, small ones included.
     */
    fun textBoost(fontScale: Float): Float = if (fontScale <= 0f || textScale <= 1f) 1f else max(1f, textScale / fontScale)

    companion object {
        val PORTRAIT = LyricsGeometry()
        const val STAGE_FADING_EDGE_DP = 44f
        const val STAGE_FADING_SHARE = 0.14f
        /** The first row starts this much (of the viewport) above the focus, so a one-line row can center on it. */
        const val STAGE_LEAD = 0.04f

        /** A stage focused at [focusFraction] (0 or less: [PORTRAIT]'s place), its text scaled by [textScale]. */
        fun of(focusFraction: Float, textScale: Float): LyricsGeometry {
            val scale = if (textScale.isNaN()) 1f else textScale.coerceIn(1f, 2f)
            if (focusFraction.isNaN() || focusFraction <= 0f) return LyricsGeometry(textScale = scale)
            val focus = focusFraction.coerceIn(0.1f, 0.6f)
            return LyricsGeometry(focus, focus - STAGE_LEAD, STAGE_FADING_EDGE_DP, STAGE_FADING_SHARE, scale)
        }
    }
}

package mygo_core.ui

import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.doOnPreDraw
import androidx.recyclerview.widget.RecyclerView

/**
 * Starting and leaving the picking of lines changes every row's height at once (room
 * for the frames, the interlude's lane). Each row keeps the place it was drawn at and
 * eases from there to its new one, so the page never jumps.
 */
internal class LyricsPickTransition(private val list: RecyclerView, private val applyRowStates: () -> Unit) {
    /** Waits for the next layout; one a detach dropped is simply replaced. */
    private var preDraw: OneShotPreDrawListener? = null
    /** Puts the active line exactly at the focus once laid out, before the rows' new places are read. */
    private var settle: (() -> Unit)? = null
    private val clipAgain = Runnable {
        list.clipChildren = true
        for (row in rows()) row.easesBlur = false
    }

    /** Call before the rows change: after the layout that follows, they set off from where they are now. */
    fun begin() {
        settle = null
        for (row in rows()) {
            row.holdPlace()
            row.easesBlur = true
        }
        // A row shrinking back draws past its new bounds until its texts have closed up.
        list.clipChildren = false
        list.removeCallbacks(clipAgain)
        list.postDelayed(clipAgain, UNCLIPPED_MS)
        preDraw?.removeListener()
        preDraw = list.doOnPreDraw {
            settle?.invoke()
            settle = null
            val rows = rows()
            val shifts = rows.map { it.releasePlace() }
            for ((i, row) in rows.withIndex()) nearest(shifts, i)?.let(row::shiftBy)
            applyRowStates()
        }
    }

    /**
     * After picking: the active line back at the focus. On screen, the list goes there at once and
     * the rows' own easing covers it (one movement, not two); out of sight, it scrolls there,
     * or from too far to scroll it fades in there.
     */
    fun recenter(focus: LyricsFocusScroll, animate: Boolean) {
        val here = animate && focus.activeLineLaidOut()
        if (here) settle = focus::correctNow
        if (animate && !focus.activeLineNear()) {
            list.alpha = 0f
            list.animate().alpha(1f).setDuration(LyricsController.APPLE_ROW_ANIM_MS).start()
        }
        focus.scrollToActive(smooth = animate && !here)
    }

    private fun rows(): List<LyricRowView> = (0 until list.childCount).mapNotNull { list.getChildAt(it) as? LyricRowView }

    companion object {
        /** Outlasts either style's row animation. */
        private const val UNCLIPPED_MS = 400L

        /** Row i's own shift, or (a row that just came into view) its nearest neighbor's, so they move as one. */
        fun nearest(shifts: List<Float?>, i: Int): Float? =
            shifts.indices.filter { shifts[it] != null }.minByOrNull { kotlin.math.abs(it - i) }?.let { shifts[it] }
    }
}

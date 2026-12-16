package mygo_core.ui

import android.content.Context
import android.util.DisplayMetrics
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView

/**
 * [LyricsRootView]'s centering of the active line at the focus: smooth or
 * instant scrolls (with the exact-center correction), the re-center after a
 * style change or a resize, the lane-fenced smooth scroll, and what is owed
 * while hidden. Runnables are posted on [host], so its detach removes them.
 */
internal class LyricsFocusScroll(
    private val host: View,
    private val list: RecyclerView,
    private val layoutManager: LinearLayoutManager,
    private val controller: LyricsController,
    private val dp: (Float) -> Float,
    private val isLive: () -> Boolean,
    private val isFollowPaused: () -> Boolean,
    private val shownActive: () -> Int,
    /** The list height → the height its focus is measured against ([LyricsController.focusBoxHeight]). */
    private val focusBox: (Int) -> Int,
) {
    private var focusIndex = -1
    /** Centerings asked for (or cut short) while hidden, done on becoming visible. */
    private val focusDeferral = FocusDeferral()
    private var focusCorrectionPosted = false
    private var refocusPosted = false
    /** The exact-center correction after an instant scroll (posted on the host, so detach can remove it). */
    private val focusCorrection = Runnable {
        focusCorrectionPosted = false
        correctToFocus(focusIndex)
    }
    /** A resize keeps an unsynced sheet where the reader left it (only new lyrics start it over). */
    private val refocus = Runnable {
        refocusPosted = false
        if (!isFollowPaused() && !controller.isUnsynced) scrollToActive(smooth = false)
    }
    /**
     * A style change re-measured the rows: the active line is re-centered only
     * after the list has laid out the new heights (kept while hidden or cut short).
     */
    private var styleLayoutPending = false
    private var styleLayoutHook: View.OnLayoutChangeListener? = null
    private var styleRefocusPosted = false
    private val styleRefocus = Runnable {
        styleRefocusPosted = false
        styleLayoutPending = false
        if (isLive() && !isFollowPaused() && controller.lines.isNotEmpty()) scrollToActive(smooth = false)
    }
    /** A smooth scroll held until the layout reflects a changed interlude lane (see [queueLaneScroll]). */
    private val laneFence = LaneScrollFence()
    private var laneLayoutHook: View.OnLayoutChangeListener? = null
    private var laneFallback: Runnable? = null

    /** Row heights changed (a style change): re-center the active line once the list has laid them out. */
    fun onStyleChanged() {
        host.removeCallbacks(refocus)
        refocusPosted = false
        styleLayoutPending = true
        if (isLive()) schedulePostLayoutRefocus() else focusDeferral.request(false)
    }

    /** The height changed: the edge space (and the focus) moved, so the active row is re-centered. */
    fun onHeightChanged() {
        host.removeCallbacks(refocus)
        refocusPosted = false
        if (focusDeferral.request(isLive())) refocusPosted = host.post(refocus)
    }

    /** A centering is owed from while hidden: a line change landing as the view shows jumps, no stale scroll. */
    fun isPending(): Boolean = focusDeferral.pending

    /** Visible again: a centering asked for (or cut short) while hidden, unless one was just done. */
    fun onVisible() {
        val owed = focusDeferral.onVisible(isFollowPaused(), controller.lines.isNotEmpty())
        // A style changed while hidden: re-centered once the new row heights are laid out.
        // An owed centering lands at once: switching to the lyrics shows the current line, no catch-up scroll.
        if (styleLayoutPending) schedulePostLayoutRefocus() else if (owed) scrollToActive(smooth = FocusDeferral.OWED_SCROLL_SMOOTH)
    }

    /**
     * Consumes [styleLayoutPending]: an instant re-center after the list's next
     * layout (a one-shot listener that posts it, outside the layout pass), or
     * posted at once when no layout is pending.
     */
    private fun schedulePostLayoutRefocus() {
        clearStyleRefocus()
        if (list.isLayoutRequested) {
            val hook = object : View.OnLayoutChangeListener {
                override fun onLayoutChange(v: View, left: Int, top: Int, right: Int, bottom: Int, oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int) {
                    list.removeOnLayoutChangeListener(this)
                    if (styleLayoutHook === this) styleLayoutHook = null
                    styleRefocusPosted = host.post(styleRefocus)
                }
            }
            styleLayoutHook = hook
            list.addOnLayoutChangeListener(hook)
        } else {
            styleRefocusPosted = host.post(styleRefocus)
        }
    }

    /** Drops a scheduled style re-center ([styleLayoutPending] stays, for the next visible pass). */
    private fun clearStyleRefocus() {
        styleLayoutHook?.let { list.removeOnLayoutChangeListener(it) }
        styleLayoutHook = null
        host.removeCallbacks(styleRefocus)
        styleRefocusPosted = false
    }

    fun scrollToActive(smooth: Boolean, afterLayout: Boolean = false) {
        // Any held lane scroll is superseded by this request, whatever it does.
        cancelLaneScroll()
        // Hidden: nothing posted to run unseen; centered once visible again (syncRunning).
        if (!focusDeferral.request(isLive())) return
        if (controller.lines.isEmpty() || controller.isUnsynced) {
            if (shownActive() == Int.MIN_VALUE || controller.isUnsynced) layoutManager.scrollToPositionWithOffset(0, 0)
            return
        }
        val index = shownActive().coerceAtLeast(0)
        if (smooth && activeLineNear() && list.height > 0) {
            if (afterLayout) queueLaneScroll() else startFocusScroll(index)
            return
        }
        // Instant: lay it out near the focus, then correct to the exact center once measured.
        val estimate = layoutManager.findViewByPosition(index)?.height ?: dp(52f).toInt()
        list.stopScroll()
        layoutManager.scrollToPositionWithOffset(index, controller.geometry.focusOffset(focusBox(list.height)) - estimate / 2 - list.paddingTop)
        focusIndex = index
        host.removeCallbacks(focusCorrection)
        focusCorrectionPosted = host.post(focusCorrection)
    }

    /**
     * The smooth scroll once the list has laid out its new lane (a one-shot
     * layout listener; a post when no layout is pending), measured where the
     * lane now is. Fenced: a later request, a cancel or a detach drops it, and
     * it never animates an unsynced, emptied, browsed or hidden list.
     */
    private fun queueLaneScroll() {
        cancelLaneScroll()
        val gen = laneFence.arm()
        val fire = {
            clearLaneHooks()
            val eligible = isLive() && !controller.isUnsynced && controller.lines.isNotEmpty() && !isFollowPaused()
            if (laneFence.fire(gen, eligible)) startFocusScroll(shownActive().coerceAtLeast(0))
        }
        val hook = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fire() }
        laneLayoutHook = hook
        list.addOnLayoutChangeListener(hook)
        if (!list.isLayoutRequested) {
            val fallback = Runnable { fire() }
            laneFallback = fallback
            host.post(fallback)
        }
    }

    private fun clearLaneHooks() {
        laneLayoutHook?.let { list.removeOnLayoutChangeListener(it) }
        laneLayoutHook = null
        laneFallback?.let { host.removeCallbacks(it) }
        laneFallback = null
    }

    /** Drops a held lane scroll: whether one was pending. */
    private fun cancelLaneScroll(): Boolean {
        clearLaneHooks()
        return laneFence.cancel()
    }

    private fun startFocusScroll(index: Int) {
        // (a SmoothScroller instance is single-use)
        layoutManager.startSmoothScroll(FocusScroller(host.context).also { it.targetPosition = index })
    }

    /** Near enough to scroll to; from further the list jumps. */
    fun activeLineNear(): Boolean {
        val index = shownActive().coerceAtLeast(0)
        val first = layoutManager.findFirstVisibleItemPosition()
        return first != RecyclerView.NO_POSITION && index >= first - 8 && index <= layoutManager.findLastVisibleItemPosition() + 8
    }

    fun activeLineLaidOut(): Boolean = layoutManager.findViewByPosition(shownActive().coerceAtLeast(0)) != null

    /** The exact-center correction an instant scroll posted, now (the rows are laid out). */
    fun correctNow() {
        host.removeCallbacks(focusCorrection)
        focusCorrectionPosted = false
        correctToFocus(shownActive().coerceAtLeast(0))
    }

    private fun correctToFocus(index: Int) {
        if (index < 0) return
        val v = layoutManager.findViewByPosition(index) ?: return
        val dy = -controller.geometry.focusDelta(v.top, v.bottom, 0, focusBox(list.height))
        if (dy != 0) list.scrollBy(0, dy)
    }

    private inner class FocusScroller(ctx: Context) : LinearSmoothScroller(ctx) {
        // The row itself (not its decorated bounds: the first and last rows
        // carry the edge space) centered at the focus of the whole viewport.
        override fun calculateDyToMakeVisible(view: View, snapPreference: Int): Int =
            controller.geometry.focusDelta(view.top, view.bottom, 0, focusBox(list.height))

        override fun calculateSpeedPerPixel(displayMetrics: DisplayMetrics): Float = 90f / displayMetrics.densityDpi
    }

    /** Stops centering (hidden or detached); one under way is owed for when visible again. */
    fun cancelFocusing() {
        val laneScrollHeld = cancelLaneScroll()
        clearStyleRefocus()
        if (focusCorrectionPosted || refocusPosted || laneScrollHeld || list.scrollState != RecyclerView.SCROLL_STATE_IDLE || layoutManager.isSmoothScrolling) {
            focusDeferral.interrupted()
        }
        host.removeCallbacks(focusCorrection)
        host.removeCallbacks(refocus)
        focusCorrectionPosted = false
        refocusPosted = false
        list.stopScroll()
    }
}

/**
 * Whether the lyrics owe the active line a re-center: one asked for while
 * hidden (a prop or size change) is not posted then, nor is one a hide cut
 * short (a smooth scroll, a posted correction) left half done; either is
 * owed until the view is visible again, and then done unless the listener
 * is browsing (resuming the follow re-centers anyway).
 */
class FocusDeferral {
    companion object {
        /** A centering owed while hidden is never animated when it is paid (an instant jump, motion on or off). */
        const val OWED_SCROLL_SMOOTH = false
    }

    var pending: Boolean = false
        private set

    /** A centering is wanted: true to do it now (visible), false (hidden) to owe it. */
    fun request(visible: Boolean): Boolean {
        pending = !visible
        return visible
    }

    /** Hidden with a centering under way: owed. */
    fun interrupted() {
        pending = true
    }

    /** Became visible: whether to re-center now (then no longer owed). */
    fun onVisible(followPaused: Boolean, hasLines: Boolean): Boolean {
        if (!pending || followPaused || !hasLines) return false
        pending = false
        return true
    }
}

/**
 * Fences the smooth scroll held until the layout reflects a changed interlude
 * lane: each request (and each cancel) starts a new generation, so a held
 * scroll that is superseded, cancelled or fires twice never runs, and one that
 * fires runs only while still eligible (live, synced lines, following).
 */
class LaneScrollFence {
    var generation: Long = 0L
        private set
    var pending: Boolean = false
        private set

    /** A new held scroll; the generation its callback must present. */
    fun arm(): Long {
        generation++
        pending = true
        return generation
    }

    /** Drops any held scroll: whether one was pending. */
    fun cancel(): Boolean {
        val was = pending
        generation++
        pending = false
        return was
    }

    /** The held scroll's callback: whether to scroll now (current generation, once, and eligible). */
    fun fire(gen: Long, eligible: Boolean): Boolean {
        if (!pending || gen != generation) return false
        pending = false
        return eligible
    }
}

package mygo_core.ui

import android.app.Activity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.widget.AbsSeekBar
import android.widget.EditText
import android.widget.Switch
import androidx.appcompat.widget.SwitchCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.slider.RangeSlider
import com.google.android.material.slider.Slider
import dev.asuka.AsukaContainer
import dev.asuka.AsukaOverlay
import dev.asuka.AsukaStack
import dev.asuka.AsukaTabs
import java.util.Collections
import java.util.WeakHashMap

/**
 * Swipes between [AsukaTabs] pages: a [Window.Callback] wrapper (outside [HorizontalScrollPriority]'s)
 * arms on a DOWN on a tab's root page, decides with [decideTabSwipe] before each MOVE reaches the tree,
 * and on capture cancels the tree's gesture and drags the pages itself ([TabPager]). A DOWN on the tab content
 * mid-slide between adjacent tabs pauses the pages where they are and defers: a tap or a vertical scroll lets
 * the slide finish (the destination page gets the press), a horizontal drag goes on from there. Main thread only.
 */
internal class TabSwipeCallback(private val activity: Activity, private val delegate: Window.Callback) :
    Window.Callback by delegate {
    private val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
    private var tabs: AsukaTabs? = null
    private var pageView: View? = null
    private var downHit: View? = null
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var tracker: VelocityTracker? = null
    private var dragging = false
        set(v) {
            field = v
            syncDragging()
        }
    /** A drag aborted mid-gesture: the tree already had its CANCEL, so the rest goes nowhere. */
    private var swallowing = false
    private var dragFrom = 0
    private var dragOriginX = 0f
    private var currentDx = 0f
    private var pageWidth = 0f
    /** A slide caught mid-flight, paused with page caughtFrom at caughtDx until the gesture shows what it is. */
    private var caughtPending = false
        set(v) {
            field = v
            syncDragging()
        }
    /** The caught DOWN went to the tree (the destination page or an empty spot), so the rest follows it. */
    private var caughtForwardedDown = false
    private var caughtFrom = 0
    private var caughtDx = 0f
    private var caughtPageWidth = 0f

    private fun syncDragging() {
        if (dragging || caughtPending) draggingCallbacks.add(this) else draggingCallbacks.remove(this)
    }

    override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
        val ev = event ?: return delegate.dispatchTouchEvent(null)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val decor = activity.window?.peekDecorView()
                if (!dragging && !caughtPending && decor is ViewGroup) armCaughtSlide(decor, ev)?.let { return it }
                decor?.let { TabPager.finishAnimationsOutsideBar(it, ev.x, ev.y) }
                if (dragging || caughtPending) tabs?.let { TabPager.resetPages(it) }
                reset()
                val handled = delegate.dispatchTouchEvent(ev)
                // Empty spots of a page take no DOWN, and still swipe.
                arm(ev)
                return handled
            }
            MotionEvent.ACTION_MOVE -> when {
                dragging -> return onDragMove(ev)
                caughtPending -> return onCaughtMove(ev)
                swallowing -> return true
                tabs != null -> return onArmedMove(ev)
            }
            MotionEvent.ACTION_POINTER_UP -> if (onPointerUp(ev)) return true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    onRelease(ev)
                    return true
                }
                if (caughtPending) return onCaughtRelease(ev)
                val swallowed = swallowing
                reset()
                if (swallowed) return true
            }
            else -> if (dragging || swallowing || (caughtPending && !caughtForwardedDown)) return true
        }
        return delegate.dispatchTouchEvent(ev)
    }

    private fun arm(ev: MotionEvent) {
        val decor = activity.window?.peekDecorView() as? ViewGroup ?: return
        val x = ev.x
        val y = ev.y
        val hit = HorizontalScrollPriority.topmostHit(decor, x, y)
        val (t, page, from) = resolveTarget(decor, hit, x, y) ?: return
        if (hasVisibleModalOverlay(decor) || !stackAtRoot(page) || blockedPath(from, page)) return
        TabPager.attachToTabs(t)
        tabs = t
        pageView = page
        downHit = from
        activePointerId = ev.getPointerId(0)
        downX = x
        downY = y
        tracker = VelocityTracker.obtain().also { it.addMovement(ev) }
    }

    /**
     * A DOWN on the content of tabs sliding between adjacent tabs (not the bar, no modal overlay, the tab it
     * goes on from at its root, nothing on the path owning drags) pauses the slide where it is, committing a
     * settling swipe's tab. The DOWN reaches the tree only on the destination page or an empty spot, never a
     * departing page's control. Null when nothing was caught; otherwise the DOWN's result.
     */
    private fun armCaughtSlide(decor: ViewGroup, ev: MotionEvent): Boolean? {
        val t = TabPager.slidingTabs(decor) ?: return null
        val x = ev.x
        val y = ev.y
        if (!t.isAttachedToWindow || !t.isShown || hasVisibleModalOverlay(decor)) return null
        if (t.bar.visibility == View.VISIBLE && containsWindowPoint(t.bar, x, y)) return null
        val under = t.pages.map { it.view }.firstOrNull { it.visibility == View.VISIBLE && containsWindowPoint(it, x, y) } ?: return null
        val hit = HorizontalScrollPriority.topmostHit(decor, x, y)
        // On one of the moving pages (an empty spot passes through to the tabs); anything over them is left alone.
        if (hit != null && !isAncestorOrSelf(hit, t)) {
            if (!isAncestorOrSelf(under, hit) || blockedPath(hit, under)) return null
        }
        val caught = TabPager.catchSlide(t) { stackAtRoot(it) } ?: return null
        val destPage = t.pages[caught.from].view
        val onDest = hit != null && isAncestorOrSelf(destPage, hit)
        val forwardDown = hit == null || onDest || isAncestorOrSelf(hit, t)
        reset()
        tabs = t
        pageView = destPage
        downHit = if (onDest) hit else null
        activePointerId = ev.getPointerId(0)
        downX = x
        downY = y
        tracker = VelocityTracker.obtain().also { it.addMovement(ev) }
        caughtFrom = caught.from
        caughtDx = caught.dx
        caughtPageWidth = caught.pageWidth
        caughtForwardedDown = forwardDown
        caughtPending = true
        return if (forwardDown) delegate.dispatchTouchEvent(ev) else true
    }

    /** A caught slide's MOVE: a horizontal drag takes the pages on from where they wait, anything else lets go. */
    private fun onCaughtMove(ev: MotionEvent): Boolean {
        val t = tabs
        val fwd = caughtForwardedDown
        if (t == null || !t.isAttachedToWindow || t.selected != caughtFrom) {
            // The tabs went, or the core selected another tab: the pages go back in place, the tree keeps its gesture.
            t?.let { TabPager.resetPages(it) }
            reset()
            swallowing = !fwd
            return if (fwd) delegate.dispatchTouchEvent(ev) else true
        }
        val idx = ev.findPointerIndex(activePointerId)
        if (idx < 0) return if (fwd) delegate.dispatchTouchEvent(ev) else true
        tracker?.addMovement(ev)
        val x = ev.getX(idx)
        val dx = x - downX
        val dy = ev.getY(idx) - downY
        val canSwitch = canMoveCaught(caughtDx, dx, caughtFrom, t.pages.size, TabPager.isRtl(t))
        val page = pageView
        val childCanScroll = page != null && hasHorizontalScrollerInDir(downHit, page, dragScrollDirection(dx))
        when (decideTabSwipe(dx, dy, touchSlop, canSwitch, childCanScroll)) {
            TabSwipeDecision.YIELD -> {
                // A scroll (vertical, or a scroller that can still move) belongs to the tree: the slide finishes.
                val from = caughtFrom
                val cdx = caughtDx
                val w = caughtPageWidth
                reset()
                swallowing = !fwd
                if (!TabPager.isSliding(t)) TabPager.settleSwipe(t, from, cdx, step = 0, vx = 0f, pageWidth = w)
            }
            TabSwipeDecision.UNDECIDED -> Unit
            TabSwipeDecision.CAPTURE -> {
                if (fwd) cancelTree(ev)
                dragCaught(t, x)
                return true
            }
        }
        return if (fwd) delegate.dispatchTouchEvent(ev) else true
    }

    /** The drag goes on from the caught pages (page caughtFrom at caughtDx), with no jump past the slop. */
    private fun dragCaught(t: AsukaTabs, x: Float) {
        dragging = true
        caughtPending = false
        caughtForwardedDown = false
        dragFrom = caughtFrom
        pageWidth = caughtPageWidth
        dragOriginX = initialDragOriginX(downX, x, touchSlop) - caughtDx
        val rtl = TabPager.isRtl(t)
        currentDx = clampTabDragDx(x - dragOriginX, pageWidth, rtl, dragFrom > 0, dragFrom < t.pages.size - 1)
        if (currentDx != 0f) TabPager.warmUpIfEmpty(t, dragFrom, dragFrom + logicalTabStep(currentDx, rtl))
        TabPager.placeDragPages(t, dragFrom, currentDx, pageWidth)
    }

    /**
     * A caught slide released without a drag (a tap, a long press): the tree gets the UP with the pages still
     * where its DOWN landed, then the slide finishes toward the caught tab.
     */
    private fun onCaughtRelease(ev: MotionEvent): Boolean {
        val t = tabs
        val from = caughtFrom
        val cdx = caughtDx
        val w = caughtPageWidth
        val fwd = caughtForwardedDown
        reset()
        val handled = if (fwd) delegate.dispatchTouchEvent(ev) else true
        if (t != null && t.isAttachedToWindow && t.selected == from && !TabPager.isSliding(t)) {
            TabPager.settleSwipe(t, from, cdx, step = 0, vx = 0f, pageWidth = w)
        } else if (t != null && !TabPager.isSliding(t)) {
            TabPager.resetPages(t)
        }
        return handled
    }

    private fun onArmedMove(ev: MotionEvent): Boolean {
        val t = tabs
        val page = pageView
        val idx = ev.findPointerIndex(activePointerId)
        if (t == null || page == null || idx < 0 || !t.isAttachedToWindow || !page.isAttachedToWindow || t.current?.view !== page) {
            reset()
            return delegate.dispatchTouchEvent(ev)
        }
        tracker?.addMovement(ev)
        val x = ev.getX(idx)
        val dx = x - downX
        val dy = ev.getY(idx) - downY
        val rtl = TabPager.isRtl(t)
        val step = logicalTabStep(dx, rtl)
        val canSwitch = step != 0 && (t.selected + step) in t.pages.indices
        val childCanScroll = hasHorizontalScrollerInDir(downHit, page, dragScrollDirection(dx))
        when (decideTabSwipe(dx, dy, touchSlop, canSwitch, childCanScroll)) {
            TabSwipeDecision.YIELD -> reset()
            TabSwipeDecision.UNDECIDED -> Unit
            TabSwipeDecision.CAPTURE -> {
                capture(ev, t, page, x, step)
                return true
            }
        }
        return delegate.dispatchTouchEvent(ev)
    }

    /** The tree lets go (scrollers, refresh, presses), and the pages follow the finger from here. */
    private fun capture(ev: MotionEvent, t: AsukaTabs, page: View, x: Float, step: Int) {
        cancelTree(ev)
        dragging = true
        dragFrom = t.selected
        dragOriginX = initialDragOriginX(downX, x, touchSlop)
        pageWidth = page.width.toFloat()
        val rtl = TabPager.isRtl(t)
        currentDx = clampTabDragDx(x - dragOriginX, pageWidth, rtl, dragFrom > 0, dragFrom < t.pages.size - 1)
        TabPager.warmUpIfEmpty(t, dragFrom, dragFrom + step)
        TabPager.placeDragPages(t, dragFrom, currentDx, pageWidth)
    }

    private fun cancelTree(ev: MotionEvent) {
        val cancel = MotionEvent.obtain(ev)
        try {
            cancel.action = MotionEvent.ACTION_CANCEL
            delegate.dispatchTouchEvent(cancel)
        } finally {
            cancel.recycle()
        }
    }

    private fun onDragMove(ev: MotionEvent): Boolean {
        val t = tabs ?: return true
        if (!t.isAttachedToWindow || t.selected != dragFrom) {
            // The tabs went, or the core selected another tab: drop the drag, keep the rest of the gesture.
            TabPager.resetPages(t)
            reset()
            swallowing = true
            return true
        }
        val idx = ev.findPointerIndex(activePointerId)
        if (idx < 0) return true
        tracker?.addMovement(ev)
        val rtl = TabPager.isRtl(t)
        val dx = clampTabDragDx(ev.getX(idx) - dragOriginX, pageWidth, rtl, dragFrom > 0, dragFrom < t.pages.size - 1)
        if (dx != 0f) TabPager.warmUpIfEmpty(t, dragFrom, dragFrom + logicalTabStep(dx, rtl))
        currentDx = dx
        TabPager.placeDragPages(t, dragFrom, dx, pageWidth)
        return true
    }

    /** Another finger takes over when the tracked one lifts, the drag (or the start point) rebased on it. */
    private fun onPointerUp(ev: MotionEvent): Boolean {
        val consume = dragging || swallowing || (caughtPending && !caughtForwardedDown)
        if (tabs == null || ev.getPointerId(ev.actionIndex) != activePointerId) return consume
        val next = (0 until ev.pointerCount).firstOrNull { it != ev.actionIndex } ?: return consume
        val newX = ev.getX(next)
        if (dragging) {
            dragOriginX += newX - ev.getX(ev.actionIndex)
        } else {
            downX = newX
            downY = ev.getY(next)
        }
        activePointerId = ev.getPointerId(next)
        return consume
    }

    private fun onRelease(ev: MotionEvent) {
        val t = tabs
        val up = ev.actionMasked == MotionEvent.ACTION_UP
        var vx = 0f
        var dx = currentDx
        if (up) {
            if (t != null) {
                val idx = ev.findPointerIndex(activePointerId)
                if (idx >= 0) {
                    dx = clampTabDragDx(ev.getX(idx) - dragOriginX, pageWidth, TabPager.isRtl(t), dragFrom > 0, dragFrom < t.pages.size - 1)
                }
            }
            tracker?.let {
                it.addMovement(ev)
                it.computeCurrentVelocity(1000)
                vx = it.getXVelocity(activePointerId)
            }
        }
        val from = dragFrom
        val w = pageWidth
        reset()
        if (t == null) return
        val density = t.resources.displayMetrics.density
        val rtl = TabPager.isRtl(t)
        val step = if (up) decideTabSettle(dx, w, vx, density, rtl, from > 0, from < t.pages.size - 1) else 0
        TabPager.settleSwipe(t, from, dx, step, vx, w)
    }

    private fun reset() {
        tabs = null
        pageView = null
        downHit = null
        activePointerId = MotionEvent.INVALID_POINTER_ID
        dragging = false
        swallowing = false
        currentDx = 0f
        caughtPending = false
        caughtForwardedDown = false
        caughtFrom = 0
        caughtDx = 0f
        caughtPageWidth = 0f
        tracker?.recycle()
        tracker = null
    }

    internal companion object {
        /** The callbacks dragging pages now (weak: a gone window never counts). */
        private val draggingCallbacks: MutableSet<TabSwipeCallback> = Collections.newSetFromMap(WeakHashMap())

        /** Whether pages are being dragged in any window (idle warm-ups wait). */
        fun anyDragging(): Boolean = draggingCallbacks.isNotEmpty()

        /**
         * The tabs and root page under (x, y) and where the walk up from the press starts: the hit itself,
         * or the page when the spot is empty (the hit passes through to the tabs or what holds them).
         */
        fun resolveTarget(decor: ViewGroup, hit: View?, x: Float, y: Float): Triple<AsukaTabs, View, View>? {
            var child: View? = hit
            var p = hit?.parent
            while (child != null && p is View) {
                if (p is AsukaTabs && p.current?.view === child && eligible(p, child)) return Triple(p, child, hit!!)
                child = p
                p = p.parent
            }
            val t = firstTabs(decor) ?: return null
            val page = t.current?.view ?: return null
            if (!eligible(t, page) || (hit != null && !isAncestorOrSelf(hit, t)) || !containsWindowPoint(page, x, y)) return null
            return Triple(t, page, page)
        }

        fun eligible(t: AsukaTabs, page: View): Boolean =
            t.isShown && t.pages.size > 1 && t.width > 0 && page.visibility == View.VISIBLE && page.width > 0

        fun firstTabs(v: View): AsukaTabs? {
            if (v.visibility != View.VISIBLE) return null
            if (v is AsukaTabs && v.pages.size > 1) return v
            if (v is ViewGroup) for (i in 0 until v.childCount) firstTabs(v.getChildAt(i))?.let { return it }
            return null
        }

        fun isAncestorOrSelf(a: View, v: View): Boolean {
            var c: View? = v
            while (c != null) {
                if (c === a) return true
                c = c.parent as? View
            }
            return false
        }

        fun containsWindowPoint(v: View, x: Float, y: Float): Boolean {
            val at = IntArray(2)
            v.getLocationInWindow(at)
            return x >= at[0] && y >= at[1] && x < at[0] + v.width && y < at[1] + v.height
        }

        fun hasVisibleModalOverlay(v: View): Boolean {
            if (v.visibility != View.VISIBLE) return false
            if (v is AsukaOverlay && v.modal && v.childCount > 0) return true
            if (v is ViewGroup) for (i in 0 until v.childCount) if (hasVisibleModalOverlay(v.getChildAt(i))) return true
            return false
        }

        /** Tab swipes only at a tab's root: its (first, outermost) stack shows no pushed screen. */
        fun stackAtRoot(page: View): Boolean {
            val queue = ArrayDeque<View>()
            queue.add(page)
            while (queue.isNotEmpty()) {
                val v = queue.removeFirst()
                if (v is AsukaStack) return v.screens.size <= 1
                if (v is ViewGroup && (v === page || v !is AsukaTabs)) for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
            return true
        }

        /** Whether something between the press and the page owns horizontal drags or is mid-gesture. */
        fun blockedPath(from: View, page: View): Boolean {
            var v: View? = from
            while (v != null && v !== page) {
                if (v is AsukaContainer && v.gestures != null) return true
                if (v is RecyclerView && v.scrollState == RecyclerView.SCROLL_STATE_DRAGGING) return true
                if (v is EditText && v.isFocused) return true
                if (v is AbsSeekBar || v is Slider || v is RangeSlider || v is Switch || v is SwitchCompat) return true
                v = v.parent as? View
            }
            return false
        }

        /** Whether a scroller between the press and the page can still move content toward dir. */
        fun hasHorizontalScrollerInDir(from: View?, page: View, dir: Int): Boolean {
            var v: View? = from
            while (v != null && v !== page) {
                if (v.canScrollHorizontally(dir)) return true
                v = v.parent as? View
            }
            return false
        }
    }
}

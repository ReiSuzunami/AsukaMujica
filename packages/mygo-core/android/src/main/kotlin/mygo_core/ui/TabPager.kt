package mygo_core.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import com.google.android.material.navigation.NavigationBarView
import dev.asuka.AsukaTabs
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.roundToLong

/** Whether a drag that began on a tab's root page switches tabs. */
enum class TabSwipeDecision { UNDECIDED, CAPTURE, YIELD }

/**
 * Complementary cones with no dead zone: vertical as soon as |dy| clears the slop outside the ~38.7°
 * horizontal cone (lists and pull-to-refresh keep it); a tab swipe once |dx| clears the slop (+1 px) inside
 * it, unless a horizontal scroller under the finger can still move that way or there is no tab that way.
 */
internal fun decideTabSwipe(dx: Float, dy: Float, touchSlop: Float, canSwitchInDir: Boolean, childCanScrollInDir: Boolean): TabSwipeDecision {
    val slop = maxOf(1f, touchSlop)
    val ax = abs(dx)
    val ay = abs(dy)
    if (ay > slop && ay > ax * 0.8f) return TabSwipeDecision.YIELD
    if (ax > slop + 1f) {
        if (childCanScrollInDir || !canSwitchInDir) return TabSwipeDecision.YIELD
        return if (ax >= ay * 1.25f) TabSwipeDecision.CAPTURE else TabSwipeDecision.YIELD
    }
    return TabSwipeDecision.UNDECIDED
}

/** The logical tab a horizontal drag exposes: a left drag (dx < 0) reveals the next tab, mirrored right to left. */
internal fun logicalTabStep(dx: Float, rtl: Boolean): Int {
    if (dx == 0f) return 0
    val step = if (dx < 0f) 1 else -1
    return if (rtl) -step else step
}

/**
 * Where a released drag of dx (of a width-px page) settles: -1, 0 or +1 tabs. A fast flick against the
 * drag cancels even past the distance threshold; one along it commits from 16dp; a slow release from 28%.
 */
internal fun decideTabSettle(dx: Float, width: Float, vx: Float, density: Float, rtl: Boolean, canPrev: Boolean, canNext: Boolean): Int {
    if (width <= 0f || dx == 0f) return 0
    val step = logicalTabStep(dx, rtl)
    if ((step < 0 && !canPrev) || (step > 0 && !canNext)) return 0
    val d = maxOf(0.5f, density)
    val flingThreshold = 450f * d
    val minFlingDistance = 16f * d
    if (abs(vx) >= flingThreshold) {
        if (vx * dx < 0f) return 0
        if (vx * dx > 0f && abs(dx) >= minFlingDistance) return step
    }
    return if (abs(dx) >= width * 0.28f) step else 0
}

/** The incoming page's start offset: a later tab enters from the end side (the right, left to right). */
internal fun slideIncomingStart(from: Int, to: Int, pageWidth: Float, rtl: Boolean): Float {
    if (from == to || pageWidth <= 0f) return 0f
    val start = if (to > from) pageWidth else -pageWidth
    return if (rtl) -start else start
}

/** Initial drag anchor when capture crosses touchSlop, preserving single-frame excess displacement. */
internal fun initialDragOriginX(downX: Float, moveX: Float, touchSlop: Float): Float {
    val slop = maxOf(1f, touchSlop)
    return if (moveX < downX) downX - slop else downX + slop
}

/** A drag offset kept within one page and never toward a tab that doesn't exist. */
internal fun clampTabDragDx(dx: Float, pageWidth: Float, rtl: Boolean, canPrev: Boolean, canNext: Boolean): Float {
    if (pageWidth <= 0f) return 0f
    val step = logicalTabStep(dx, rtl)
    if ((step < 0 && !canPrev) || (step > 0 && !canNext)) return 0f
    return dx.coerceIn(-pageWidth, pageWidth)
}

/**
 * 150–250 ms: proportional to the distance left (of a page), shortened up to 60% of the part above 150 ms
 * by a release velocity that already heads where the pages go (full effect from 3000 dp/s).
 */
internal fun settleDurationMs(remainingPx: Float, pageWidth: Float, vx: Float, density: Float): Long {
    if (pageWidth <= 0f) return 150L
    val frac = (abs(remainingPx) / pageWidth).coerceIn(0f, 1f)
    val d = maxOf(0.5f, density)
    val speed = if (vx * remainingPx > 0f) (abs(vx) / (3000f * d)).coerceIn(0f, 1f) else 0f
    return (150f + 100f * frac * (1f - 0.6f * speed)).roundToLong().coerceIn(150L, 250L)
}

/**
 * The drag offset of the selected page when a slide between adjacent tabs is caught mid-flight (base at
 * slideDx, neighbor beside it); null when it can't be caught (no neighbor, not adjacent, selected elsewhere).
 */
internal fun caughtDragDx(base: Int, neighbor: Int, selected: Int, slideDx: Float, pageWidth: Float, rtl: Boolean): Float? {
    if (neighbor < 0 || abs(base - neighbor) != 1 || pageWidth <= 0f) return null
    return when (selected) {
        base -> slideDx
        neighbor -> slideDx + slideIncomingStart(base, neighbor, pageWidth, rtl)
        else -> null
    }
}

/** A slide's distance left to its end, or null when within 4dp of it (finished on the DOWN, not caught). */
internal fun catchableRemaining(slideDx: Float, endDx: Float, density: Float): Float? {
    val left = endDx - slideDx
    return if (abs(left) <= 4f * maxOf(0.5f, density)) null else left
}

/**
 * The tab a caught slide's drag goes on from: a swipe's settle already committing to the neighbor commits
 * it first (the bar stays there, a second swipe goes on from it); otherwise the tab selected while it runs.
 */
internal fun caughtDragTab(neighbor: Int, expectedSelected: Int, commitTo: Int): Int =
    if (commitTo >= 0 && commitTo == neighbor) commitTo else expectedSelected

/**
 * Whether a drag of dragDx on a slide caught with page from at caughtDx moves the pages: back toward
 * the caught page's place (even from the last tab), or toward a tab that exists.
 */
internal fun canMoveCaught(caughtDx: Float, dragDx: Float, from: Int, pageCount: Int, rtl: Boolean): Boolean {
    if (dragDx == 0f || pageCount <= 1) return false
    return caughtDx * dragDx < 0f || (from + logicalTabStep(dragDx, rtl)) in 0 until pageCount
}

/** Whether the system runs animators (not "Remove animations" / animator scale 0). */
internal fun animatorsEnabled(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        ValueAnimator.areAnimatorsEnabled()
    } else {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
    }

/**
 * Directional slides between [AsukaTabs] pages: a bar tap slides the pages toward the tapped tab, and a
 * horizontal swipe on a tab's root page drags them ([TabSwipeCallback], wrapped once per activity window
 * around [HorizontalScrollPriority]'s). Main thread only; state lives in weak maps.
 */
object TabPager {
    private const val TAP_MS = 240L
    private val easing by lazy { PathInterpolator(0.2f, 0f, 0f, 1f) }
    private val controllers = WeakHashMap<AsukaTabs, TabsController>()
    private val attachedActivities = WeakHashMap<Activity, Boolean>()
    /** Set while we select programmatically, so the bar's listener lets it through. */
    private var internalBarUpdate = false

    /** Only a weak bar reference: the bar's parent is the tabs, the weak map's key. */
    private class TabsController {
        var barRef: WeakReference<NavigationBarView>? = null
        var anim: Slide? = null
    }

    /**
     * A running slide: page base at dx, page neighbor beside it (-1: none). from/to: the tabs the bar
     * moves between; expectedSelected: tabs.selected while it runs; commitTo: selected at its end (-1: none).
     */
    private class Slide(
        val tabs: AsukaTabs, val base: Int, val neighbor: Int, val pageWidth: Float,
        val from: Int, val to: Int, val expectedSelected: Int, val commitTo: Int,
    ) {
        var animator: ValueAnimator? = null
        var dx = 0f
        var endDx = 0f
        var cancelled = false
    }

    /** Wraps activity's window callback at most once, outside [HorizontalScrollPriority]'s. */
    fun attachToActivity(activity: Activity) {
        if (attachedActivities.containsKey(activity)) return
        HorizontalScrollPriority.attachToActivity(activity)
        val window = activity.window ?: return
        val current = window.callback ?: return
        attachedActivities[activity] = true
        if (current is TabSwipeCallback) return
        window.callback = TabSwipeCallback(activity, current)
    }

    fun detachFromActivity(activity: Activity) { attachedActivities.remove(activity) }

    /** Hooks tabs' current bar (again after restyle() / adapt() made a new one, ending a running slide). */
    fun attachToTabs(tabs: AsukaTabs) {
        val c = controllers.getOrPut(tabs) { TabsController() }
        val bar = tabs.bar
        if (c.barRef?.get() === bar) return
        c.anim?.let { cancelSlide(it); resetPages(tabs) }
        c.barRef = WeakReference(bar)
        bar.setOnItemSelectedListener { item -> onBarItem(tabs, item.itemId) }
        TabWarmUp.schedule(tabs)
    }

    internal fun isSliding(tabs: AsukaTabs): Boolean = controllers[tabs]?.anim != null

    /** The tabs (in the window whose decor is root) with a slide running, if any. */
    internal fun slidingTabs(root: View): AsukaTabs? =
        controllers.entries.firstOrNull { it.value.anim != null && it.key.rootView === root }?.key

    /** Where a caught slide hands over to a drag: page from at dx (of a pageWidth page). */
    internal class Caught(val from: Int, val dx: Float, val pageWidth: Float)

    /**
     * Stops tabs' slide between adjacent tabs where the pages are now (nothing reset) and hands it to a drag
     * of [caughtDragTab] from there; null (the slide untouched, or ended when the core refused the commit)
     * when it isn't such a slide, is within 4dp of its end, or canCatchTarget refuses that tab's page.
     */
    internal fun catchSlide(tabs: AsukaTabs, canCatchTarget: (View) -> Boolean = { true }): Caught? {
        val c = controllers[tabs] ?: return null
        val a = c.anim ?: return null
        if (tabs.selected != a.expectedSelected) return null
        if (catchableRemaining(a.dx, a.endDx, density(tabs)) == null) return null
        val sel = caughtDragTab(a.neighbor, a.expectedSelected, a.commitTo)
        val target = tabs.pages.getOrNull(sel)?.view ?: return null
        if (!canCatchTarget(target)) return null
        val rtl = isRtl(tabs)
        val raw = caughtDragDx(a.base, a.neighbor, sel, a.dx, a.pageWidth, rtl) ?: return null
        cancelSlide(a)
        if (c.anim === a) c.anim = null
        if (tabs.selected != sel) {
            commitUserSelect(tabs, sel)
            if (tabs.selected != sel) {
                withInternalUpdate { tabs.bar.selectedItemId = tabs.selected }
                resetPages(tabs)
                return null
            }
        }
        val dx = clampTabDragDx(raw, a.pageWidth, rtl, sel > 0, sel < tabs.pages.size - 1)
        // A released swipe's settle had moved the bar on already: it follows the drag's release again.
        if (tabs.bar.selectedItemId != sel) withInternalUpdate { tabs.bar.selectedItemId = sel }
        placeDragPages(tabs, sel, dx, a.pageWidth)
        return Caught(sel, dx, a.pageWidth)
    }

    private fun onBarItem(tabs: AsukaTabs, to: Int): Boolean {
        if (internalBarUpdate || to !in tabs.pages.indices) return true
        controllers[tabs]?.anim?.let { a ->
            if (tabs.selected != a.expectedSelected) {
                // The core selected a tab itself (select() runs show() right after this).
                cancelSlide(a)
                resetPages(tabs)
                return true
            }
            if (to != a.to && (to == a.base || to == a.neighbor)) {
                retarget(tabs, a, to)
                return true
            }
            a.animator?.end()
        }
        val from = tabs.selected
        if (to == from) return true
        commitUserSelect(tabs, to)
        if (tabs.selected != to) return true
        ensureLaidOut(tabs, tabs.pages[to].view)
        val w = pageWidthOf(tabs)
        if (!animatorsEnabled(tabs.context) || w <= 0f) {
            resetPages(tabs)
            return true
        }
        val end = -slideIncomingStart(from, to, w, isRtl(tabs))
        runSlide(Slide(tabs, from, to, w, from, to, expectedSelected = to, commitTo = -1), 0f, end, TAP_MS)
        return true
    }

    /** The user tapped the other participant mid-slide: back (or on) from where the pages are now, no jump. */
    private fun retarget(tabs: AsukaTabs, a: Slide, t: Int) {
        val cur = a.dx
        cancelSlide(a)
        if (tabs.selected != t) commitUserSelect(tabs, t)
        if (tabs.selected != t || !animatorsEnabled(tabs.context)) {
            resetPages(tabs)
            return
        }
        val end = if (t == a.base) 0f else -slideIncomingStart(a.base, a.neighbor, a.pageWidth, isRtl(tabs))
        val ms = settleDurationMs(end - cur, a.pageWidth, 0f, density(tabs))
        runSlide(Slide(tabs, a.base, a.neighbor, a.pageWidth, a.to, t, expectedSelected = t, commitTo = -1), cur, end, ms)
    }

    /** Ends tabs' running slide at once, as if it had finished (its selection committed). */
    internal fun finishAnimationNow(tabs: AsukaTabs) {
        controllers[tabs]?.anim?.animator?.end()
    }

    /** Ends every running slide in the window whose decor is root, unless the press lands on that tabs' bar
     *  so a mid-flight tap on the bar can smoothly retarget the in-flight slide instead of jumping. */
    internal fun finishAnimationsOutsideBar(root: View, windowX: Float, windowY: Float) {
        val running = controllers.entries.filter { it.value.anim != null }.map { it.key }
        for (t in running) {
            if (t.rootView !== root) continue
            if (t.bar.visibility == View.VISIBLE && TabSwipeCallback.containsWindowPoint(t.bar, windowX, windowY)) continue
            finishAnimationNow(t)
        }
    }

    /** A released swipe from page from (at currentDx): settles step tabs over, the bar moving along at once. */
    internal fun settleSwipe(tabs: AsukaTabs, from: Int, currentDx: Float, step: Int, vx: Float, pageWidth: Float) {
        val to = (from + step).takeIf { it in tabs.pages.indices } ?: from
        if (!tabs.isAttachedToWindow || !animatorsEnabled(tabs.context) || pageWidth <= 0f || tabs.selected != from) {
            if (to != from && tabs.selected == from) commitUserSelect(tabs, to)
            resetPages(tabs)
            return
        }
        if (to != from) withInternalUpdate { tabs.bar.selectedItemId = to }
        val rtl = isRtl(tabs)
        val neighbor = if (currentDx != 0f) (from + logicalTabStep(currentDx, rtl)).takeIf { it in tabs.pages.indices } ?: -1 else -1
        val end = if (to == from) 0f else -slideIncomingStart(from, to, pageWidth, rtl)
        val ms = settleDurationMs(end - currentDx, pageWidth, vx, density(tabs))
        val commit = if (to != from) to else -1
        runSlide(Slide(tabs, from, neighbor, pageWidth, from, to, expectedSelected = from, commitTo = commit), currentDx, end, ms)
    }

    private fun runSlide(s: Slide, start: Float, end: Float, durationMs: Long) {
        val c = controllers.getOrPut(s.tabs) { TabsController() }
        s.dx = start
        s.endDx = end
        placePages(s.tabs, s.base, s.neighbor, start, s.pageWidth)
        val anim = ValueAnimator.ofFloat(start, end).setDuration(durationMs)
        anim.interpolator = easing
        anim.addUpdateListener {
            s.dx = it.animatedValue as Float
            placePages(s.tabs, s.base, s.neighbor, s.dx, s.pageWidth)
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: Animator) { s.cancelled = true }

            override fun onAnimationEnd(animation: Animator) {
                if (c.anim === s) c.anim = null
                if (s.cancelled) return
                if (s.commitTo >= 0 && s.commitTo != s.tabs.selected) commitUserSelect(s.tabs, s.commitTo)
                resetPages(s.tabs)
            }
        })
        s.animator = anim
        c.anim = s
        anim.start()
    }

    private fun cancelSlide(s: Slide) {
        s.cancelled = true
        s.animator?.cancel()
    }

    /** Page base at dx and page neighbor beside it, both shown; every other page hidden in place. */
    private fun placePages(tabs: AsukaTabs, base: Int, neighbor: Int, dx: Float, pageWidth: Float) {
        val off = if (neighbor >= 0) slideIncomingStart(base, neighbor, pageWidth, isRtl(tabs)) else 0f
        for ((j, p) in tabs.pages.withIndex()) {
            val v = p.view
            when (j) {
                base -> { v.translationX = dx; v.visibility = View.VISIBLE }
                neighbor -> { v.translationX = dx + off; v.visibility = View.VISIBLE }
                else -> { v.translationX = 0f; v.visibility = View.INVISIBLE }
            }
        }
    }

    /** A drag: page from at dx, the page its direction exposes beside it. */
    internal fun placeDragPages(tabs: AsukaTabs, from: Int, dx: Float, pageWidth: Float) {
        val n = if (dx != 0f) from + logicalTabStep(dx, isRtl(tabs)) else -1
        placePages(tabs, from, if (n in tabs.pages.indices) n else -1, dx, pageWidth)
    }

    /** Every page back in place, only the selected one shown; the settled tabs' neighbors warm up when idle. */
    internal fun resetPages(tabs: AsukaTabs) {
        for ((j, p) in tabs.pages.withIndex()) {
            p.view.translationX = 0f
            p.view.visibility = if (j == tabs.selected) View.VISIBLE else View.INVISIBLE
        }
        TabWarmUp.schedule(tabs)
    }

    /** Selects tab i as the user would (the core told, back handling updated) without re-entering our listener. */
    internal fun commitUserSelect(tabs: AsukaTabs, i: Int) = withInternalUpdate { tabs.userSelect(i) }

    /**
     * A never-shown tab (empty page) is mounted by the core now, the selection going straight back to from,
     * and laid out, so it slides in drawn on the first frame.
     */
    internal fun warmUpIfEmpty(tabs: AsukaTabs, from: Int, target: Int) {
        if (target !in tabs.pages.indices || target == from) return
        val page = tabs.pages[target].view
        if ((page as? ViewGroup)?.childCount != 0) return
        withInternalUpdate {
            tabs.userSelect(target)
            tabs.userSelect(from)
        }
        ensureLaidOut(tabs, page)
    }

    /** Measures and lays page out now (at its own size, else the current page's) if it awaits a layout. */
    private fun ensureLaidOut(tabs: AsukaTabs, page: View) {
        val ref = if (page.width > 0 && page.height > 0) page else tabs.current?.view?.takeIf { it.width > 0 && it.height > 0 } ?: return
        if (!page.isLayoutRequested && page.width == ref.width && page.height == ref.height) return
        val w = ref.width
        val h = ref.height
        page.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        page.layout(ref.left, ref.top, ref.left + w, ref.top + h)
    }

    internal fun pageWidthOf(tabs: AsukaTabs): Float =
        tabs.current?.view?.width?.takeIf { it > 0 }?.toFloat() ?: tabs.width.toFloat()

    internal fun isRtl(v: View): Boolean = v.layoutDirection == View.LAYOUT_DIRECTION_RTL

    private fun density(v: View): Float = v.resources.displayMetrics.density

    private inline fun withInternalUpdate(block: () -> Unit) {
        val prev = internalBarUpdate
        internalBarUpdate = true
        try {
            block()
        } finally {
            internalBarUpdate = prev
        }
    }
}

package mygo_core.ui

import android.app.Activity
import android.graphics.Matrix
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.widget.HorizontalScrollView
import androidx.core.view.NestedScrollingParent
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.RecyclerView
import dev.asuka.AsukaContainer
import dev.asuka.AsukaPanAxis
import java.util.WeakHashMap
import kotlin.math.abs

/** Which axis a drag starting on a horizontal carousel belongs to. */
enum class AxisDecision { UNDECIDED, HORIZONTAL, VERTICAL }

/**
 * Horizontal only once |dx| clears [touchSlop] (+1 px: HorizontalScrollView truncates to int), so the
 * carousel drags on that same MOVE, inside a ~52° cone while it can move that way; vertical as soon as
 * |dy| clears the slop outside the cone. No gesture is left owned by neither scroller.
 */
internal fun decideAxis(dx: Float, dy: Float, touchSlop: Float, canScrollInDragDir: Boolean): AxisDecision {
    val slop = maxOf(1f, touchSlop)
    val ax = abs(dx)
    val ay = abs(dy)
    val inCone = canScrollInDragDir && ax >= ay * 0.78f
    if (ax > slop + 1f) return if (inCone) AxisDecision.HORIZONTAL else AxisDecision.VERTICAL
    if (ay > slop && !inCone) return AxisDecision.VERTICAL
    return AxisDecision.UNDECIDED
}

/** canScrollHorizontally direction for a finger drag: left (dx < 0) reveals content to the right (+1). */
internal fun dragScrollDirection(dx: Float): Int = if (dx < 0f) 1 else -1

/**
 * Whether a container passes touches through (so empty containers and decorative `a11yHidden` fade
 * veils drawn above tabs do not shadow the scrollable page or carousels underneath).
 */
internal fun isPassThroughContainer(
    hasBackground: Boolean,
    isClickable: Boolean,
    isFocusable: Boolean,
    isHorizontalScroller: Boolean,
    childCount: Int,
    a11yHidden: Boolean,
): Boolean {
    if (isClickable || isFocusable || isHorizontalScroller) return false
    if (!hasBackground) return true
    return childCount == 0 && a11yHidden
}

/**
 * Diagonal swipes on [HorizontalScrollView] strips inside vertical [RecyclerView] lists (and a
 * SwipeRefreshLayout) stay horizontal. A [Window.Callback] wrapper blocks the list's interception right
 * after a DOWN on a carousel and decides the axis before each MOVE is dispatched. Main thread only.
 */
object HorizontalScrollPriority {
    private val attached = WeakHashMap<Activity, Boolean>()

    /** Wraps activity's window callback at most once. */
    fun attachToActivity(activity: Activity) {
        if (attached.containsKey(activity)) return
        val window = activity.window ?: return
        val current = window.callback ?: return
        attached[activity] = true
        if (current is TouchCallback) return
        window.callback = TouchCallback(activity, current)
    }

    fun detachFromActivity(activity: Activity) { attached.remove(activity) }

    private class TouchCallback(private val activity: Activity, private val delegate: Window.Callback) :
        Window.Callback by delegate {
        private val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
        private var activeRv: RecyclerView? = null
        private var activeTarget: View? = null
        private var activePointerId = MotionEvent.INVALID_POINTER_ID
        private var downX = 0f
        private var downY = 0f
        private var axis = AxisDecision.UNDECIDED

        override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
            val ev = event ?: return delegate.dispatchTouchEvent(null)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    reset()
                    val handled = delegate.dispatchTouchEvent(ev)
                    if (handled) arm(ev)
                    return handled
                }
                MotionEvent.ACTION_POINTER_UP -> onPointerUp(ev)
                MotionEvent.ACTION_MOVE -> onMove(ev)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    try {
                        return delegate.dispatchTouchEvent(ev)
                    } finally {
                        reset()
                    }
                }
            }
            return delegate.dispatchTouchEvent(ev)
        }

        /** After DOWN reached the tree (list and refresh layout recorded it): block their interception. */
        private fun arm(ev: MotionEvent) {
            val decor = activity.window?.peekDecorView() as? ViewGroup ?: return
            var v: View? = topmostHit(decor, ev.x, ev.y)
            var target: View? = null
            while (v != null) {
                if (target == null && isHorizontalTarget(v)) {
                    target = v
                } else if (target != null && v is RecyclerView) {
                    if (v.scrollState == RecyclerView.SCROLL_STATE_DRAGGING) return
                    activeRv = v
                    activeTarget = target
                    activePointerId = ev.getPointerId(0)
                    downX = ev.x
                    downY = ev.y
                    enableNestedParentDisallow(v)
                    v.requestDisallowInterceptTouchEvent(true)
                    return
                }
                v = v.parent as? View
            }
        }

        private fun onPointerUp(ev: MotionEvent) {
            val rv = activeRv ?: return
            if (ev.getPointerId(ev.actionIndex) != activePointerId) return
            val next = (0 until ev.pointerCount).firstOrNull { it != ev.actionIndex }
            if (next == null) {
                release(rv)
                return
            }
            activePointerId = ev.getPointerId(next)
            downX = ev.getX(next)
            downY = ev.getY(next)
        }

        private fun onMove(ev: MotionEvent) {
            val rv = activeRv ?: return
            val target = activeTarget ?: return
            if (axis != AxisDecision.UNDECIDED) return
            val idx = ev.findPointerIndex(activePointerId)
            if (!rv.isAttachedToWindow || !target.isAttachedToWindow || idx < 0) {
                release(rv)
                return
            }
            val dx = ev.getX(idx) - downX
            val dy = ev.getY(idx) - downY
            val canScroll = (target as? HorizontalScrollView)?.canScrollHorizontally(dragScrollDirection(dx)) ?: true
            when (decideAxis(dx, dy, touchSlop, canScroll)) {
                AxisDecision.HORIZONTAL -> axis = AxisDecision.HORIZONTAL
                AxisDecision.VERTICAL -> {
                    axis = AxisDecision.VERTICAL
                    rv.requestDisallowInterceptTouchEvent(false)
                }
                AxisDecision.UNDECIDED -> Unit
            }
        }

        /** Gives interception back if still blocked on an undecided axis, then forgets the gesture. */
        private fun release(rv: RecyclerView) {
            if (axis == AxisDecision.UNDECIDED && rv.isAttachedToWindow) rv.requestDisallowInterceptTouchEvent(false)
            reset()
        }

        private fun reset() {
            activeRv = null
            activeTarget = null
            activePointerId = MotionEvent.INVALID_POINTER_ID
            axis = AxisDecision.UNDECIDED
        }
    }

    private fun isHorizontalTarget(v: View): Boolean = when (v) {
        is HorizontalScrollView -> v.canScrollHorizontally(-1) || v.canScrollHorizontally(1)
        is AsukaContainer -> v.gestures?.let { it.pan && it.axis == AsukaPanAxis.HORIZONTAL } == true
        else -> false
    }

    /** SwipeRefreshLayout 1.1.0 ignores requestDisallowInterceptTouchEvent unless its target (Asuka's
     *  FrameLayout around the list) has nested scrolling enabled: enable it once. */
    private fun enableNestedParentDisallow(rv: RecyclerView) {
        val target = rv.parent as? View ?: return
        if (target.parent is NestedScrollingParent && !ViewCompat.isNestedScrollingEnabled(target)) {
            ViewCompat.setNestedScrollingEnabled(target, true)
        }
    }
    private val inverse = Matrix()

    /** Topmost visible view under (x, y) in parent's coordinates, in touch order (Z, then index), past
     *  empty pass-through containers: an overlay or mini player above a carousel wins. */
    internal fun topmostHit(parent: ViewGroup, x: Float, y: Float): View? {
        val order = (0 until parent.childCount).sortedWith(
            compareByDescending<Int> { parent.getChildAt(it).z }.thenByDescending { it },
        )
        val point = FloatArray(2)
        for (i in order) {
            val child = parent.getChildAt(i)
            if (child.visibility != View.VISIBLE) continue
            point[0] = x + parent.scrollX - child.left
            point[1] = y + parent.scrollY - child.top
            val matrix = child.matrix
            if (!matrix.isIdentity) {
                if (!matrix.invert(inverse)) continue
                inverse.mapPoints(point)
            }
            val lx = point[0]
            val ly = point[1]
            if (lx < 0f || ly < 0f || lx >= child.width || ly >= child.height) continue
            if (child is ViewGroup) {
                topmostHit(child, lx, ly)?.let { return it }
                if (isPassThroughContainer(
                        hasBackground = child.background != null,
                        isClickable = child.isClickable,
                        isFocusable = child.isFocusable,
                        isHorizontalScroller = isHorizontalTarget(child),
                        childCount = child.childCount,
                        a11yHidden = child.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                    )
                ) continue
            }
            return child
        }
        return null
    }
}

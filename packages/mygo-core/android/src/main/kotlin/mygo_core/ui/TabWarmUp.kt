package mygo_core.ui

import android.os.Looper
import android.os.MessageQueue
import android.view.View
import android.view.ViewGroup
import dev.asuka.AsukaTabs
import java.util.WeakHashMap

/**
 * The tab a warm-up pass mounts: the next tab, else the previous one, when
 * still warmable (an empty, never-shown page not tried before); -1 for none.
 * Never a tab further away.
 */
internal fun nextWarmUpTarget(selected: Int, count: Int, warmable: (Int) -> Boolean): Int {
    for (t in intArrayOf(selected + 1, selected - 1)) if (t in 0 until count && warmable(t)) return t
    return -1
}

/**
 * Whether an idle warm-up may run now: the tabs on screen and laid out,
 * settled (no slide, no drag), no modal overlay, the current tab at its root.
 */
internal fun warmUpAllowed(
    attachedShownLaidOut: Boolean, sliding: Boolean, dragging: Boolean, modalOverlay: Boolean, stackAtRoot: Boolean,
): Boolean = attachedShownLaidOut && !sliding && !dragging && !modalOverlay && stackAtRoot

/**
 * Mounts the tabs adjacent to the current one while the main thread is idle
 * after a frame, one per idle pass (the next tab first, then the previous),
 * so a first swipe or tap to them slides in a drawn page. Each tab is tried
 * once; pending passes go with the tabs' window. Main thread only.
 */
internal object TabWarmUp {
    private val pending = WeakHashMap<AsukaTabs, MessageQueue.IdleHandler>()
    private val tried = WeakHashMap<AsukaTabs, MutableSet<Int>>()
    private val hooked = WeakHashMap<AsukaTabs, Boolean>()

    private val lifecycle = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            (v as? AsukaTabs)?.let { schedule(it) }
        }

        override fun onViewDetachedFromWindow(v: View) {
            (v as? AsukaTabs)?.let { cancel(it) }
        }
    }

    /** Asks for one idle pass after the next frame (a no-op when one is pending or nothing is left to warm). */
    fun schedule(tabs: AsukaTabs) {
        if (hooked.put(tabs, true) == null) tabs.addOnAttachStateChangeListener(lifecycle)
        if (pending.containsKey(tabs) || !tabs.isAttachedToWindow) return
        if (nextWarmUpTarget(tabs.selected, tabs.pages.size) { warmable(tabs, it) } < 0) return
        val handler = MessageQueue.IdleHandler {
            if (pending[tabs] != null) {
                pending.remove(tabs)
                runPass(tabs)
            }
            false
        }
        pending[tabs] = handler
        // Idle after the coming frame is drawn, never ahead of it.
        tabs.postOnAnimation {
            if (pending[tabs] === handler && tabs.isAttachedToWindow) Looper.myQueue().addIdleHandler(handler)
        }
    }

    fun cancel(tabs: AsukaTabs) {
        pending.remove(tabs)?.let { Looper.myQueue().removeIdleHandler(it) }
    }

    private fun warmable(tabs: AsukaTabs, i: Int): Boolean {
        if (tried[tabs]?.contains(i) == true) return false
        val page = tabs.pages.getOrNull(i)?.view as? ViewGroup ?: return false
        return page.childCount == 0
    }

    private fun runPass(tabs: AsukaTabs) {
        val current = tabs.current?.view ?: return
        val allowed = warmUpAllowed(
            attachedShownLaidOut = tabs.isAttachedToWindow && tabs.isShown && tabs.width > 0 && tabs.height > 0,
            sliding = TabPager.isSliding(tabs),
            dragging = TabSwipeCallback.anyDragging(),
            modalOverlay = TabSwipeCallback.hasVisibleModalOverlay(tabs.rootView),
            stackAtRoot = TabSwipeCallback.stackAtRoot(current),
        )
        // Not now: the next settle (a slide's end, a drag's release) asks again.
        if (!allowed) return
        val from = tabs.selected
        val target = nextWarmUpTarget(from, tabs.pages.size) { warmable(tabs, it) }
        if (target < 0) return
        tried.getOrPut(tabs) { mutableSetOf() }.add(target)
        TabPager.warmUpIfEmpty(tabs, from, target)
        TabPager.resetPages(tabs)
        // The other side, on a later idle pass.
        schedule(tabs)
    }
}

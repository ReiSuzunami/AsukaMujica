package mygo_core.ui

import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Whether any of the app's activities is started (on screen), as tracked by
 * [WindowPolish]'s lifecycle callbacks. Foreground until those are installed
 * (nothing is gated before anyone can tell). Updates and listeners run on
 * the main thread; [isForeground] may be read anywhere.
 */
object AppVisibility {
    /** The started activities (weak keys: a destroyed one never pins it). */
    private val started = WeakHashMap<Any, Boolean>()
    private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private var tracking = false

    @Volatile var isForeground: Boolean = true
        private set

    /** Called with the new value whenever [isForeground] changes. */
    fun addListener(listener: (Boolean) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (Boolean) -> Unit) {
        listeners.remove(listener)
    }

    /** Tracking starts (callbacks installed): foreground now iff current, the activity already running, is there. */
    internal fun startTracking(current: Any?) {
        tracking = true
        if (current != null) started[current] = true
        publish()
    }

    internal fun onStarted(activity: Any) {
        started[activity] = true
        publish()
    }

    internal fun onStopped(activity: Any) {
        started.remove(activity)
        publish()
    }

    /** An activity destroyed without a stop (it can happen on a crash path) no longer counts. */
    internal fun onDestroyed(activity: Any) = onStopped(activity)

    private fun publish() {
        if (!tracking) return
        val now = started.isNotEmpty()
        if (now == isForeground) return
        isForeground = now
        for (l in listeners) l(now)
    }

    /** Tests: back to the untracked default (foreground, nobody started, no listeners). */
    internal fun resetForTest() {
        tracking = false
        started.clear()
        listeners.clear()
        isForeground = true
    }
}

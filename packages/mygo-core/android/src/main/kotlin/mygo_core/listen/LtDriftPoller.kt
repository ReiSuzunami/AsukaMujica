package mygo_core.listen

import android.os.Handler

/**
 * The room's periodic drift check: one pending [tick] every [intervalMs] while [shouldRun] holds
 * (connected and actually playing), none otherwise. Main thread only.
 */
internal class LtDriftPoller(
    private val handler: Handler,
    private val intervalMs: Long,
    private val shouldRun: () -> Boolean,
    private val tick: () -> Unit,
) {
    private var scheduled = false
    private val runnable = Runnable { scheduled = false; tick(); schedule() }

    /** Starts the poll if it should run, or stops it if it no longer should. */
    fun schedule() {
        if (!shouldRun()) { cancel(); return }
        if (!scheduled) { scheduled = true; handler.postDelayed(runnable, intervalMs) }
    }

    fun cancel() { handler.removeCallbacks(runnable); scheduled = false }
}

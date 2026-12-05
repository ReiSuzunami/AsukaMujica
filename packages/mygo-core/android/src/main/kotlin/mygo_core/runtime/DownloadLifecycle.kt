package mygo_core.runtime

import kotlinx.coroutines.CancellationException

/**
 * A download's lifecycle, QUEUED -> RUNNING -> (CANCELLING | PUBLISHING)
 * -> TERMINAL, every transition under this object's lock (its stateLock):
 * a cancel never races the commit of a finished file, and a running
 * download reports cancelled only once its partial file is gone.
 */
internal class DownloadLifecycle {
    enum class Phase { QUEUED, RUNNING, CANCELLING, PUBLISHING, TERMINAL }

    enum class CancelAction {
        /** Already publishing, cancelling or ended: nothing to do. */
        NONE,

        /** Never started: now terminal (the caller reports it cancelled). */
        DROPPED,

        /** Running: the caller interrupts it; the worker reports cancelled after its cleanup. */
        INTERRUPT,
    }

    private val stateLock = Any()
    private var phase = Phase.QUEUED

    val current: Phase get() = synchronized(stateLock) { phase }

    /** QUEUED -> RUNNING; false when it was cancelled first. */
    fun start(): Boolean = synchronized(stateLock) {
        if (phase != Phase.QUEUED) return false
        phase = Phase.RUNNING
        true
    }

    fun requestCancel(): CancelAction = synchronized(stateLock) {
        when (phase) {
            Phase.QUEUED -> {
                phase = Phase.TERMINAL
                CancelAction.DROPPED
            }
            Phase.RUNNING -> {
                phase = Phase.CANCELLING
                CancelAction.INTERRUPT
            }
            else -> CancelAction.NONE
        }
    }

    /** RUNNING -> PUBLISHING; a cancel that came first throws (the caller's cleanup deletes the partial file). */
    fun beginPublish() = synchronized(stateLock) {
        if (phase != Phase.RUNNING) throw CancellationException("the download was cancelled")
        phase = Phase.PUBLISHING
    }

    /** -> TERMINAL: the phase it ended from, or null when it already was terminal (a dropped queued one). */
    fun finish(): Phase? = synchronized(stateLock) {
        val from = phase
        if (from == Phase.TERMINAL) return null
        phase = Phase.TERMINAL
        from
    }
}

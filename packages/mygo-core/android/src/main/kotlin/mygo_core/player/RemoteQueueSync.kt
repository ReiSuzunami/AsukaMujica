package mygo_core.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Keeps a remote device's queue converging on the app's: at most one sync
 * (remotePlay of a slice) is in flight, and whenever one ends, acknowledged
 * or failed, the latest desired slice is compared again with what the device
 * acknowledged and another goes out when they differ. So a change made while
 * a sync is in flight (a removal's undo restoring the very slice the device
 * acknowledged before) is never lost to the older, still-landing sync.
 *
 * Main-thread only (scope's dispatcher must be the main thread's): every
 * callback runs there. T identifies the device (and whatever the sync was
 * bound to); a sync whose target is no longer current is left for [send]'s
 * commit to ignore.
 */
internal class RemoteQueueSync<T : Any>(
    private val scope: CoroutineScope,
    /** The device and the slice it should have from its current entry; null: nothing to sync. */
    private val desired: () -> Want<T>?,
    /** The slice target acknowledged having, from its current entry. */
    private val acknowledged: (T) -> List<String>,
    /**
     * Sends slice to target (throws on failure) and returns the commit that
     * records the acknowledgement (run on the main thread, unless cancelled).
     */
    private val send: suspend (T, List<String>) -> (() -> Unit),
    /** A sync that failed (not cancelled). */
    private val onFailed: (T, Throwable) -> Unit,
) {
    data class Want<T : Any>(val target: T, val slice: List<String>)

    private var job: Job? = null
    /** The sync under way (null: none). */
    var inFlight: Want<T>? = null
        private set
    /** The last sync that failed: not retried by itself, only on a new [request]. */
    private var lastFailed: Want<T>? = null

    val busy: Boolean get() = inFlight != null

    /** After a queue change: syncs now, or once the sync in flight ends. */
    fun request() {
        lastFailed = null
        pump()
    }

    /** Forgets everything (the device was left or dropped); a sync in flight is cancelled. */
    fun cancel() {
        job?.cancel()
        job = null
        inFlight = null
        lastFailed = null
    }

    private fun pump() {
        if (inFlight != null) return // re-checked when it ends
        val want = desired() ?: return
        if (want.slice.isEmpty() || want.slice == acknowledged(want.target)) {
            lastFailed = null
            return
        }
        if (want == lastFailed) return
        inFlight = want
        // Lazy, so job is set before any of the body can run (even on an immediate dispatcher).
        val j = scope.launch(start = CoroutineStart.LAZY) {
            val outcome: Result<() -> Unit> = try {
                Result.success(send(want.target, want.slice))
            } catch (e: CancellationException) {
                // Not cancel()'s doing (a timeout inside send): don't stay "in flight" forever.
                if (job === coroutineContext[Job]) {
                    job = null
                    inFlight = null
                }
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
            job = null
            inFlight = null
            outcome.fold(
                onSuccess = { commit ->
                    lastFailed = null
                    commit()
                },
                onFailure = { t ->
                    lastFailed = want
                    onFailed(want.target, t)
                },
            )
            pump()
        }
        job = j
        j.start()
    }
}

/**
 * A queue sync's remote calls: remotePlay of the slice, then (the listener
 * paused) remotePause. Once play succeeded the device has the slice, so only
 * play's failure fails the sync (throws); pause's is returned for the caller
 * to report alongside the acknowledgement (null: paused, or no pause asked).
 * Were a failed pause to fail the sync, the slice would stay unacknowledged
 * and a later change back to the old acknowledged one (an undo) would send
 * nothing, leaving the device on the slice play put there.
 */
internal suspend fun playSliceThenPause(play: suspend () -> Unit, pause: (suspend () -> Unit)?): Throwable? {
    play()
    if (pause == null) return null
    return try {
        pause()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        t
    }
}

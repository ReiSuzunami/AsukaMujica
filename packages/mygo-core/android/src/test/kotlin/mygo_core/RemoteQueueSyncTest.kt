package mygo_core

import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import mygo_core.player.PlayQueue
import mygo_core.player.RemoteQueueSync
import mygo_core.player.playSliceThenPause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RemoteQueueSync] wired like MyGoMediaSessionService wires it: the desired
 * slice is the queue's [PlayQueue.remoteSlice] of the current entry, the
 * acknowledged one what the device last confirmed (committed only after its
 * remotePlay succeeded), all on one thread (runBlocking's, as the service's main).
 */
class RemoteQueueSyncTest {
    private var ids = 0
    private fun remoteTrack(trackId: String) =
        QueueTrack(pluginId = "p", trackId = trackId, title = trackId, remoteMode = true)

    /** The remote device: the slices it was sent, and the one it now plays. */
    private class Device {
        val sent = ArrayList<List<String>>()
        var queue: List<String> = emptyList()
        /** Holds the answer to the n-th remotePlay (0-based) until completed. */
        val holds = HashMap<Int, CompletableDeferred<Unit>>()
        var failNext: Throwable? = null
        var paused = false
        val pauses = ArrayList<List<String>>()
        var failNextPause: Throwable? = null

        suspend fun remotePlay(slice: List<String>) {
            val n = sent.size
            sent += slice
            // The device applies it at once; the answer may come late.
            failNext?.let {
                failNext = null
                throw it
            }
            queue = slice
            paused = false
            holds[n]?.await()
        }

        fun remotePause() {
            pauses += queue
            failNextPause?.let {
                failNextPause = null
                throw it
            }
            paused = true
        }
    }

    private class Harness(scope: CoroutineScope, val q: PlayQueue, val device: Device) {
        /** What the app believes the device has (r.itemIds from r.index). */
        var acked: List<String> = q.remoteSlice(q.currentItemId)
        val failures = ArrayList<Throwable>()
        /** The listener paused: each sync pauses the device again after its remotePlay (as the service does). */
        var listenerPaused = false
        /** Follow-up remotePause failures, reported with (not instead of) the acknowledgement. */
        val pauseFailures = ArrayList<Throwable>()

        val sync = RemoteQueueSync<String>(
            scope = scope,
            desired = {
                val slice = q.remoteSlice(q.currentItemId)
                if (slice.isEmpty()) null else RemoteQueueSync.Want("device", slice)
            },
            acknowledged = { acked },
            send = { _, slice ->
                val pauseError = playSliceThenPause(
                    play = { device.remotePlay(slice) },
                    pause = if (listenerPaused) ({ device.remotePause() }) else null,
                )
                ({
                    acked = slice
                    pauseError?.let { pauseFailures += it }
                })
            },
            onFailed = { _, t -> failures += t },
        )

        suspend fun settle() {
            repeat(1000) {
                if (!sync.busy) return
                yield()
            }
            error("sync never settled")
        }
    }

    private fun startedQueue(): PlayQueue {
        val q = PlayQueue(Random(7)) { "id${ids++}" }
        q.set(listOf(remoteTrack("A"), remoteTrack("B"), remoteTrack("C")), 0)
        return q
    }

    @Test
    fun undoWhileTheRemovalsSyncIsInFlightStillReachesTheDevice() = runBlocking {
        val q = startedQueue()
        val (a, b, c) = q.tracks.map { it.itemId }
        val removed = q.item(b)!!
        val device = Device().apply { queue = listOf(a, b, c) }
        val h = Harness(this, q, device)
        assertEquals(listOf(a, b, c), h.acked)

        // Remove B: remotePlay([A, C]) goes out and its answer is held.
        device.holds[0] = CompletableDeferred()
        q.remove(b)
        h.sync.request()
        yield()
        assertEquals(listOf(listOf(a, c)), device.sent)
        assertTrue(h.sync.busy)

        // Undo before that answer: the queue is [A, B, C] again, the very slice
        // last acknowledged; nothing new may go out while one is in flight...
        q.insertAt(removed, 1)
        assertEquals(listOf(a, b, c), q.remoteSlice(q.currentItemId))
        h.sync.request()
        yield()
        assertEquals(1, device.sent.size)

        // ...but once [A, C] is acknowledged, the follow-up restores [A, B, C].
        device.holds.getValue(0).complete(Unit)
        h.settle()
        assertEquals(listOf(listOf(a, c), listOf(a, b, c)), device.sent)
        assertEquals(listOf(a, b, c), device.queue)
        assertEquals(listOf(a, b, c), h.acked)
        assertFalse(h.sync.busy)
        assertTrue(h.failures.isEmpty())
    }

    @Test
    fun changesWhileInFlightCoalesceIntoTheLatestSlice() = runBlocking {
        val q = startedQueue()
        val (a, b, c) = q.tracks.map { it.itemId }
        val device = Device().apply { queue = listOf(a, b, c) }
        val h = Harness(this, q, device)

        device.holds[0] = CompletableDeferred()
        val removedC = q.item(c)!!
        q.remove(c)
        h.sync.request()
        yield()
        // Several changes meanwhile: only where they end up is sent next.
        val d = q.append(listOf(remoteTrack("D"))).single().itemId
        h.sync.request()
        q.remove(b)
        h.sync.request()
        q.insertAt(removedC, 1)
        h.sync.request()
        device.holds.getValue(0).complete(Unit)
        h.settle()
        assertEquals(listOf(listOf(a, b), listOf(a, c, d)), device.sent)
        assertEquals(listOf(a, c, d), device.queue)
        assertEquals(listOf(a, c, d), h.acked)
    }

    @Test
    fun aFailedSyncIsNotRetriedByItselfButANewChangeIs() = runBlocking {
        val q = startedQueue()
        val (a, b, c) = q.tracks.map { it.itemId }
        val device = Device().apply { queue = listOf(a, b, c) }
        val h = Harness(this, q, device)

        device.failNext = IllegalStateException("offline")
        val removedB = q.item(b)!!
        q.remove(b)
        h.sync.request()
        h.settle()
        assertEquals(1, h.failures.size)
        assertEquals(listOf(a, b, c), h.acked) // nothing acknowledged
        assertEquals(1, device.sent.size) // no retry loop

        // An undo now matches what the device acknowledged: nothing to send.
        q.insertAt(removedB, 1)
        h.sync.request()
        h.settle()
        assertEquals(1, device.sent.size)

        // A new change syncs again.
        q.remove(c)
        h.sync.request()
        h.settle()
        assertEquals(listOf(a, b), device.queue)
        assertEquals(listOf(a, b), h.acked)
    }

    @Test
    fun cancelDropsTheSyncInFlightAndItsCommit() = runBlocking {
        val q = startedQueue()
        val (a, b, c) = q.tracks.map { it.itemId }
        val device = Device().apply { queue = listOf(a, b, c) }
        val h = Harness(this, q, device)

        device.holds[0] = CompletableDeferred()
        q.remove(b)
        h.sync.request()
        yield()
        h.sync.cancel() // the device was left (stopAll / an expired session)
        assertFalse(h.sync.busy)
        device.holds.getValue(0).complete(Unit)
        yield()
        yield()
        assertEquals(listOf(a, b, c), h.acked) // the cancelled sync commits nothing
        assertEquals(1, device.sent.size)
    }

    @Test
    fun aFailedFollowUpPauseStillAcknowledgesTheSliceSoAnUndoIsSynced() = runBlocking {
        val q = startedQueue()
        val (a, b, c) = q.tracks.map { it.itemId }
        val removed = q.item(b)!!
        val device = Device().apply {
            queue = listOf(a, b, c)
            paused = true
        }
        val h = Harness(this, q, device).apply { listenerPaused = true }

        // Remove B while paused: remotePlay([A, C]) lands, the follow-up remotePause fails.
        device.failNextPause = IllegalStateException("pause timed out")
        q.remove(b)
        h.sync.request()
        h.settle()
        assertEquals(listOf(listOf(a, c)), device.sent)
        assertEquals(listOf(listOf(a, c)), device.pauses)
        assertEquals(listOf(a, c), device.queue)
        assertFalse(device.paused)
        // The device has [A, C]: acknowledged, the sync did not fail; the pause is reported apart.
        assertEquals(listOf(a, c), h.acked)
        assertTrue(h.failures.isEmpty())
        assertEquals(1, h.pauseFailures.size)

        // Undo: [A, B, C] differs from the acknowledged [A, C], so it is sent (and paused again).
        q.insertAt(removed, 1)
        h.sync.request()
        h.settle()
        assertEquals(listOf(listOf(a, c), listOf(a, b, c)), device.sent)
        assertEquals(listOf(a, b, c), device.queue)
        assertEquals(listOf(a, b, c), h.acked)
        assertTrue(device.paused)
        assertEquals(1, h.pauseFailures.size)
        assertTrue(h.failures.isEmpty())
    }

    @Test
    fun aFailedPlayStillFailsTheSyncWithoutPausing() = runBlocking {
        val q = startedQueue()
        val (a, b, c) = q.tracks.map { it.itemId }
        val device = Device().apply { queue = listOf(a, b, c) }
        val h = Harness(this, q, device).apply { listenerPaused = true }

        device.failNext = IllegalStateException("offline")
        q.remove(b)
        h.sync.request()
        h.settle()
        assertEquals(1, h.failures.size)
        assertTrue(device.pauses.isEmpty())
        assertEquals(listOf(a, b, c), h.acked)
    }
}

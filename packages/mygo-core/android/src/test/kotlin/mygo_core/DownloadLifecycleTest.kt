package mygo_core

import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import mygo_core.runtime.DownloadLifecycle
import mygo_core.runtime.TrackDownloader
import mygo_core.runtime.TreeGrantLedger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** TrackDownloader: the SAF grant ledger, cancel vs publish, and draining a plugin's downloads. */
class DownloadLifecycleTest : DownloadTestSupport() {
    @After
    fun tearDown() = tearDownDownloads()

    // ---- the SAF grant ledger ----

    @Test
    fun replacedTreeGrantIsKeptWhileDownloadsUseItAndReleasedWithTheLast() {
        val l = TreeGrantLedger()
        l.acquire("A")
        l.acquire("A")
        assertFalse(l.retire("A")) // two downloads still write there: deferred
        assertTrue(l.isPending("A"))
        assertFalse(l.release("A", "B"))
        assertEquals(1, l.refs("A"))
        assertTrue(l.release("A", "B")) // the last one: released now
        assertFalse(l.isPending("A"))
        assertEquals(0, l.refs("A"))
        // Nothing active: released at once.
        assertTrue(l.retire("C"))
        assertFalse(l.isPending("C"))
        // Picked again while deferred: kept.
        l.acquire("D")
        assertFalse(l.retire("D"))
        l.reclaim("D")
        assertFalse(l.isPending("D"))
        assertFalse(l.release("D", "D"))
        // Still the configured folder when its last download ends: kept.
        l.acquire("E")
        assertFalse(l.retire("E"))
        assertFalse(l.release("E", "E"))
        assertFalse(l.isPending("E"))
        // The current folder's own downloads never release it.
        l.acquire("F")
        assertFalse(l.release("F", "F"))
    }

    // ---- lifecycle: cancel vs publish ----

    @Test
    fun cancelAndPublishAreMutuallyExclusive() {
        val running = DownloadLifecycle()
        assertTrue(running.start())
        assertEquals(DownloadLifecycle.CancelAction.INTERRUPT, running.requestCancel())
        try {
            running.beginPublish()
            fail("a cancelled download must not publish")
        } catch (e: CancellationException) {
            // expected: the caller's cleanup deletes the partial file
        }
        assertEquals(DownloadLifecycle.Phase.CANCELLING, running.finish())
        assertNull(running.finish())

        val publishing = DownloadLifecycle()
        assertTrue(publishing.start())
        publishing.beginPublish()
        assertEquals(DownloadLifecycle.CancelAction.NONE, publishing.requestCancel())
        assertEquals(DownloadLifecycle.Phase.PUBLISHING, publishing.finish())

        val queued = DownloadLifecycle()
        assertEquals(DownloadLifecycle.CancelAction.DROPPED, queued.requestCancel())
        assertFalse(queued.start())
        assertNull(queued.finish())

        // Raced from two threads: exactly one of cancel and publish wins, every time.
        repeat(300) {
            val life = DownloadLifecycle()
            assertTrue(life.start())
            val barrier = java.util.concurrent.CyclicBarrier(2)
            var published = false
            var action = DownloadLifecycle.CancelAction.NONE
            val publisher = Thread {
                barrier.await()
                published = try {
                    life.beginPublish()
                    true
                } catch (e: CancellationException) {
                    false
                }
            }
            val canceller = Thread {
                barrier.await()
                action = life.requestCancel()
            }
            publisher.start()
            canceller.start()
            publisher.join()
            canceller.join()
            assertTrue(published != (action == DownloadLifecycle.CancelAction.INTERRUPT))
        }
    }

    @Test
    fun aRunningDownloadReportsCancelledOnlyAfterItsCleanup() = runBlocking {
        val running = CompletableDeferred<Unit>()
        val cleaning = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        TrackDownloader.downloadImpl = { _, _, _, _ ->
            running.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    cleaning.complete(Unit)
                    finishCleanup.await() // the partial file being deleted
                }
            }
        }
        val id = TrackDownloader.enqueue(QueueTrack(pluginId = "dl-a", trackId = "t1"), "hq").data
        running.await()
        TrackDownloader.cancel(id)
        cleaning.await()
        assertEquals(TrackDownloader.DOWNLOADING, statusOf(id))
        TrackDownloader.clearFinished()
        assertEquals(TrackDownloader.DOWNLOADING, statusOf(id))
        finishCleanup.complete(Unit)
        awaitStatus(id, TrackDownloader.CANCELLED)
    }

    @Test
    fun aCancelDuringPublishIsRefusedAndTheRowIsNotCleared() = runBlocking {
        val publishing = CompletableDeferred<Unit>()
        val committed = CompletableDeferred<Unit>()
        TrackDownloader.downloadImpl = { _, _, _, life ->
            life.beginPublish()
            publishing.complete(Unit)
            withContext(NonCancellable) { committed.await() }
            TrackDownloader.Completed("A - B.flac", "Music/AsukaMujica/A - B.flac", 10L, 10L)
        }
        val id = TrackDownloader.enqueue(QueueTrack(pluginId = "dl-p", trackId = "t1"), "hq").data
        publishing.await()
        TrackDownloader.cancel(id)
        TrackDownloader.clearFinished()
        assertEquals(TrackDownloader.DOWNLOADING, statusOf(id))
        committed.complete(Unit)
        awaitStatus(id, TrackDownloader.COMPLETED)
        assertEquals("A - B.flac", TrackDownloader.listDownloads().first { it.id == id }.fileName)
    }

    @Test
    fun cancelAndDrainPluginCancelsQueuedAndRunningAndWaitsForTheirCleanup() = runBlocking {
        val started = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val released = Collections.synchronizedList(ArrayList<String>())
        fun startedOf(trackId: String) = started.getOrPut(trackId) { CompletableDeferred() }
        TrackDownloader.downloadImpl = { _, track, _, _ ->
            startedOf(track.trackId).complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    delay(50) // the session and relay released after the partial file
                    released += track.trackId
                }
            }
        }
        val a = TrackDownloader.enqueue(QueueTrack(pluginId = "dl-b", trackId = "t1"), "hq").data
        val b = TrackDownloader.enqueue(QueueTrack(pluginId = "dl-b", trackId = "t2"), "hq").data
        startedOf("t1").await()
        startedOf("t2").await()
        // Two permits: these wait in the queue.
        val queued = TrackDownloader.enqueue(QueueTrack(pluginId = "dl-b", trackId = "t3"), "hq").data
        val other = TrackDownloader.enqueue(QueueTrack(pluginId = "dl-c", trackId = "t4"), "hq").data
        assertEquals(TrackDownloader.QUEUED, statusOf(queued))

        TrackDownloader.cancelAndDrainPlugin("dl-b")
        assertEquals(setOf("t1", "t2"), released.toSet())
        assertEquals(TrackDownloader.CANCELLED, statusOf(a))
        assertEquals(TrackDownloader.CANCELLED, statusOf(b))
        assertEquals(TrackDownloader.CANCELLED, statusOf(queued))
        assertFalse(started.containsKey("t3"))
        // Another plugin's download goes on.
        startedOf("t4").await()
        assertEquals(TrackDownloader.DOWNLOADING, statusOf(other))
        TrackDownloader.cancelAndDrainPlugin("dl-c")
        assertEquals(TrackDownloader.CANCELLED, statusOf(other))
    }
}

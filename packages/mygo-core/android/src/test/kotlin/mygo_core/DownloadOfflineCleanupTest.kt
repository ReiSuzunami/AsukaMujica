package mygo_core

import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mygo_core.runtime.DeleteOutcome
import mygo_core.runtime.DownloadFileDeleter
import mygo_core.runtime.DownloadHistoryCodec
import mygo_core.runtime.FileHandle
import mygo_core.runtime.TrackDownloader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TrackDownloader: deleting, trimming and draining downloads with their offline cache. */
class DownloadOfflineCleanupTest : DownloadTestSupport() {
    @After
    fun tearDown() = tearDownDownloads()

    @Test
    fun deletingStopsOfflinePlaybackFirstAndDropsTheOfflineCache() {
        withOfflineRoot { _ ->
            runBlocking {
                val order = Collections.synchronizedList(ArrayList<String>())
                TrackDownloader.stopOfflinePlayback = { order += "stop:$it" }
                var outcome: DeleteOutcome = DeleteOutcome.Deleted
                TrackDownloader.fileDeleter = { order += "delete"; outcome }

                val a = completedOffline("off-del-a", mediaHandle)
                assertTrue(artOf(a).isFile && lyricsOf(a).isFile)
                assertEquals("deleted", TrackDownloader.deleteDownload(a, deleteFile = true).data)
                assertEquals(listOf("stop:$a", "delete"), order.toList())
                assertFalse(artOf(a).exists())
                assertFalse(lyricsOf(a).exists())

                // A failed deletion keeps the record and its offline cache.
                order.clear()
                outcome = DeleteOutcome.Failed("permission", "no")
                val b = completedOffline("off-del-b", mediaHandle)
                assertFalse(TrackDownloader.deleteDownload(b, deleteFile = true).ok)
                assertEquals(listOf("stop:$b", "delete"), order.toList())
                assertTrue(has(b) && artOf(b).isFile && lyricsOf(b).isFile)

                // Removing only the record leaves playback alone but drops the cache.
                order.clear()
                assertEquals("removed", TrackDownloader.deleteDownload(b, deleteFile = false).data)
                assertTrue(order.isEmpty())
                assertFalse(artOf(b).exists() || lyricsOf(b).exists())

                // clearFinished drops every finished entry's cache (never a saved file).
                val c = completedOffline("off-del-c", mediaHandle)
                val d = completedOffline("off-del-d", null, withLyrics = false)
                TrackDownloader.clearFinished()
                assertTrue(order.isEmpty())
                for (id in listOf(c, d)) assertFalse(artOf(id).exists() || lyricsOf(id).exists())
            }
        }
    }

    @Test
    fun historyTrimEvictsTheOldestEntrysOfflineCache() {
        withOfflineRoot { _ ->
            runBlocking {
                val oldest = completedOffline("off-trim-0", mediaHandle)
                TrackDownloader.downloadImpl = { _, t, _, _ ->
                    TrackDownloader.Completed("${t.trackId}.flac", "Music/AsukaMujica/${t.trackId}.flac", 1L, 1L)
                }
                val ids = (1 until TrackDownloader.MAX_HISTORY).map {
                    TrackDownloader.enqueue(QueueTrack(pluginId = "dl-trim", trackId = "t$it"), "hq").data
                }
                for (id in ids) awaitStatus(id, TrackDownloader.COMPLETED)
                assertTrue(has(oldest) && artOf(oldest).isFile)
                val last = TrackDownloader.enqueue(QueueTrack(pluginId = "dl-trim", trackId = "t-last"), "hq").data
                awaitStatus(last, TrackDownloader.COMPLETED)
                assertFalse(has(oldest))
                assertFalse(artOf(oldest).exists() || lyricsOf(oldest).exists())
            }
        }
    }

    @Test
    fun historyRoundTripsOfflineFieldsAndHydrationDropsForeignCovers() {
        val items = listOf(
            DownloadItem(id = "r1", status = TrackDownloader.COMPLETED, album = "迷迷", durationMs = 245_000L, artworkPath = "/x/r1.art"),
            DownloadItem(id = "r2", status = TrackDownloader.FAILED),
        )
        val decoded = DownloadHistoryCodec.decodeHistory(DownloadHistoryCodec.encodeHistory(items, emptyMap()))
        assertEquals(items, decoded.items)
        val negative = """{"v":1,"items":[{"id":"n","status":"failed","durationMs":-5}]}"""
        assertEquals(0L, DownloadHistoryCodec.decodeHistory(negative).items.single().durationMs)

        withOfflineRoot { root ->
            val artDir = TrackDownloader.offlineArtworkDir().apply { mkdirs() }
            val lyricsDir = TrackDownloader.offlineLyricsDir().apply { mkdirs() }
            val good = File(artDir, "h-good.art").apply { writeText("x") }
            val stray = File(root, "stray.art").apply { writeText("x") }
            val orphanArt = File(artDir, "h-orphan.art").apply { writeText("x") }
            val orphanLyrics = File(lyricsDir, "h-orphan.lyrics.json").apply { writeText("{}") }
            val keptLyrics = File(lyricsDir, "h-good.lyrics.json").apply { writeText("{}") }
            val prefs = FakePrefs()
            prefs.values["history"] = DownloadHistoryCodec.encodeHistory(
                listOf(
                    DownloadItem(id = "h-good", status = TrackDownloader.COMPLETED, artworkPath = good.path),
                    DownloadItem(id = "h-stray", status = TrackDownloader.COMPLETED, artworkPath = stray.path),
                    DownloadItem(id = "h-gone", status = TrackDownloader.COMPLETED, artworkPath = File(artDir, "h-gone.art").path),
                ),
                emptyMap(),
            )
            TrackDownloader.resetForTest()
            TrackDownloader.testPrefs = prefs
            val byId = TrackDownloader.listDownloads().associateBy { it.id }
            assertEquals(good.canonicalPath, byId.getValue("h-good").artworkPath)
            assertEquals("", byId.getValue("h-stray").artworkPath)
            assertEquals("", byId.getValue("h-gone").artworkPath)
            // Cache files of downloads no longer listed are swept; listed ones stay.
            assertFalse(orphanArt.exists() || orphanLyrics.exists())
            assertTrue(good.isFile && keptLyrics.isFile && stray.isFile)
            // The cleared paths are what is persisted back.
            assertEquals("", persisted(prefs).items.first { it.id == "h-stray" }.artworkPath)
        }
    }

    @Test
    fun deletingAPlayingTrackOfARetiredFolderKeepsTheGrantUntilTheDeleteEnds() = runBlocking {
        val tree = "content://com.android.externalstorage.documents/tree/primary%3AOld"
        val prefs = FakePrefs().apply { values["treeUri"] = tree }
        TrackDownloader.resetForTest()
        TrackDownloader.testPrefs = prefs
        val released = Collections.synchronizedList(ArrayList<String>())
        TrackDownloader.grantReleaser = { released += it }
        TrackDownloader.treeGrantChecker = { it == tree }
        TrackDownloader.treeReadGrantChecker = { it == tree }
        TrackDownloader.treeDocQuerier = { DownloadFileDeleter.DocInfo("audio/flac", 10L) }
        val handle = FileHandle("tree", "$tree/document/primary%3AOld%2Fa.flac", tree, 10L, "audio/flac")
        val order = Collections.synchronizedList(ArrayList<String>())
        val refsAfterStop = AtomicInteger(-1)
        val refsDuringDelete = AtomicInteger(-1)
        val releasedDuringDelete = Collections.synchronizedList(ArrayList<String>())
        try {
            val id = completedDownload("retired-playing", handle)
            // It plays (the player holds one folder reference), then the folder is reset: the grant waits.
            assertEquals(tree, TrackDownloader.resolveOfflineTarget(id).treeUri)
            assertEquals(1, TrackDownloader.treeRefsForTest(tree))
            TrackDownloader.resetDownloadDir()
            assertTrue(TrackDownloader.treeGrantPendingForTest(tree))
            assertTrue(released.isEmpty())

            // Stopping playback lets go of the player's reference, as the service does.
            TrackDownloader.stopOfflinePlayback = { stopped ->
                order += "stop:$stopped"
                TrackDownloader.releaseTreeRef(tree)
                refsAfterStop.set(TrackDownloader.treeRefsForTest(tree))
            }
            TrackDownloader.fileDeleter = {
                order += "delete"
                refsDuringDelete.set(TrackDownloader.treeRefsForTest(tree))
                releasedDuringDelete += released
                DeleteOutcome.Deleted
            }
            assertEquals("deleted", TrackDownloader.deleteDownload(id, deleteFile = true).data)
            assertEquals(listOf("stop:$id", "delete"), order.toList())
            // The delete's own reference outlived playback's: the retired grant was still held while deleting.
            assertEquals(1, refsAfterStop.get())
            assertEquals(1, refsDuringDelete.get())
            assertTrue(releasedDuringDelete.isEmpty())
            // ...and goes with the delete's reference, once.
            assertEquals(listOf(tree), released.toList())
            assertEquals(0, TrackDownloader.treeRefsForTest(tree))
            assertFalse(TrackDownloader.treeGrantPendingForTest(tree))
            assertFalse(has(id))
        } finally {
            TrackDownloader.resetForTest()
        }
    }

    @Test
    fun drainingAPluginWaitsForItsTimedOutExtrasCallToReleaseItsSession() = runBlocking {
        TrackDownloader.resetForTest()
        val held = AtomicInteger()
        val releasedAt = AtomicInteger()
        TrackDownloader.sessionRetainer = { held.incrementAndGet() }
        TrackDownloader.sessionReleaser = { releasedAt.incrementAndGet(); held.decrementAndGet() }
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        try {
            // A cover / lyrics call that outlives its wait (a blocking engine call ignores cancellation).
            val answer = TrackDownloader.boundedEngineCallForTest("dl-extras", 50L) {
                entered.countDown()
                finish.await(5, TimeUnit.SECONDS)
                "late"
            }
            assertNull(answer)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(1, held.get())
            assertEquals(1, TrackDownloader.extraJobsForTest("dl-extras"))

            // Another plugin's drain doesn't wait for it.
            withTimeout(2_000) { TrackDownloader.cancelAndDrainPlugin("dl-other") }

            val drain = async(Dispatchers.Default) { TrackDownloader.cancelAndDrainPlugin("dl-extras") }
            delay(150)
            assertFalse("the drain returned while the extras call still held its session", drain.isCompleted)
            assertEquals(1, held.get())

            finish.countDown()
            withTimeout(5_000) { drain.await() }
            // Returned only after that call's session was released.
            assertEquals(0, held.get())
            assertEquals(1, releasedAt.get())
            assertEquals(0, TrackDownloader.extraJobsForTest("dl-extras"))
        } finally {
            finish.countDown()
            TrackDownloader.resetForTest()
        }
    }

    @Test
    fun offlineCacheCleanupIsDispatchedOutsideTheListCalls() {
        withOfflineRoot { _ ->
            runBlocking {
                val dispatched = Collections.synchronizedList(ArrayList<() -> Unit>())
                val a = completedOffline("off-async-a", mediaHandle)
                assertTrue(artOf(a).isFile && lyricsOf(a).isFile)
                TrackDownloader.dispatchCacheCleanup = { dispatched += it }

                // clearFinished only drops the records; the files go when the dispatched cleanup runs.
                TrackDownloader.clearFinished()
                assertFalse(has(a))
                assertTrue(artOf(a).isFile && lyricsOf(a).isFile)
                assertEquals(1, dispatched.size)
                dispatched.removeAt(0)()
                assertFalse(artOf(a).exists() || lyricsOf(a).exists())

                // Removing only the record: same.
                val b = completedOffline("off-async-b", mediaHandle)
                assertEquals("removed", TrackDownloader.deleteDownload(b, deleteFile = false).data)
                assertTrue(artOf(b).isFile)
                dispatched.removeAt(0)()
                assertFalse(artOf(b).exists() || lyricsOf(b).exists())

                // The hydration sweep is dispatched too and spares what is listed by the time it runs.
                val artDir = TrackDownloader.offlineArtworkDir().apply { mkdirs() }
                val orphan = File(artDir, "h-orphan2.art").apply { writeText("x") }
                TrackDownloader.resetForTest()
                TrackDownloader.testPrefs = FakePrefs()
                TrackDownloader.dispatchCacheCleanup = { dispatched += it }
                assertTrue(TrackDownloader.listDownloads().none { it.id == "h-orphan2" })
                assertTrue(orphan.isFile)
                assertEquals(1, dispatched.size)
                val late = completedOffline("off-async-late", mediaHandle)
                dispatched.removeAt(0)()
                assertFalse(orphan.exists())
                assertTrue(artOf(late).isFile && lyricsOf(late).isFile)
            }
        }
    }
}

package mygo_core

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import mygo_core.runtime.DeleteOutcome
import mygo_core.runtime.DownloadFileDeleter
import mygo_core.runtime.FileHandle
import mygo_core.runtime.TrackDownloader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TrackDownloader: deleting downloads (records, saved files, app-folder confinement). */
class DownloadDeleteTest : DownloadTestSupport() {
    @After
    fun tearDown() = tearDownDownloads()

    // ---- deleting downloads and the persisted history ----

    @Test
    fun deleteWithoutFileRemovesTheRecordOnlyAndIsIdempotent() = runBlocking {
        val deleter = RecordingDeleter()
        TrackDownloader.fileDeleter = deleter.fn
        val id = completedDownload("del-keep", mediaHandle)
        assertEquals(mediaHandle, TrackDownloader.handleOf(id))

        val r = TrackDownloader.deleteDownload("  $id  ", deleteFile = false)
        assertEquals(CallResult(ok = true, code = "", message = "", data = "removed"), r)
        assertFalse(has(id))
        assertNull(TrackDownloader.handleOf(id))
        assertTrue(deleter.calls.isEmpty())

        // Already gone: still ok, nothing deleted.
        assertEquals("removed", TrackDownloader.deleteDownload(id, deleteFile = true).data)
        assertTrue(deleter.calls.isEmpty())

        // A failed download has no saved file: deleteFile only removes its record.
        val failed = failedDownload("del-failed")
        val rf = TrackDownloader.deleteDownload(failed, deleteFile = true)
        assertTrue(rf.ok)
        assertEquals("removed", rf.data)
        assertFalse(has(failed))
        assertTrue(deleter.calls.isEmpty())

        val empty = TrackDownloader.deleteDownload("   ", deleteFile = true)
        assertFalse(empty.ok)
        assertEquals("not_found", empty.code)
    }

    @Test
    fun deleteWithFilePassesTheExactHandleAndRemovesTheRecordWhenDeletedOrGone() = runBlocking {
        val deleter = RecordingDeleter(DeleteOutcome.Deleted)
        TrackDownloader.fileDeleter = deleter.fn
        // A SAF delete first checks (and holds) its folder's persisted grant.
        TrackDownloader.treeGrantChecker = { true }
        val treeHandle = FileHandle(
            "tree",
            "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2Fa.flac",
            "content://com.android.externalstorage.documents/tree/primary%3AMusic",
        )
        val a = completedDownload("del-a", treeHandle)
        val ra = TrackDownloader.deleteDownload(a, deleteFile = true)
        assertEquals(CallResult(ok = true, code = "", message = "", data = "deleted"), ra)
        assertEquals(listOf(treeHandle), deleter.calls.toList())
        assertFalse(has(a))
        assertNull(TrackDownloader.handleOf(a))

        deleter.outcome = DeleteOutcome.AlreadyGone
        val fileHandle = FileHandle("file", "/storage/emulated/0/Android/data/x/files/Music/AsukaMujica/b.flac")
        val b = completedDownload("del-b", fileHandle)
        val rb = TrackDownloader.deleteDownload(b, deleteFile = true)
        assertTrue(rb.ok)
        assertEquals("missing", rb.data)
        assertEquals(fileHandle, deleter.calls.last())
        assertFalse(has(b))
        TrackDownloader.treeGrantChecker = { false }
    }

    @Test
    fun aFailedFileDeletionKeepsTheRecordAndItsHandle() = runBlocking {
        val deleter = RecordingDeleter(DeleteOutcome.Failed("permission", "AsukaMujica no longer has permission to delete this file"))
        TrackDownloader.fileDeleter = deleter.fn
        val id = completedDownload("del-perm", mediaHandle)
        val r = TrackDownloader.deleteDownload(id, deleteFile = true)
        assertFalse(r.ok)
        assertEquals("permission", r.code)
        assertEquals("AsukaMujica no longer has permission to delete this file", r.message)
        assertEquals(listOf(mediaHandle), deleter.calls.toList())
        assertEquals(TrackDownloader.COMPLETED, statusOf(id))
        assertEquals(mediaHandle, TrackDownloader.handleOf(id))

        // A deleter that throws is an internal failure, the record kept too.
        TrackDownloader.fileDeleter = { throw IllegalStateException("provider crashed") }
        val r2 = TrackDownloader.deleteDownload(id, deleteFile = true)
        assertFalse(r2.ok)
        assertEquals("internal", r2.code)
        assertTrue(has(id))

        // The user can still drop just the record afterwards.
        assertEquals("removed", TrackDownloader.deleteDownload(id, deleteFile = false).data)
        assertFalse(has(id))
    }

    @Test
    fun aMissingHandleIsNotFoundAndKeepsTheRecord() = runBlocking {
        val deleter = RecordingDeleter()
        TrackDownloader.fileDeleter = deleter.fn
        val id = completedDownload("del-nohandle", null)
        val r = TrackDownloader.deleteDownload(id, deleteFile = true)
        assertFalse(r.ok)
        assertEquals("not_found", r.code)
        assertTrue(deleter.calls.isEmpty())
        assertEquals(TrackDownloader.COMPLETED, statusOf(id))
    }

    @Test
    fun activeAndQueuedDownloadsAreBusy() = runBlocking {
        val deleter = RecordingDeleter()
        TrackDownloader.fileDeleter = deleter.fn
        TrackDownloader.downloadImpl = { _, _, _, _ -> awaitCancellation() }
        val a = TrackDownloader.enqueue(QueueTrack(pluginId = "dl-busy", trackId = "t1"), "hq").data
        val b = TrackDownloader.enqueue(QueueTrack(pluginId = "dl-busy", trackId = "t2"), "hq").data
        awaitStatus(a, TrackDownloader.DOWNLOADING)
        awaitStatus(b, TrackDownloader.DOWNLOADING)
        val queued = TrackDownloader.enqueue(QueueTrack(pluginId = "dl-busy", trackId = "t3"), "hq").data
        assertEquals(TrackDownloader.QUEUED, statusOf(queued))
        for (id in listOf(a, queued)) {
            for (deleteFile in listOf(true, false)) {
                val r = TrackDownloader.deleteDownload(id, deleteFile)
                assertFalse(r.ok)
                assertEquals("busy", r.code)
                assertEquals("cancel the active download before deleting it", r.message)
                assertTrue(has(id))
            }
        }
        TrackDownloader.cancelAndDrainPlugin("dl-busy")
        assertEquals(TrackDownloader.CANCELLED, statusOf(a))
        // Cancelled: no saved file, so deleteFile just drops the record.
        assertEquals("removed", TrackDownloader.deleteDownload(a, deleteFile = true).data)
        assertFalse(has(a))
        assertTrue(deleter.calls.isEmpty())
    }

    @Test
    fun aConcurrentDeleteOfTheSameDownloadIsBusy() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        TrackDownloader.fileDeleter = {
            calls.incrementAndGet()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            DeleteOutcome.Deleted
        }
        val id = completedDownload("del-race", mediaHandle)
        val first = async(Dispatchers.Default) { TrackDownloader.deleteDownload(id, deleteFile = true) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        for (deleteFile in listOf(true, false)) {
            val r = TrackDownloader.deleteDownload(id, deleteFile)
            assertFalse(r.ok)
            assertEquals("busy", r.code)
            assertEquals("deletion is already in progress", r.message)
        }
        assertTrue(has(id))
        release.countDown()
        assertEquals("deleted", first.await().data)
        assertEquals(1, calls.get())
        assertFalse(has(id))
    }

    @Test
    fun clearFinishedDropsRecordsAndHandlesButNeverDeletesFiles() = runBlocking {
        val deleter = RecordingDeleter()
        TrackDownloader.fileDeleter = deleter.fn
        val done = completedDownload("clr-done", mediaHandle)
        val failed = failedDownload("clr-failed")
        TrackDownloader.clearFinished()
        assertFalse(has(done))
        assertFalse(has(failed))
        assertNull(TrackDownloader.handleOf(done))
        assertTrue(deleter.calls.isEmpty())
    }

    @Test
    fun deleteAppFileStaysInsideTheDownloadFolder() {
        val root = java.nio.file.Files.createTempDirectory("mygo-dl").toFile()
        try {
            val dir = File(root, "Music/AsukaMujica").apply { assertTrue(mkdirs()) }
            val inside = File(dir, "MyGO!!!!! - 春日影.flac").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            assertEquals(DeleteOutcome.Deleted, DownloadFileDeleter.deleteAppFile(inside.absolutePath, dir))
            assertFalse(inside.exists())
            assertEquals(DeleteOutcome.AlreadyGone, DownloadFileDeleter.deleteAppFile(inside.absolutePath, dir))

            val escape = File(root, "Music/escape.mp3").apply { writeBytes(byteArrayOf(4)) }
            fun refused(path: String) {
                val r = DownloadFileDeleter.deleteAppFile(path, dir)
                assertTrue("$path -> $r", r is DeleteOutcome.Failed && r.code == "permission")
            }
            refused(dir.absolutePath + File.separator + ".." + File.separator + "escape.mp3")
            refused(escape.absolutePath)
            refused(dir.absolutePath) // the folder itself
            refused("escape.mp3") // relative
            refused("")
            assertTrue(escape.exists())
            // A directory inside is not a file to delete.
            val sub = File(dir, "sub").apply { assertTrue(mkdirs()) }
            refused(sub.absolutePath)
            assertTrue(sub.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}

package mygo_core

import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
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

/** TrackDownloader: the persisted history, its hydration, and verified SAF / MediaStore deletes. */
class DownloadHistoryTest : DownloadTestSupport() {
    @After
    fun tearDown() = tearDownDownloads()

    @Test
    fun historyRoundTripsTerminalEntriesAndCompletedHandles() {
        val tree = FileHandle("tree", "content://p/tree/t/document/d", "content://p/tree/t")
        val items = listOf(
            DownloadItem(
                id = "c1", pluginId = "p", trackId = "t1", title = "春日影", artist = "MyGO!!!!!", quality = "lossless",
                status = TrackDownloader.COMPLETED, bytesRead = 10L, totalBytes = 10L,
                fileName = "MyGO!!!!! - 春日影.flac", savedPath = "Music/AsukaMujica/MyGO!!!!! - 春日影.flac",
            ),
            DownloadItem(id = "c2", status = TrackDownloader.COMPLETED, fileName = "x.mp3"),
            DownloadItem(id = "f1", status = TrackDownloader.FAILED, errorCode = "unavailable", error = "HTTP 403"),
            DownloadItem(id = "x1", status = TrackDownloader.CANCELLED),
            DownloadItem(id = "q1", status = TrackDownloader.QUEUED),
            DownloadItem(id = "d1", status = TrackDownloader.DOWNLOADING),
            DownloadItem(id = "c1", status = TrackDownloader.FAILED), // duplicate id
        )
        val handles = mapOf(
            "c1" to tree,
            "c2" to FileHandle("file", "/data/Music/AsukaMujica/x.mp3"),
            "f1" to mediaHandle, // a failed entry never carries one
            "q1" to mediaHandle,
        )
        val h = DownloadHistoryCodec.decodeHistory(DownloadHistoryCodec.encodeHistory(items, handles))
        assertEquals(items.subList(0, 4), h.items)
        assertEquals(mapOf("c1" to tree, "c2" to FileHandle("file", "/data/Music/AsukaMujica/x.mp3")), h.handles)

        // Capped at MAX_HISTORY, newest first.
        val many = (0 until TrackDownloader.MAX_HISTORY + 50).map {
            DownloadItem(id = "m$it", status = TrackDownloader.COMPLETED)
        }
        val capped = DownloadHistoryCodec.decodeHistory(
            DownloadHistoryCodec.encodeHistory(many, many.associate { it.id to FileHandle("file", "/m/${it.id}") }),
        )
        assertEquals(TrackDownloader.MAX_HISTORY, capped.items.size)
        assertEquals("m0", capped.items.first().id)
        assertEquals("m${TrackDownloader.MAX_HISTORY - 1}", capped.items.last().id)
        assertEquals(TrackDownloader.MAX_HISTORY, capped.handles.size)
    }

    @Test
    fun decodeHistorySkipsMalformedEntries() {
        val json = """{"v":1,"items":[
            5, "x", null,
            {"status":"completed"},
            {"id":"  ","status":"failed"},
            {"id":"active","status":"downloading"},
            {"id":"ok","status":"failed","bytesRead":-5},
            {"id":"ok","status":"completed"},
            {"id":"badkind","status":"completed","handle":{"kind":"bogus","uri":"x"}},
            {"id":"emptyuri","status":"completed","handle":{"kind":"file","uri":""}},
            {"id":"nothandle","status":"completed","handle":"nope"},
            {"id":"good","status":"completed","handle":{"kind":"media","uri":"content://media/external/audio/media/1"}}
        ]}"""
        val h = DownloadHistoryCodec.decodeHistory(json)
        assertEquals(listOf("ok", "badkind", "emptyuri", "nothandle", "good"), h.items.map { it.id })
        assertEquals(TrackDownloader.FAILED, h.items.first().status)
        assertEquals(0L, h.items.first().bytesRead)
        assertEquals(mapOf("good" to FileHandle("media", "content://media/external/audio/media/1")), h.handles)
        for (garbage in listOf(null, "", "not json", "[]", "{}", """{"items":{}}""")) {
            val e = DownloadHistoryCodec.decodeHistory(garbage)
            assertTrue(garbage.toString(), e.items.isEmpty() && e.handles.isEmpty())
        }
    }

    @Test
    fun historyIsHydratedOnceAndKeptInSyncWithTheList() = runBlocking {
        val prefs = FakePrefs()
        val oldHandle = FileHandle("media", "content://media/external_primary/audio/media/7")
        prefs.values["history"] = DownloadHistoryCodec.encodeHistory(
            listOf(
                DownloadItem(id = "old-1", pluginId = "p", trackId = "t", status = TrackDownloader.COMPLETED, fileName = "old.flac"),
                DownloadItem(id = "old-2", pluginId = "p", trackId = "u", status = TrackDownloader.FAILED, error = "HTTP 403"),
            ),
            mapOf("old-1" to oldHandle),
        )
        TrackDownloader.resetForTest()
        TrackDownloader.testPrefs = prefs
        val deleter = RecordingDeleter()
        TrackDownloader.fileDeleter = deleter.fn

        // Restored from the store, handle included.
        assertEquals(listOf("old-1", "old-2"), TrackDownloader.listDownloads().map { it.id })
        assertEquals(oldHandle, TrackDownloader.handleOf("old-1"))

        // A new completion is persisted in front, with its handle.
        val newHandle = FileHandle("file", "/data/Music/AsukaMujica/new.flac")
        val id = completedDownload("persist-1", newHandle)
        var h = persisted(prefs)
        assertEquals(listOf(id, "old-1", "old-2"), h.items.map { it.id })
        assertEquals(mapOf(id to newHandle, "old-1" to oldHandle), h.handles)

        // Hydration happens once: a later store change is not merged again.
        prefs.values["history"] = DownloadHistoryCodec.encodeHistory(
            listOf(DownloadItem(id = "ghost", status = TrackDownloader.CANCELLED)), emptyMap(),
        )
        assertFalse(has("ghost"))

        // Deleting a restored download's file uses its persisted handle and leaves the store.
        assertEquals("deleted", TrackDownloader.deleteDownload("old-1", deleteFile = true).data)
        assertEquals(listOf(oldHandle), deleter.calls.toList())
        h = persisted(prefs)
        assertEquals(listOf(id, "old-2"), h.items.map { it.id })
        assertEquals(mapOf(id to newHandle), h.handles)

        // Clearing empties the persisted history without deleting anything.
        TrackDownloader.clearFinished()
        assertTrue(persisted(prefs).items.isEmpty())
        assertEquals(1, deleter.calls.size)
    }
    // ---- delete safety: target identity, unavailable folders, unreadable history, held grants ----

    @Test
    fun deleteAppFileRefusesSymlinksAndReplacedFilesAndDeletesTheExactFile() {
        val root = java.nio.file.Files.createTempDirectory("mygo-dl-safe").toFile()
        try {
            val dir = File(root, "Music/AsukaMujica").apply { assertTrue(mkdirs()) }
            val other = File(dir, "other.mp3").apply { writeBytes(ByteArray(7) { 9 }) }
            val outside = File(root, "outside.mp3").apply { writeBytes(ByteArray(7) { 8 }) }
            fun refusedPermission(path: String, expected: Long = -1L) {
                val r = DownloadFileDeleter.deleteAppFile(path, dir, expected)
                assertTrue("$path -> $r", r is DeleteOutcome.Failed && r.code == "permission")
            }

            // A link inside the folder to another regular file inside it: refused, neither touched.
            val inner = File(dir, "link.mp3")
            java.nio.file.Files.createSymbolicLink(inner.toPath(), other.toPath())
            refusedPermission(inner.absolutePath)
            refusedPermission(inner.absolutePath, expected = 7L)
            assertTrue(java.nio.file.Files.isSymbolicLink(inner.toPath()))
            assertTrue(other.exists())
            // A link pointing out of the folder.
            val out = File(dir, "out.mp3")
            java.nio.file.Files.createSymbolicLink(out.toPath(), outside.toPath())
            refusedPermission(out.absolutePath)
            assertTrue(outside.exists())
            // A dangling link: refused, never reported as already gone.
            val dangling = File(dir, "dangling.mp3")
            java.nio.file.Files.createSymbolicLink(dangling.toPath(), File(dir, "nowhere.mp3").toPath())
            refusedPermission(dangling.absolutePath)
            assertTrue(java.nio.file.Files.isSymbolicLink(dangling.toPath()))

            // A file whose size no longer matches what was written: replaced, kept.
            val r = DownloadFileDeleter.deleteAppFile(other.absolutePath, dir, expectedSizeBytes = 8L)
            assertEquals(
                DeleteOutcome.Failed(
                    "internal",
                    "the file at this location was modified or replaced; remove only the record or delete it in Files",
                ),
                r,
            )
            assertTrue(other.exists())
            // The exact size: deleted.
            assertEquals(DeleteOutcome.Deleted, DownloadFileDeleter.deleteAppFile(other.absolutePath, dir, 7L))
            assertFalse(other.exists())
            assertEquals(DeleteOutcome.AlreadyGone, DownloadFileDeleter.deleteAppFile(other.absolutePath, dir, 7L))
            // Unknown size (older records): still deletes a regular file.
            val legacy = File(dir, "legacy.flac").apply { writeBytes(byteArrayOf(1, 2)) }
            assertEquals(DeleteOutcome.Deleted, DownloadFileDeleter.deleteAppFile(legacy.absolutePath, dir))
            // A directory with a matching-looking name is never deleted.
            val sub = File(dir, "sub.flac").apply { assertTrue(mkdirs()) }
            refusedPermission(sub.absolutePath, expected = 4096L)
            assertTrue(sub.isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun treeTargetVerificationRefusesFoldersAndReplacedDocuments() {
        val replaced = DeleteOutcome.Failed(
            "internal",
            "the file at this location was modified or replaced; remove only the record or delete it in Files",
        )
        val h = FileHandle("tree", "content://p/tree/t/document/d", "content://p/tree/t", 10L, "audio/flac")
        // A folder is never deleted (deleteDocument would remove it recursively), whatever the record says.
        val dir = DownloadFileDeleter.verifyTreeTarget(h, "vnd.android.document/directory", -1L)
        assertEquals(DeleteOutcome.Failed("internal", "target is a folder, not the saved audio file"), dir)
        assertEquals(dir, DownloadFileDeleter.verifyTreeTarget(FileHandle("tree", "content://p/x"), "vnd.android.document/directory", 0L))
        // Size.
        assertEquals(replaced, DownloadFileDeleter.verifyTreeTarget(h, "audio/flac", 11L))
        assertNull(DownloadFileDeleter.verifyTreeTarget(h, "audio/flac", 10L))
        assertNull(DownloadFileDeleter.verifyTreeTarget(h, "audio/flac", -1L)) // the provider doesn't say
        assertNull(DownloadFileDeleter.verifyTreeTarget(h.copy(sizeBytes = -1L), "audio/flac", 99L)) // an older record
        // MIME type: another audio type or a container alias is fine; a different non-audio type is not.
        assertNull(DownloadFileDeleter.verifyTreeTarget(h, "audio/x-flac", 10L))
        for (alias in listOf("application/ogg", "video/mp4", "video/webm", "")) {
            assertNull(alias, DownloadFileDeleter.verifyTreeTarget(h, alias, 10L))
        }
        assertEquals(replaced, DownloadFileDeleter.verifyTreeTarget(h, "image/png", 10L))
        assertEquals(replaced, DownloadFileDeleter.verifyTreeTarget(h, "application/octet-stream", 10L))
        assertNull(DownloadFileDeleter.verifyTreeTarget(h.copy(mimeType = "application/octet-stream"), "APPLICATION/OCTET-STREAM", 10L))
        assertNull(DownloadFileDeleter.verifyTreeTarget(h.copy(mimeType = ""), "image/png", 10L)) // an older record

        // MediaStore: size only.
        val m = FileHandle("media", "content://media/external_primary/audio/media/1", "", 10L, "audio/flac")
        assertEquals(replaced, DownloadFileDeleter.verifyMediaTarget(m, 0L))
        assertEquals(replaced, DownloadFileDeleter.verifyMediaTarget(m, 12L))
        assertNull(DownloadFileDeleter.verifyMediaTarget(m, 10L))
        assertNull(DownloadFileDeleter.verifyMediaTarget(m, -1L))
        assertNull(DownloadFileDeleter.verifyMediaTarget(m.copy(sizeBytes = -1L), 12L))
    }

    @Test
    fun aMissingTreeDocumentIsGoneOnlyWhileItsFolderIsReachable() {
        assertEquals(DeleteOutcome.AlreadyGone, DownloadFileDeleter.treeDocumentMissing(grantHeld = true, treeRootReachable = true))
        val unavailable = DownloadFileDeleter.treeDocumentMissing(grantHeld = true, treeRootReachable = false)
        assertEquals(
            DeleteOutcome.Failed(
                "unavailable",
                "the download folder is currently unavailable; reconnect storage or remove only the record",
            ),
            unavailable,
        )
        for (reachable in listOf(true, false)) {
            val r = DownloadFileDeleter.treeDocumentMissing(grantHeld = false, treeRootReachable = reachable)
            assertTrue("$r", r is DeleteOutcome.Failed && r.code == "permission")
        }
    }

    @Test
    fun anUnavailableFolderKeepsTheRecordAndItsHandle() = runBlocking {
        TrackDownloader.resetForTest()
        try {
            val unavailable = DownloadFileDeleter.treeDocumentMissing(grantHeld = true, treeRootReachable = false)
            TrackDownloader.fileDeleter = { unavailable }
            val id = completedDownload("del-unmounted", mediaHandle)
            val r = TrackDownloader.deleteDownload(id, deleteFile = true)
            assertFalse(r.ok)
            assertEquals("unavailable", r.code)
            assertTrue(has(id))
            assertEquals(mediaHandle, TrackDownloader.handleOf(id))
        } finally {
            TrackDownloader.resetForTest()
        }
    }

    @Test
    fun anUnreadableHistoryIsNeverOverwritten() = runBlocking {
        TrackDownloader.resetForTest()
        val prefs = FlakyPrefs()
        val stored = DownloadHistoryCodec.encodeHistory(
            listOf(DownloadItem(id = "kept-1", status = TrackDownloader.COMPLETED, fileName = "kept.flac")),
            mapOf("kept-1" to FileHandle("media", "content://media/external_primary/audio/media/9", "", 3L, "audio/flac")),
        )
        prefs.inner.values["history"] = stored
        TrackDownloader.testPrefs = prefs
        val deleter = RecordingDeleter()
        TrackDownloader.fileDeleter = deleter.fn
        try {
            assertFalse(has("kept-1"))
            val done = completedDownload("unreadable-1", mediaHandle)
            val other = completedDownload("unreadable-2", mediaHandle)
            TrackDownloader.clearFinished()
            assertFalse(has(done))
            val third = completedDownload("unreadable-3", mediaHandle)
            assertEquals("deleted", TrackDownloader.deleteDownload(third, deleteFile = true).data)
            assertEquals("removed", TrackDownloader.deleteDownload(other, deleteFile = false).data)
            // Nothing was ever written: the unreadable store is intact.
            assertEquals(0, prefs.edits.get())
            assertEquals(stored, prefs.inner.values["history"])

            // Once readable, it is hydrated (and written back) for the first time.
            prefs.failReads = false
            assertTrue(has("kept-1"))
            assertTrue(prefs.edits.get() >= 1)
            assertEquals(listOf("kept-1"), persisted(prefs.inner).items.map { it.id })
            assertEquals(3L, TrackDownloader.handleOf("kept-1")?.sizeBytes)
        } finally {
            TrackDownloader.resetForTest()
        }
    }

    @Test
    fun aTreeDeleteHoldsItsFolderGrantUntilItFinishes() = runBlocking {
        TrackDownloader.resetForTest()
        val tree = "content://com.android.externalstorage.documents/tree/primary%3AMusic"
        val prefs = FakePrefs().apply { values["treeUri"] = tree }
        TrackDownloader.testPrefs = prefs
        val released = Collections.synchronizedList(ArrayList<String>())
        TrackDownloader.treeGrantChecker = { it == tree }
        TrackDownloader.grantReleaser = { released += it }
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val calls = AtomicInteger()
        val refsDuring = AtomicInteger(-1)
        TrackDownloader.fileDeleter = {
            calls.incrementAndGet()
            refsDuring.set(TrackDownloader.treeRefsForTest(tree))
            entered.countDown()
            finish.await(5, TimeUnit.SECONDS)
            DeleteOutcome.Deleted
        }
        val handle = FileHandle("tree", "$tree/document/primary%3AMusic%2Fa.flac", tree, 10L, "audio/flac")
        try {
            val id = completedDownload("grant-hold", handle)
            val del = async(Dispatchers.Default) { TrackDownloader.deleteDownload(id, deleteFile = true) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(1, refsDuring.get())

            // The folder is reset mid-delete: its grant release waits for the delete.
            TrackDownloader.resetDownloadDir()
            assertTrue(prefs.values["treeUri"] == null)
            assertTrue(TrackDownloader.treeGrantPendingForTest(tree))
            assertTrue(released.isEmpty())

            finish.countDown()
            assertEquals("deleted", del.await().data)
            assertEquals(listOf(tree), released.toList())
            assertEquals(0, TrackDownloader.treeRefsForTest(tree))
            assertFalse(TrackDownloader.treeGrantPendingForTest(tree))

            // Without the grant: refused before the deleter runs, no reference taken, the record kept.
            TrackDownloader.treeGrantChecker = { false }
            val id2 = completedDownload("grant-gone", handle)
            val r = TrackDownloader.deleteDownload(id2, deleteFile = true)
            assertFalse(r.ok)
            assertEquals("permission", r.code)
            assertEquals(1, calls.get())
            assertTrue(has(id2))
            assertEquals(0, TrackDownloader.treeRefsForTest(tree))

            // The current folder is not released when its delete ends.
            prefs.values["treeUri"] = tree
            TrackDownloader.treeGrantChecker = { it == tree }
            TrackDownloader.fileDeleter = { DeleteOutcome.Deleted }
            assertEquals("deleted", TrackDownloader.deleteDownload(id2, deleteFile = true).data)
            assertEquals(listOf(tree), released.toList())
            assertEquals(0, TrackDownloader.treeRefsForTest(tree))
        } finally {
            finish.countDown()
            TrackDownloader.resetForTest()
        }
    }

    @Test
    fun historyRoundTripsHandleSizeAndMimeAndDefaultsOlderHandles() {
        val items = listOf(
            DownloadItem(id = "t", status = TrackDownloader.COMPLETED),
            DownloadItem(id = "m", status = TrackDownloader.COMPLETED),
            DownloadItem(id = "f", status = TrackDownloader.COMPLETED),
        )
        val handles = mapOf(
            "t" to FileHandle("tree", "content://p/tree/t/document/d", "content://p/tree/t", 1_234_567L, "audio/flac"),
            "m" to FileHandle("media", "content://media/external_primary/audio/media/3", "", 42L, "audio/mpeg"),
            "f" to FileHandle("file", "/data/Music/AsukaMujica/f.ogg"), // unknown size and type
        )
        val h = DownloadHistoryCodec.decodeHistory(DownloadHistoryCodec.encodeHistory(items, handles))
        assertEquals(handles, h.handles)
        assertEquals(1_234_567L, h.handles.getValue("t").sizeBytes)
        assertEquals("audio/mpeg", h.handles.getValue("m").mimeType)

        // A history written before sizes and types were kept.
        val old = """{"v":1,"items":[
            {"id":"o1","status":"completed","handle":{"kind":"tree","uri":"content://p/tree/t/document/o","tree":"content://p/tree/t"}},
            {"id":"o2","status":"completed","handle":{"kind":"file","uri":"/data/o2.mp3","size":"junk","mime":null}}
        ]}"""
        val decoded = DownloadHistoryCodec.decodeHistory(old)
        assertEquals(
            mapOf(
                "o1" to FileHandle("tree", "content://p/tree/t/document/o", "content://p/tree/t", -1L, ""),
                "o2" to FileHandle("file", "/data/o2.mp3", "", -1L, ""),
            ),
            decoded.handles,
        )
        // ...and before album / duration / cached covers were kept.
        for (item in decoded.items) {
            assertEquals("", item.album)
            assertEquals(0L, item.durationMs)
            assertEquals("", item.artworkPath)
        }
    }
}

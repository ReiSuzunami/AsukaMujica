package mygo_core

import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import mygo_core.runtime.DownloadFileDeleter
import mygo_core.runtime.FileHandle
import mygo_core.runtime.OfflineMediaResolver
import mygo_core.runtime.TrackDownloader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TrackDownloader: offline playback (cached lyrics / covers, verified playable targets). */
class DownloadOfflineTest : DownloadTestSupport() {
    @After
    fun tearDown() = tearDownDownloads()

    // ---- offline playback: cached lyrics / covers, verified playable targets ----

    @Test
    fun safeIdsAreShortPlainTokens() {
        assertTrue(OfflineMediaResolver.isSafeId("0f8fad5b-d9cb-469f-a165-70867728950e"))
        assertTrue(OfflineMediaResolver.isSafeId("a_B-9"))
        assertTrue(OfflineMediaResolver.isSafeId("x".repeat(64)))
        for (bad in listOf("", "x".repeat(65), "..", "a/b", "a\\b", "a.b", "a b", "a\u0000", "春日影")) {
            assertFalse(bad, OfflineMediaResolver.isSafeId(bad))
        }
        assertEquals("abc", OfflineMediaResolver.offlineCacheIdOf("abc.art"))
        assertEquals("abc", OfflineMediaResolver.offlineCacheIdOf("abc.lyrics.json.tmp"))
        assertNull(OfflineMediaResolver.offlineCacheIdOf("a.b.art"))
        assertNull(OfflineMediaResolver.offlineCacheIdOf("cover.png"))
    }

    @Test
    fun offlineLyricsReadsOnlyConfinedJsonObjects() {
        withOfflineRoot { root ->
            runBlocking {
                val dir = TrackDownloader.offlineLyricsDir().apply { mkdirs() }
                val json = """{"lines":[{"startMs":0,"text":"春日影"}]}"""
                File(dir, "good-1.lyrics.json").writeText(json)
                assertEquals(json, TrackDownloader.offlineLyrics("good-1"))
                assertEquals(json, TrackDownloader.offlineLyrics("  good-1 "))
                assertEquals("", TrackDownloader.offlineLyrics("missing"))

                // Ids that are not plain tokens never become a path.
                for (bad in listOf("", "../lyrics/good-1", "good-1/../good-1", "..", "good 1", "x".repeat(65))) {
                    assertEquals(bad, "", TrackDownloader.offlineLyrics(bad))
                }

                // Symlinks (pointing out, or at another lyrics file inside) are never followed.
                val outside = File(root, "secret.json").apply { writeText("""{"token":"x"}""") }
                if (symlinkOrSkip(File(dir, "out.lyrics.json"), outside)) {
                    assertEquals("", TrackDownloader.offlineLyrics("out"))
                }
                if (symlinkOrSkip(File(dir, "alias.lyrics.json"), File(dir, "good-1.lyrics.json"))) {
                    assertEquals("", TrackDownloader.offlineLyrics("alias"))
                }

                // A folder, an oversized file, anything but a JSON object, an empty file.
                File(dir, "folder.lyrics.json").mkdirs()
                assertEquals("", TrackDownloader.offlineLyrics("folder"))
                val big = "{\"a\":\"" + "x".repeat(TrackDownloader.MAX_OFFLINE_LYRICS_BYTES.toInt()) + "\"}"
                File(dir, "big.lyrics.json").writeText(big)
                assertEquals("", TrackDownloader.offlineLyrics("big"))
                File(dir, "arr.lyrics.json").writeText("[1,2]")
                assertEquals("", TrackDownloader.offlineLyrics("arr"))
                File(dir, "empty.lyrics.json").writeText("")
                assertEquals("", TrackDownloader.offlineLyrics("empty"))
                // Exactly at the cap is still fine.
                val atCap = "{\"a\":\"" + "x".repeat(TrackDownloader.MAX_OFFLINE_LYRICS_BYTES.toInt() - 8) + "\"}"
                assertEquals(TrackDownloader.MAX_OFFLINE_LYRICS_BYTES.toInt(), atCap.length)
                File(dir, "cap.lyrics.json").writeText(atCap)
                assertEquals(atCap, TrackDownloader.offlineLyrics("cap"))
            }
        }
    }

    @Test
    fun resolveOfflineAppFileVerifiesTheSavedFileAndItsCover() {
        withOfflineRoot { root ->
            runBlocking {
                val music = File(root, "ext/Music/AsukaMujica").apply { mkdirs() }
                TrackDownloader.appDownloadDir = { music }
                val audio = File(music, "A - B.flac").apply { writeBytes(ByteArray(10) { 7 }) }
                val handle = FileHandle("file", audio.path, "", 10L, "audio/flac")
                val id = completedOffline("off-file", handle)
                val item = TrackDownloader.listDownloads().first { it.id == id }
                assertEquals("Album", item.album)
                assertEquals(123_000L, item.durationMs)

                val t = TrackDownloader.resolveOfflineTarget(id)
                assertEquals("file", t.kind)
                assertEquals(audio.canonicalPath, t.location)
                assertEquals("audio/flac", t.mimeType)
                assertEquals(artOf(id).canonicalPath, t.artworkPath)
                assertNull(t.treeUri)

                // A cover that became a symlink is dropped; the audio still plays.
                artOf(id).delete()
                if (symlinkOrSkip(artOf(id), File(root, "elsewhere.png").apply { writeText("x") })) {
                    assertEquals("", TrackDownloader.resolveOfflineTarget(id).artworkPath)
                }

                // A symlink in place of the audio, a file of another size, a missing file: unavailable.
                val real = File(root, "real.flac").apply { writeBytes(ByteArray(10)) }
                audio.delete()
                if (symlinkOrSkip(audio, real)) {
                    expectError(MyGoError.UNAVAILABLE) { TrackDownloader.resolveOfflineTarget(id) }
                    audio.delete()
                }
                audio.writeBytes(ByteArray(11))
                expectError(MyGoError.UNAVAILABLE) { TrackDownloader.resolveOfflineTarget(id) }
                audio.delete()
                expectError(MyGoError.UNAVAILABLE) { TrackDownloader.resolveOfflineTarget(id) }
                expectError(MyGoError.UNAVAILABLE) { TrackDownloader.resolvePlayableOffline(id) }

                // Unknown ids, and downloads that never completed, have nothing to play.
                expectError(MyGoError.UNAVAILABLE) { TrackDownloader.resolvePlayableOffline("no-such-download") }
                val failed = failedDownload("off-failed")
                expectError(MyGoError.UNAVAILABLE) { TrackDownloader.resolveOfflineTarget(failed) }
            }
        }
    }

    @Test
    fun resolveOfflineCoverOutsideTheCacheIsDropped() {
        withOfflineRoot { root ->
            runBlocking {
                TrackDownloader.mediaRowQuerier = { 10L }
                val handle = FileHandle("media", "content://media/external_primary/audio/media/9", "", 10L, "audio/mpeg")
                val id = completedOffline("off-out", handle, coverAt = { File(root, "stray/$it.art") })
                val t = TrackDownloader.resolveOfflineTarget(id)
                assertEquals("media", t.kind)
                assertEquals("audio/mpeg", t.mimeType)
                assertEquals("", t.artworkPath)
            }
        }
    }

    @Test
    fun resolveOfflineMediaChecksTheRowStillMatches() {
        withOfflineRoot { _ ->
            runBlocking {
                var answer: () -> Long? = { 10L }
                TrackDownloader.mediaRowQuerier = { answer() }
                val handle = FileHandle("media", "content://media/external_primary/audio/media/5", "", 10L, "audio/flac")
                val id = completedOffline("off-media", handle)
                val t = TrackDownloader.resolveOfflineTarget(id)
                assertEquals(handle.uriOrPath, t.location)
                assertEquals(artOf(id).canonicalPath, t.artworkPath)
                answer = { -1L } // a provider that doesn't say the size
                TrackDownloader.resolveOfflineTarget(id)
                answer = { 11L }
                expectError(MyGoError.UNAVAILABLE) { TrackDownloader.resolveOfflineTarget(id) }
                answer = { null }
                expectError(MyGoError.UNAVAILABLE) { TrackDownloader.resolveOfflineTarget(id) }
                answer = { throw SecurityException("not the owner any more") }
                expectError(MyGoError.UNAVAILABLE) { TrackDownloader.resolveOfflineTarget(id) }
            }
        }
    }

    @Test
    fun resolveOfflineTreeHoldsAFolderReferenceOnlyWhileVerified() = runBlocking {
        val tree = "content://com.android.externalstorage.documents/tree/primary%3AMusic"
        val prefs = FakePrefs().apply { values["treeUri"] = tree }
        TrackDownloader.resetForTest()
        TrackDownloader.testPrefs = prefs
        val released = Collections.synchronizedList(ArrayList<String>())
        TrackDownloader.grantReleaser = { released += it }
        var readGrant = true
        TrackDownloader.treeReadGrantChecker = { readGrant && it == tree }
        val queries = AtomicInteger()
        var doc: () -> DownloadFileDeleter.DocInfo? = { DownloadFileDeleter.DocInfo("audio/flac", 10L) }
        TrackDownloader.treeDocQuerier = { queries.incrementAndGet(); doc() }
        val handle = FileHandle("tree", "$tree/document/primary%3AMusic%2Fa.flac", tree, 10L, "audio/flac")
        try {
            val id = completedDownload("off-tree", handle)

            // Verified: one reference held for the player, released when it moves on.
            val t = TrackDownloader.resolveOfflineTarget(id)
            assertEquals("tree", t.kind)
            assertEquals(handle.uriOrPath, t.location)
            assertEquals(tree, t.treeUri)
            assertEquals("audio/flac", t.mimeType)
            assertEquals(1, TrackDownloader.treeRefsForTest(tree))
            TrackDownloader.releaseTreeRef(tree)
            assertEquals(0, TrackDownloader.treeRefsForTest(tree))

            // Any failed verification lets the reference go before throwing.
            doc = { DownloadFileDeleter.DocInfo("audio/flac", 11L) }
            expectError(MyGoError.UNAVAILABLE) { TrackDownloader.resolveOfflineTarget(id) }
            assertEquals(0, TrackDownloader.treeRefsForTest(tree))
            doc = { DownloadFileDeleter.DocInfo(android.provider.DocumentsContract.Document.MIME_TYPE_DIR, -1L) }
            expectError(MyGoError.UNAVAILABLE) { TrackDownloader.resolveOfflineTarget(id) }
            assertEquals(0, TrackDownloader.treeRefsForTest(tree))
            doc = { null }
            expectError(MyGoError.UNAVAILABLE) { TrackDownloader.resolveOfflineTarget(id) }
            assertEquals(0, TrackDownloader.treeRefsForTest(tree))
            doc = { throw IOException("the provider did not answer") }
            expectError(MyGoError.UNAVAILABLE) { TrackDownloader.resolveOfflineTarget(id) }
            assertEquals(0, TrackDownloader.treeRefsForTest(tree))
            doc = { throw SecurityException("revoked") }
            expectError(MyGoError.SETUP) { TrackDownloader.resolveOfflineTarget(id) }
            assertEquals(0, TrackDownloader.treeRefsForTest(tree))

            // Without the persisted read grant: refused before the provider is asked, no reference.
            readGrant = false
            doc = { DownloadFileDeleter.DocInfo("audio/flac", 10L) }
            val before = queries.get()
            expectError(MyGoError.SETUP) { TrackDownloader.resolveOfflineTarget(id) }
            assertEquals(before, queries.get())
            assertEquals(0, TrackDownloader.treeRefsForTest(tree))

            // A folder reset while it plays keeps its grant until playback lets go.
            readGrant = true
            TrackDownloader.resolveOfflineTarget(id)
            TrackDownloader.resetDownloadDir()
            assertTrue(TrackDownloader.treeGrantPendingForTest(tree))
            assertTrue(released.isEmpty())
            TrackDownloader.releaseTreeRef(tree)
            assertEquals(listOf(tree), released.toList())
            assertEquals(0, TrackDownloader.treeRefsForTest(tree))
        } finally {
            TrackDownloader.resetForTest()
        }
    }
}

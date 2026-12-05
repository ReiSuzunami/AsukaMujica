package mygo_core

import mygo_core.runtime.AudioFormatSniffer
import mygo_core.runtime.AudioFormatSniffer.AudioFormat
import mygo_core.runtime.DownloadNaming
import mygo_core.runtime.TrackDownloader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** TrackDownloader: file names, folder labels and audio format sniffing. */
class DownloadNamingTest : DownloadTestSupport() {
    @After
    fun tearDown() = tearDownDownloads()

    // ---- DownloadNaming ----

    @Test
    fun sanitizeSegmentStripsSeparatorsForbiddenAndControlChars() {
        assertEquals("AC DC Live", DownloadNaming.sanitizeSegment("AC/DC: Live?*"))
        assertEquals("a b c d", DownloadNaming.sanitizeSegment("a\\b<c>|d"))
        assertEquals("quoted name", DownloadNaming.sanitizeSegment("\"quoted\" name"))
        assertEquals("a b c", DownloadNaming.sanitizeSegment("  a\tb\n\u0000c  "))
        assertEquals("hidden", DownloadNaming.sanitizeSegment("..hidden.."))
        assertEquals("", DownloadNaming.sanitizeSegment(" . .. / "))
        assertEquals("v1.2 mix", DownloadNaming.sanitizeSegment("v1.2 mix"))
        assertEquals("春日影 (MyGO!!!!! ver.)", DownloadNaming.sanitizeSegment("春日影 (MyGO!!!!! ver.)"))
    }

    @Test
    fun sanitizeSegmentCapsCharsAndUtf8BytesWithoutSplittingSurrogates() {
        assertEquals(120, DownloadNaming.sanitizeSegment("a".repeat(300)).length)
        val cjk = DownloadNaming.sanitizeSegment("音".repeat(100))
        assertTrue(cjk.toByteArray(Charsets.UTF_8).size <= DownloadNaming.MAX_BASE_BYTES)
        assertEquals(66, cjk.length)
        val emoji = DownloadNaming.sanitizeSegment("a" + "🎵".repeat(80))
        assertTrue(emoji.toByteArray(Charsets.UTF_8).size <= DownloadNaming.MAX_BASE_BYTES)
        assertFalse(Character.isHighSurrogate(emoji.last()))
        assertEquals(emoji, String(emoji.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        // A cut never leaves a trailing dot or space.
        val cut = DownloadNaming.sanitizeSegment("a".repeat(119) + ". tail")
        assertEquals("a".repeat(119), cut)
    }

    @Test
    fun baseNameFallsBackFromArtistTitleToIdToTrack() {
        assertEquals("MyGO!!!!! - 春日影", DownloadNaming.baseName("MyGO!!!!!", "春日影", "id"))
        assertEquals("Title", DownloadNaming.baseName("  ", "Title", "id"))
        assertEquals("id 1", DownloadNaming.baseName("Artist", "", "id/1"))
        assertEquals("track", DownloadNaming.baseName("", "", ""))
        assertEquals("track", DownloadNaming.baseName("", "...", "///"))
        assertEquals("AC DC - Back In Black", DownloadNaming.baseName("AC/DC", "Back In Black", "x"))
        assertTrue(DownloadNaming.baseName("a".repeat(100), "b".repeat(100), "x").length <= 120)
    }

    @Test
    fun deduplicateFileNameIsCaseInsensitive() {
        assertEquals("A - B.flac", DownloadNaming.deduplicateFileName("A - B", "flac", emptySet()))
        assertEquals("A - B (1).flac", DownloadNaming.deduplicateFileName("A - B", "flac", setOf("a - b.flac")))
        assertEquals(
            "A - B (2).flac",
            DownloadNaming.deduplicateFileName("A - B", "flac", setOf("a - b.flac", "a - b (1).flac", "a - b.mp3")),
        )
        // Another extension is no clash.
        assertEquals("A - B.mp3", DownloadNaming.deduplicateFileName("A - B", "mp3", setOf("a - b.flac")))
        assertEquals("x (1)", DownloadNaming.deduplicateFileName("x", "", setOf("x")))
    }

    @Test
    fun formatTreeUriLabelDecodesVolumesAndPaths() {
        val p = "content://com.android.externalstorage.documents/tree/"
        assertEquals("Music/MySongs", DownloadNaming.formatTreeUriLabel("${p}primary%3AMusic%2FMySongs"))
        assertEquals("Internal Storage", DownloadNaming.formatTreeUriLabel("${p}primary%3A"))
        assertEquals("1234-5678/Music/HiRes", DownloadNaming.formatTreeUriLabel("${p}1234-5678%3AMusic%2FHiRes"))
        assertEquals("1234-5678", DownloadNaming.formatTreeUriLabel("${p}1234-5678%3A"))
        assertEquals(
            "Music/音乐/バンドリ",
            DownloadNaming.formatTreeUriLabel(
                "${p}primary%3AMusic%2F%E9%9F%B3%E4%B9%90%2F%E3%83%90%E3%83%B3%E3%83%89%E3%83%AA",
            ),
        )
        // A document URI under the tree, '+' kept literally, a malformed escape kept.
        assertEquals(
            "Music/A+B",
            DownloadNaming.formatTreeUriLabel("${p}primary%3AMusic%2FA%2BB/document/primary%3AMusic%2FA%2BB%2Fx"),
        )
        assertEquals("Music/a+b 100%", DownloadNaming.formatTreeUriLabel("${p}primary%3AMusic%2Fa+b%20100%"))
        assertEquals(
            "Download/Songs",
            DownloadNaming.formatTreeUriLabel(
                "content://com.android.providers.downloads.documents/tree/raw%3A%2Fstorage%2Femulated%2F0%2FDownload%2FSongs",
            ),
        )
        assertEquals("Selected folder", DownloadNaming.formatTreeUriLabel("${p}"))
    }

    // ---- AudioFormatSniffer ----

    @Test
    fun snifferPrefersMagicBytes() {
        assertEquals(AudioFormat("flac", "audio/flac"), sniff(ascii("fLaC", 8), type = "mp3", ct = "audio/mpeg"))
        assertEquals(AudioFormat("mp3", "audio/mpeg"), sniff(ascii("ID3", 8), type = "flac"))
        assertEquals(AudioFormat("mp3", "audio/mpeg"), sniff(bytes(0xFF, 0xFB, 0x90, 0x64), type = "flac"))
        assertEquals(AudioFormat("mp3", "audio/mpeg"), sniff(bytes(0xFF, 0xF3, 0x90, 0x64)))
        assertEquals(AudioFormat("aac", "audio/aac"), sniff(bytes(0xFF, 0xF1, 0x50, 0x80)))
        assertEquals(AudioFormat("m4a", "audio/mp4"), sniff(bytes(0, 0, 0, 0x20) + ascii("ftypM4A ", 4), type = "mp3"))
        assertEquals(AudioFormat("ogg", "audio/ogg"), sniff(ascii("OggS", 8)))
        assertEquals(AudioFormat("wav", "audio/wav"), sniff(ascii("RIFF") + bytes(1, 2, 3, 4) + ascii("WAVEfmt ")))
        assertEquals(AudioFormat("webm", "audio/webm"), sniff(bytes(0x1A, 0x45, 0xDF, 0xA3, 0x9F)))
        // RIFF without WAVE (an AVI) is not a WAV; headLen bounds what is looked at.
        assertEquals(AudioFormat("mp3", "audio/mpeg"), sniff(ascii("RIFF") + bytes(1, 2, 3, 4) + ascii("AVI ")))
        assertEquals(
            AudioFormat("mp3", "audio/mpeg"),
            AudioFormatSniffer.detect("", "", "", ascii("fLaC"), 3),
        )
    }

    @Test
    fun snifferFallsBackToStreamTypeContentTypeUrlThenMp3() {
        val unknown = ascii("????", 4)
        assertEquals("flac", sniff(unknown, type = "FLAC").ext)
        assertEquals("m4a", sniff(unknown, type = "aac").ext)
        assertEquals("m4a", sniff(unknown, type = "mp4").ext)
        assertEquals("ogg", sniff(unknown, type = "opus").ext)
        assertEquals("wav", sniff(unknown, type = "wav").ext)
        assertEquals("webm", sniff(unknown, type = "webm").ext)
        assertEquals("flac", sniff(unknown, ct = "audio/x-flac; charset=binary").ext)
        assertEquals("m4a", sniff(unknown, ct = "audio/mp4").ext)
        assertEquals("ogg", sniff(unknown, ct = "application/ogg").ext)
        assertEquals("wav", sniff(unknown, ct = "audio/x-wav").ext)
        assertEquals("flac", sniff(unknown, ct = "application/octet-stream", url = "https://cdn.example/a/b.flac?sig=1").ext)
        assertEquals("m4a", sniff(unknown, url = "https://cdn.example/x.m4a").ext)
        assertEquals("ogg", sniff(unknown, url = "https://cdn.example/x.opus#t=1").ext)
        assertEquals(AudioFormat("mp3", "audio/mpeg"), sniff(unknown, type = "hq", ct = "application/octet-stream", url = "https://cdn.example/stream"))
        assertEquals(AudioFormat("mp3", "audio/mpeg"), sniff(ByteArray(0)))
        // Precedence: stream.type over Content-Type over the URL.
        assertEquals("flac", sniff(unknown, type = "flac", ct = "audio/mpeg", url = "https://x.example/a.ogg").ext)
        assertEquals("ogg", sniff(unknown, ct = "audio/ogg", url = "https://x.example/a.flac").ext)
    }
}

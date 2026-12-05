package mygo_core

import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import mygo_core.runtime.AudioFormatSniffer.AudioFormat
import mygo_core.runtime.DownloadHttpPipeline
import mygo_core.runtime.HeadersStay
import mygo_core.runtime.TrackDownloader
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** TrackDownloader: the HTTP pipeline (Range chunks, caps, cancellation) against a local server. */
class DownloadHttpPipelineTest : DownloadTestSupport() {
    @After
    fun tearDown() = tearDownDownloads()

    // ---- downloadStreamToSink against a local server ----

    @Test
    fun downloadsAndSniffsFlacWithoutExtensionOrAudioContentType() {
        val body = audio("fLaC", 300_000)
        val server = serve { ex -> ex.send(200, body, "application/octet-stream") }
        val sink = Sink()
        val progress = Collections.synchronizedList(ArrayList<Long>())
        val r = DownloadHttpPipeline.downloadStreamToSink(
            client = HeadersStay.client,
            url = server.url("/stream/abc?token=1"),
            headers = emptyMap(),
            requestChunkBytes = 0L,
            streamType = "",
            sinkOpener = sink.opener,
            onProgress = { read, _ -> progress += read },
        )
        assertEquals(AudioFormat("flac", "audio/flac"), r.format)
        assertEquals(AudioFormat("flac", "audio/flac"), sink.format)
        assertEquals(body.size.toLong(), sink.announcedTotal)
        assertArrayEquals(body, sink.out.toByteArray())
        assertEquals(body.size.toLong(), r.bytesRead)
        assertEquals(body.size.toLong(), r.totalBytes)
        assertEquals("application/octet-stream", r.contentType)
        assertTrue(sink.closed)
        assertEquals(body.size.toLong(), progress.last())
        assertEquals(progress.sorted(), progress)
    }

    @Test
    fun crossSiteRedirectStripsCredentialsButKeepsReferer() {
        val seen = Collections.synchronizedList(ArrayList<Map<String, String?>>())
        val body = audio("ID3", 10_000)
        fun record(ex: HttpExchange) {
            seen += mapOf(
                "path" to ex.path,
                "cookie" to ex.requestHeader("Cookie"),
                "authorization" to ex.requestHeader("Authorization"),
                "referer" to ex.requestHeader("Referer"),
                "ua" to ex.requestHeader("User-Agent"),
            )
        }
        val cdn = serve { ex ->
            record(ex)
            ex.send(200, body, "audio/mpeg")
        }
        val origin = serve { ex ->
            record(ex)
            ex.responseHeaders["Location"] = cdn.url("/file")
            ex.sendResponseHeaders(302, -1)
        }
        val sink = Sink()
        val r = DownloadHttpPipeline.downloadStreamToSink(
            client = HeadersStay.client,
            url = origin.url("/song"),
            headers = mapOf(
                "Cookie" to "MUSIC_U=secret",
                "Authorization" to "Bearer t0ken",
                "Referer" to "https://music.example.com/",
                "User-Agent" to "mygo-test",
            ),
            requestChunkBytes = 0L,
            streamType = "",
            sinkOpener = sink.opener,
        )
        assertArrayEquals(body, sink.out.toByteArray())
        assertEquals("mp3", r.format.ext)
        assertTrue(r.finalUrl.endsWith("/file"))
        assertEquals(2, seen.size)
        val first = seen[0]
        assertEquals("/song", first["path"])
        assertEquals("MUSIC_U=secret", first["cookie"])
        assertEquals("Bearer t0ken", first["authorization"])
        val second = seen[1]
        assertEquals("/file", second["path"])
        assertNull(second["cookie"])
        assertNull(second["authorization"])
        assertEquals("https://music.example.com/", second["referer"])
        assertEquals("mygo-test", second["ua"])
    }

    @Test
    fun chunkedRangeDownloadReassemblesPartialContent() {
        val body = audio("fLaC", 100_000)
        val ranges = Collections.synchronizedList(ArrayList<String>())
        val server = rangeServer(body, ranges) { true }
        val sink = Sink()
        val r = DownloadHttpPipeline.downloadStreamToSink(
            client = HeadersStay.client,
            url = server.url("/s"),
            headers = mapOf("Range" to "bytes=500-"), // the plugin's own Range never reaches the server
            requestChunkBytes = 16_384L,
            streamType = "",
            sinkOpener = sink.opener,
        )
        assertArrayEquals(body, sink.out.toByteArray())
        assertEquals(body.size.toLong(), r.totalBytes)
        assertEquals("flac", r.format.ext)
        val expected = (0 until body.size step 16_384).map { "bytes=$it-${minOf(it + 16_384, body.size) - 1}" }
        assertEquals(expected, ranges)
    }

    @Test
    fun chunkedRangeFallsBackWhenServerIgnoresRange() {
        val body = audio("fLaC", 70_000)
        val ranges = Collections.synchronizedList(ArrayList<String>())
        val server = rangeServer(body, ranges) { false }
        val sink = Sink()
        val r = DownloadHttpPipeline.downloadStreamToSink(
            client = HeadersStay.client,
            url = server.url("/s"),
            headers = emptyMap(),
            requestChunkBytes = 16_384L,
            streamType = "",
            sinkOpener = sink.opener,
        )
        assertArrayEquals(body, sink.out.toByteArray())
        assertEquals(body.size.toLong(), r.bytesRead)
        assertEquals(1, ranges.size)

        assertEquals(0, sink.discards)
    }

    @Test
    fun a200OnALaterChunkRestartsFromByteZeroWithoutSplicingThePrefix() {
        val body = audio("fLaC", 70_000)
        // Ranges honoured at first, then a 200 (the whole body) on chunk 3.
        val mid = Collections.synchronizedList(ArrayList<String>())
        val flaky = rangeServer(body, mid) { it <= 2 }
        val sink = Sink()
        val progress = Collections.synchronizedList(ArrayList<Long>())
        val r = DownloadHttpPipeline.downloadStreamToSink(
            client = HeadersStay.client,
            url = flaky.url("/s"),
            headers = emptyMap(),
            requestChunkBytes = 16_384L,
            streamType = "",
            sinkOpener = sink.opener,
            discardSink = sink.discard,
            onProgress = { read, _ -> progress += read },
        )
        assertArrayEquals(body, sink.out.toByteArray())
        assertEquals(body.size.toLong(), r.bytesRead)
        assertEquals(listOf("bytes=0-16383", "bytes=16384-32767", "bytes=32768-49151"), mid)
        assertEquals(1, sink.discards)
        assertEquals(2, sink.opens)
        assertTrue(sink.closed)
        assertTrue(progress.contains(0L))

        // A 200 on chunk 2 as well (the restart is the whole body, read once).
        val ranges2 = Collections.synchronizedList(ArrayList<String>())
        val flaky2 = rangeServer(body, ranges2) { it <= 1 }
        val sink2 = Sink()
        DownloadHttpPipeline.downloadStreamToSink(
            HeadersStay.client, flaky2.url("/s"), emptyMap(), 16_384L, "",
            sinkOpener = sink2.opener, discardSink = sink2.discard,
        )
        assertArrayEquals(body, sink2.out.toByteArray())
        assertEquals(2, ranges2.size)
    }

    @Test
    fun truncated206ChunkFailsInsteadOfPublishingAPrefix() {
        val body = audio("fLaC", 300)
        // Content-Range promises 100 bytes; the response carries 40.
        val server = scriptedRangeServer { _, start, _ -> "bytes $start-${start + 99}/300" to body.copyOfRange(start.toInt(), start.toInt() + 40) }
        val sink = Sink()
        expectIo("truncated 206 chunk") {
            DownloadHttpPipeline.downloadStreamToSink(HeadersStay.client, server.url("/s"), emptyMap(), 100L, "", sinkOpener = sink.opener)
        }
        assertTrue(sink.closed)
        assertTrue(sink.out.size() <= 40)
    }

    @Test
    fun mismatchedMalformedOrChangingContentRangeFails() {
        val body = audio("fLaC", 300)
        fun run(server: MiniHttpServer, part: String) {
            val sink = Sink()
            expectIo(part) {
                DownloadHttpPipeline.downloadStreamToSink(HeadersStay.client, server.url("/s"), emptyMap(), 100L, "", sinkOpener = sink.opener)
            }
            assertTrue(sink.out.size() <= 100)
        }
        // A chunk that does not start where the last one ended.
        run(
            scriptedRangeServer { i, start, end ->
                val s = if (i == 2) start + 5 else start
                "bytes $s-${s + (end - start)}/300" to body.copyOfRange(s.toInt(), (s + end - start + 1).toInt())
            },
            "Content-Range starts at 105",
        )
        // A total that changes mid-download.
        run(
            scriptedRangeServer { i, start, end ->
                "bytes $start-$end/${if (i == 2) 299 else 300}" to body.copyOfRange(start.toInt(), end.toInt() + 1)
            },
            "total changed",
        )
        // No / garbled / inverted / beyond-total Content-Range on a 206.
        run(scriptedRangeServer { _, start, end -> null to body.copyOfRange(start.toInt(), end.toInt() + 1) }, "malformed")
        run(scriptedRangeServer { _, start, end -> "items $start-$end/300" to body.copyOfRange(start.toInt(), end.toInt() + 1) }, "malformed")
        run(
            scriptedRangeServer { i, start, end ->
                (if (i == 2) "bytes $start-${start - 1}/300" else "bytes $start-$end/300") to body.copyOfRange(start.toInt(), end.toInt() + 1)
            },
            "malformed",
        )
        run(scriptedRangeServer { _, start, end -> "bytes $start-$end/50" to body.copyOfRange(start.toInt(), end.toInt() + 1) }, "malformed")
    }

    @Test
    fun unknownTotalKeepsReadingPastAShortChunkUntil416() {
        val body = audio("fLaC", 250)
        val ranges = Collections.synchronizedList(ArrayList<String>())
        val n = AtomicInteger()
        val server = serve { ex ->
            val spec = ex.requestHeader("Range")!!.removePrefix("bytes=")
            ranges += spec
            val start = spec.substringBefore('-').toInt()
            if (start >= body.size) {
                ex.sendResponseHeaders(416, -1)
                return@serve
            }
            // Chunk 2 is short (60 of the 100 asked) though more follows.
            val asked = spec.substringAfter('-').toInt()
            val end = minOf(if (n.incrementAndGet() == 2) start + 59 else asked, body.size - 1)
            ex.responseHeaders["Content-Range"] = "bytes $start-$end/*"
            ex.send(206, body.copyOfRange(start, end + 1), "audio/flac")
        }
        val sink = Sink()
        val r = DownloadHttpPipeline.downloadStreamToSink(HeadersStay.client, server.url("/s"), emptyMap(), 100L, "", sinkOpener = sink.opener)
        assertArrayEquals(body, sink.out.toByteArray())
        assertEquals(-1L, r.totalBytes)
        assertEquals(listOf("0-99", "100-199", "160-259", "250-349"), ranges)
    }

    @Test
    fun chunkEndsAreBoundedByTheCapWithoutOverflow() {
        val body = audio("fLaC", 300)
        val ranges = Collections.synchronizedList(ArrayList<String>())
        val server = rangeServer(body, ranges) { true }
        val sink = Sink()
        expectError(MyGoError.UNSUPPORTED) {
            DownloadHttpPipeline.downloadStreamToSink(
                HeadersStay.client, server.url("/s"), emptyMap(), Long.MAX_VALUE, "", maxBytes = 200L, sinkOpener = sink.opener,
            )
        }
        // The first Range asks for no more than the cap allows (Long.MAX_VALUE chunk never overflows).
        assertEquals("bytes=0-199", ranges.first())
        assertTrue(sink.out.size() <= 200)
    }

    @Test
    fun aFailingCloseFailsTheDownload() {
        val body = audio("ID3", 10_000)
        val server = serve { ex -> ex.send(200, body, "audio/mpeg") }
        val sink = Sink(failClose = true)
        expectIo("disk full on close") {
            DownloadHttpPipeline.downloadStreamToSink(HeadersStay.client, server.url("/a"), emptyMap(), 0L, "", sinkOpener = sink.opener)
        }
        assertTrue(sink.closed)
    }

    @Test
    fun adaptiveStreamsAreRejectedAsUnsupported() {
        val requests = AtomicInteger()
        val server = serve { ex ->
            requests.incrementAndGet()
            ex.send(200, ascii("#EXTM3U\n#EXT-X-VERSION:3\n"), "application/vnd.apple.mpegurl")
        }
        val sink = Sink()
        expectError(MyGoError.UNSUPPORTED) {
            DownloadHttpPipeline.downloadStreamToSink(HeadersStay.client, server.url("/live/index.m3u8"), emptyMap(), 0L, "", sinkOpener = sink.opener)
        }
        assertEquals(0, requests.get())
        expectError(MyGoError.UNSUPPORTED) {
            DownloadHttpPipeline.downloadStreamToSink(HeadersStay.client, server.url("/x"), emptyMap(), 0L, "dash", sinkOpener = sink.opener)
        }
        // Only the response says HLS.
        expectError(MyGoError.UNSUPPORTED) {
            DownloadHttpPipeline.downloadStreamToSink(HeadersStay.client, server.url("/playlist"), emptyMap(), 0L, "", sinkOpener = sink.opener)
        }
        assertNull(sink.format)
        assertEquals(0, sink.out.size())
        // Not http(s) at all.
        expectError(MyGoError.UNSUPPORTED) {
            DownloadHttpPipeline.downloadStreamToSink(HeadersStay.client, "file:///sdcard/a.flac", emptyMap(), 0L, "", sinkOpener = sink.opener)
        }
    }

    @Test
    fun oversizedStreamsAbortWithoutWritingPastTheCap() {
        val body = audio("fLaC", 120_000)
        // A declared length over the cap: refused before anything is opened.
        val declared = serve { ex -> ex.send(200, body, "audio/flac") }
        val sink = Sink()
        expectError(MyGoError.UNSUPPORTED) {
            DownloadHttpPipeline.downloadStreamToSink(
                HeadersStay.client, declared.url("/a"), emptyMap(), 0L, "", maxBytes = 50_000L, sinkOpener = sink.opener,
            )
        }
        assertNull(sink.format)
        // An undeclared (chunked) length: stopped at the cap.
        val undeclared = serve { ex -> ex.send(200, body, "audio/flac", chunked = true) }
        val sink2 = Sink()
        expectError(MyGoError.UNSUPPORTED) {
            DownloadHttpPipeline.downloadStreamToSink(
                HeadersStay.client, undeclared.url("/a"), emptyMap(), 0L, "", maxBytes = 50_000L, sinkOpener = sink2.opener,
            )
        }
        assertEquals("flac", sink2.format?.ext)
        assertTrue(sink2.out.size() <= 50_000)
        assertTrue(sink2.closed)
        // The same body under a cap it fits.
        val sink3 = Sink()
        DownloadHttpPipeline.downloadStreamToSink(
            HeadersStay.client, undeclared.url("/a"), emptyMap(), 0L, "", maxBytes = 120_000L, sinkOpener = sink3.opener,
        )
        assertArrayEquals(body, sink3.out.toByteArray())
    }

    @Test
    fun cancellationStopsTheDownloadAndClosesTheSink() {
        val body = audio("OggS", 400_000)
        val server = serve { ex -> ex.send(200, body, "audio/ogg") }
        val sink = Sink()
        val checks = AtomicInteger()
        try {
            DownloadHttpPipeline.downloadStreamToSink(
                HeadersStay.client, server.url("/a"), emptyMap(), 0L, "",
                sinkOpener = sink.opener,
                checkCancelled = { if (checks.incrementAndGet() > 4) throw CancellationException("cancelled") },
            )
            fail("expected cancellation")
        } catch (e: CancellationException) {
            // expected
        }
        assertTrue(sink.closed)
        assertTrue(sink.out.size() < body.size)
    }

    @Test
    fun httpFailuresAreCodedAndNeverOpenTheSink() {
        val server = serve { ex -> ex.send(403, ascii("forbidden")) }
        val sink = Sink()
        expectError(MyGoError.UNAVAILABLE) {
            DownloadHttpPipeline.downloadStreamToSink(HeadersStay.client, server.url("/a"), emptyMap(), 0L, "", sinkOpener = sink.opener)
        }
        val empty = serve { ex -> ex.send(200, ByteArray(0), "audio/mpeg") }
        expectError(MyGoError.UNAVAILABLE) {
            DownloadHttpPipeline.downloadStreamToSink(HeadersStay.client, empty.url("/a"), emptyMap(), 0L, "", sinkOpener = sink.opener)
        }
        assertNull(sink.format)
    }
}

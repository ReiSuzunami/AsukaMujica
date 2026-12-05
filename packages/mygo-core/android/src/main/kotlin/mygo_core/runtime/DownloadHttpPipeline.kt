package mygo_core.runtime

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import mygo_core.MyGoError
import mygo_core.player.StreamDataSources
import mygo_core.runtime.TrackDownloader.MAX_BYTES
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Response

/** A download's HTTP pipeline (JVM-testable): Range reads, size caps and format sniffing into a sink. */
internal object DownloadHttpPipeline {
    class DownloadResult(
        val bytesRead: Long,
        /** The body's length when the server said it, else -1. */
        val totalBytes: Long,
        val format: AudioFormatSniffer.AudioFormat,
        val contentType: String,
        val finalUrl: String,
    )

    fun adaptiveError() =
        BridgeCoordinator.bridgeError(MyGoError.UNSUPPORTED, "Adaptive streams (HLS/DASH) cannot be downloaded directly")

    private fun tooLarge(maxBytes: Long) = BridgeCoordinator.bridgeError(
        MyGoError.UNSUPPORTED,
        "the stream is larger than ${maxBytes / (1024L * 1024L)} MiB",
    )


    private fun closeQuietly(c: Closeable) {
        try {
            c.close()
        } catch (_: IOException) {
        }
    }

    /**
     * Downloads url (with headers, through client: [HeadersStay.client]'s
     * redirect policy) into the stream sinkOpener opens once the format is
     * known: the first bytes ([AudioFormatSniffer.HEAD_BYTES]) are sniffed
     * with streamType, the response Content-Type and the final URL before
     * anything is written. requestChunkBytes > 0 reads the body in Range
     * requests of that size, each 206 checked against its Content-Range
     * (start, length, total) and read to its last byte; a server that ignores
     * Range on the first request is read in one, one that drops it later is
     * restarted once from byte 0 (the sink so far closed and discardSink
     * called, then a fresh one opened). More than maxBytes fails before
     * writing past it; HLS/DASH fails with unsupported; checkCancelled runs
     * before every read. The sink is closed either way, and a failed final
     * flush/close fails the download; deleting a partial file is the caller's.
     */
    internal fun downloadStreamToSink(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        requestChunkBytes: Long,
        streamType: String,
        maxBytes: Long = MAX_BYTES,
        sinkOpener: (AudioFormatSniffer.AudioFormat, Long) -> OutputStream,
        discardSink: () -> Unit = {},
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> },
        checkCancelled: () -> Unit = {},
        registerCanceller: ((() -> Unit) -> Unit)? = null,
    ): DownloadResult {
        val httpUrl = url.trim().toHttpUrlOrNull()
            ?: throw BridgeCoordinator.bridgeError(MyGoError.UNSUPPORTED, "only http(s) streams can be downloaded")
        if (StreamDataSources.adaptiveMimeType(streamType, "", httpUrl.toString()) != null) throw adaptiveError()
        checkCancelled()
        val body = RangeBody(client, httpUrl, headers, requestChunkBytes, maxBytes)
        registerCanceller?.invoke { body.cancel() }
        var sink: OutputStream? = null
        try {
            body.open()
            if (StreamDataSources.adaptiveMimeType(streamType, body.contentType, httpUrl.toString(), body.finalUrl) != null) {
                throw adaptiveError()
            }
            var restarted = false
            while (true) {
                try {
                    if (body.total > maxBytes) throw tooLarge(maxBytes)
                    val head = ByteArray(AudioFormatSniffer.HEAD_BYTES)
                    var headLen = 0
                    while (headLen < head.size) {
                        checkCancelled()
                        val n = body.read(head, headLen, head.size - headLen)
                        if (n < 0) break
                        headLen += n
                    }
                    if (headLen == 0) throw BridgeCoordinator.bridgeError(MyGoError.UNAVAILABLE, "the stream is empty")
                    if (headLen > maxBytes) throw tooLarge(maxBytes)
                    val format = AudioFormatSniffer.detect(streamType, body.contentType, body.finalUrl, head, headLen)
                    checkCancelled()
                    val out = sinkOpener(format, body.total)
                    sink = out
                    out.write(head, 0, headLen)
                    var written = headLen.toLong()
                    onProgress(written, body.total)
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        checkCancelled()
                        val n = body.read(buf, 0, buf.size)
                        if (n < 0) break
                        if (n == 0) continue
                        if (written + n > maxBytes) throw tooLarge(maxBytes)
                        out.write(buf, 0, n)
                        written += n
                        onProgress(written, body.total)
                    }
                    if (body.total >= 0 && written < body.total) throw IOException("the stream ended early")
                    out.flush()
                    sink = null
                    out.close() // not swallowed: a file that failed to flush is never published
                    onProgress(written, maxOf(body.total, written))
                    return DownloadResult(written, body.total, format, body.contentType, body.finalUrl)
                } catch (restart: RangeBody.Restart) {
                    // Never splice the whole body onto the prefix: start over from byte 0, once.
                    if (restarted) throw IOException("the stream server dropped Range twice")
                    restarted = true
                    val old = sink
                    sink = null
                    if (old != null) {
                        closeQuietly(old)
                        discardSink()
                    }
                    onProgress(0L, body.total)
                }
            }
        } finally {
            sink?.let { closeQuietly(it) }
            body.close()
        }
    }

    /**
     * A body read in one GET, or (chunkBytes > 0) as consecutive Range GETs,
     * as ffmpeg's -request_size does. Every 206 must carry a well-formed
     * `Content-Range: bytes start-end/total|*` starting where the last one
     * ended, with a total that never changes, and deliver all of its bytes.
     * A 200 to the first Range request is the whole body; a 200 to a later
     * one restarts the body from byte 0 (read() throws [Restart] with the
     * whole body attached). Without a known total, the end is a 416.
     */
    private class RangeBody(
        private val client: OkHttpClient,
        private val url: HttpUrl,
        headers: Map<String, String>,
        private val chunkBytes: Long,
        private val maxBytes: Long,
    ) : Closeable {
        /** A 200 to a later Range request: the whole body is attached, read from byte 0. */
        class Restart : IOException("the stream server dropped Range; restarting from byte 0")

        // Ranges are the downloader's own.
        private val headers = headers.filterKeys { !it.equals("Range", ignoreCase = true) }
        private var knownTotal: Long? = null

        /** The body's length when the server said it, else -1. */
        val total: Long get() = knownTotal ?: -1L
        var contentType = ""
            private set
        var finalUrl = url.toString()
            private set

        @Volatile private var call: Call? = null
        @Volatile private var cancelled = false
        private var response: Response? = null
        private var input: InputStream? = null
        private var pos = 0L
        private var chunkRemaining = 0L
        private var passthrough = chunkBytes <= 0L
        private var ended = false
        private var first = true
        private var restarted = false

        fun cancel() {
            cancelled = true
            call?.cancel()
        }

        fun open() {
            if (passthrough) openWhole(null) else if (!openChunk()) ended = true
        }

        private fun execute(range: String?): Response {
            if (cancelled) throw IOException("Canceled")
            val h = if (range == null) headers else headers + ("Range" to range)
            val c = client.newCall(HeadersStay.get(url, h))
            call = c
            if (cancelled) c.cancel()
            val r = c.execute()
            if (first) {
                first = false
                contentType = r.header("Content-Type").orEmpty()
                finalUrl = r.request.url.toString()
            }
            return r
        }

        private fun httpFailure(code: Int) = BridgeCoordinator.bridgeError(
            if (code == 401 || code == 403 || code == 404 || code == 410) MyGoError.UNAVAILABLE else MyGoError.INTERNAL_ERROR,
            "the stream server answered HTTP $code",
        )

        private fun attach(r: Response) {
            response = r
            input = r.body.byteStream()
        }

        /** The whole body (a 200), from byte 0. */
        private fun openWhole(existing: Response?) {
            val r = existing ?: execute(null)
            if (r.code != 200) {
                r.close()
                throw httpFailure(r.code)
            }
            attach(r)
            val len = r.body.contentLength()
            knownTotal = if (len >= 0) len else null
            pos = 0L
            chunkRemaining = 0L
            passthrough = true
        }

        /** The next range from pos; false at the end (a 416) of a body of unknown length. */
        private fun openChunk(): Boolean {
            // Bounded before adding, so pos + chunkLen - 1 never overflows nor passes maxBytes
            // (at the cap with no known total, a 1-byte probe tells the end from too large).
            val remainingToCap = (maxBytes - pos).coerceAtLeast(1L)
            val remainingToTotal = knownTotal?.let { it - pos } ?: Long.MAX_VALUE
            val chunkLen = minOf(chunkBytes, remainingToCap, remainingToTotal)
            val end = pos + chunkLen - 1
            val r = execute("bytes=$pos-$end")
            when (r.code) {
                206 -> {
                    try {
                        acceptRange(r.header("Content-Range"))
                    } catch (t: Throwable) {
                        r.close()
                        throw t
                    }
                    attach(r)
                    return true
                }
                200 -> {
                    if (pos == 0L) {
                        // Range ignored from the start: this is the whole body, read in one.
                        openWhole(r)
                        return true
                    }
                    if (restarted) {
                        r.close()
                        throw IOException("the stream server dropped Range twice")
                    }
                    restarted = true
                    openWhole(r)
                    throw Restart()
                }
                416 -> {
                    r.close()
                    if (pos > 0 && knownTotal == null) return false
                    throw httpFailure(416)
                }
                else -> {
                    r.close()
                    throw httpFailure(r.code)
                }
            }
        }

        /** Checks a 206's Content-Range against pos and the known total; sets the chunk's length. */
        private fun acceptRange(header: String?) {
            val m = header?.trim()?.let { CONTENT_RANGE.matchEntire(it) }
                ?: throw IOException("malformed Content-Range")
            val start = m.groupValues[1].toLong()
            val end = m.groupValues[2].toLong()
            val total = m.groupValues[3].takeIf { it != "*" }?.toLong()
            if (start != pos) throw IOException("Content-Range starts at $start, not $pos")
            if (end < start) throw IOException("malformed Content-Range")
            if (total != null) {
                if (total <= 0L || end >= total) throw IOException("malformed Content-Range")
                if (total > maxBytes) throw tooLarge(maxBytes)
                val known = knownTotal
                if (known != null && known != total) throw IOException("Content-Range total changed mid-download")
                knownTotal = total
            }
            chunkRemaining = end - start + 1
        }

        fun read(buf: ByteArray, off: Int, len: Int): Int {
            while (true) {
                if (ended) return -1
                if (passthrough) {
                    val n = input?.read(buf, off, len) ?: -1
                    if (n < 0) {
                        ended = true
                        return -1
                    }
                    pos += n
                    return n
                }
                val known = knownTotal
                if (known != null && pos >= known) {
                    ended = true
                    return -1
                }
                val stream = input
                if (chunkRemaining <= 0L || stream == null) {
                    closeResponse()
                    // A 206 shorter than asked is no end when the total is unknown: the next probe tells (416).
                    if (!openChunk()) {
                        ended = true
                        return -1
                    }
                    continue
                }
                val n = stream.read(buf, off, minOf(len.toLong(), chunkRemaining).toInt())
                // Never publish a prefix: a 206 owes every byte its Content-Range announced.
                if (n < 0) throw IOException("truncated 206 chunk")
                pos += n
                chunkRemaining -= n
                return n
            }
        }

        private fun closeResponse() {
            response?.close()
            response = null
            input = null
        }

        override fun close() {
            closeResponse()
        }

        private companion object {
            val CONTENT_RANGE = Regex("""bytes\s+(\d{1,18})-(\d{1,18})/(\d{1,18}|\*)""", RegexOption.IGNORE_CASE)
        }
    }
}

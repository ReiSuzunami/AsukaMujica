package mygo_core

import android.content.SharedPreferences
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import mygo_core.runtime.AudioFormatSniffer
import mygo_core.runtime.AudioFormatSniffer.AudioFormat
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.DeleteOutcome
import mygo_core.runtime.DownloadHistoryCodec
import mygo_core.runtime.FileHandle
import mygo_core.runtime.TrackDownloader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail

/**
 * The TrackDownloader test classes' shared fixtures: a local HTTP server, sinks,
 * in-memory preferences, fake deleters and completed-download helpers. Gradle
 * runs every test class in one JVM against the TrackDownloader singleton, so
 * each subclass calls [tearDownDownloads] from its own @After.
 */
abstract class DownloadTestSupport {
    internal fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
    internal fun ascii(s: String, pad: Int = 0) = s.toByteArray(Charsets.US_ASCII) + ByteArray(pad)
    internal fun sniff(head: ByteArray, type: String = "", ct: String = "", url: String = "") =
        AudioFormatSniffer.detect(type, ct, url, head, head.size)

    /**
     * One request/response on a [MiniHttpServer] connection (the subset of
     * com.sun.net.httpserver.HttpExchange the tests use, which Android's unit
     * test classpath doesn't have): sendResponseHeaders(code, 0) is chunked,
     * -1 no body, otherwise that Content-Length.
     */
    internal class HttpExchange(val path: String, private val headers: Map<String, String>, private val socketOut: OutputStream) {
        val responseHeaders = LinkedHashMap<String, String>()
        private var chunked = false
        private var sent = false

        fun requestHeader(name: String): String? = headers[name.lowercase()]

        fun sendResponseHeaders(code: Int, length: Long) {
            val sb = StringBuilder("HTTP/1.1 $code X\r\n")
            for ((k, v) in responseHeaders) sb.append("$k: $v\r\n")
            when {
                length == 0L -> {
                    chunked = true
                    sb.append("Transfer-Encoding: chunked\r\n")
                }
                length < 0L -> sb.append("Content-Length: 0\r\n")
                else -> sb.append("Content-Length: $length\r\n")
            }
            sb.append("Connection: close\r\n\r\n")
            socketOut.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            sent = true
        }

        val responseBody: OutputStream = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len == 0) return
                if (chunked) socketOut.write("${Integer.toHexString(len)}\r\n".toByteArray(Charsets.ISO_8859_1))
                socketOut.write(b, off, len)
                if (chunked) socketOut.write("\r\n".toByteArray(Charsets.ISO_8859_1))
            }
            override fun close() {}
        }

        fun close() {
            if (!sent) sendResponseHeaders(500, -1)
            if (chunked) socketOut.write("0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            socketOut.flush()
        }
    }

    internal class MiniHttpServer(private val handler: (HttpExchange) -> Unit) {
        private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort

        init {
            Thread({
                while (!server.isClosed) {
                    val socket = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    Thread({ serve(socket) }, "mini-http-conn").apply { isDaemon = true }.start()
                }
            }, "mini-http").apply { isDaemon = true }.start()
        }

        private fun readLine(input: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return if (sb.isEmpty()) null else sb.toString()
                if (c == '\n'.code) return sb.toString().trimEnd('\r')
                sb.append(c.toChar())
            }
        }

        private fun serve(socket: Socket) {
            socket.use { s ->
                try {
                    val input = BufferedInputStream(s.getInputStream())
                    val requestLine = readLine(input) ?: return
                    val headers = HashMap<String, String>()
                    while (true) {
                        val line = readLine(input) ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                    }
                    val path = requestLine.split(' ').getOrElse(1) { "/" }.substringBefore('?')
                    val ex = HttpExchange(path, headers, s.getOutputStream())
                    try {
                        handler(ex)
                    } finally {
                        ex.close()
                    }
                } catch (_: Exception) {
                    // A client that hung up mid-body.
                }
            }
        }

        fun url(path: String) = "http://127.0.0.1:$port$path"

        fun stop() = server.close()
    }

    internal val servers = ArrayList<MiniHttpServer>()

    internal fun serve(handler: (HttpExchange) -> Unit): MiniHttpServer = MiniHttpServer(handler).also { servers += it }


    internal fun HttpExchange.send(code: Int, body: ByteArray, contentType: String? = null, chunked: Boolean = false) {
        contentType?.let { responseHeaders["Content-Type"] = it }
        sendResponseHeaders(code, if (chunked) 0L else if (body.isEmpty()) -1L else body.size.toLong())
        if (body.isNotEmpty()) responseBody.use { it.write(body) }
    }

    internal fun audio(magic: String, size: Int): ByteArray =
        ascii(magic) + Random(42).nextBytes(size - magic.length)

    internal class Sink(private val failClose: Boolean = false) {
        var format: AudioFormat? = null
        var announcedTotal = Long.MIN_VALUE
        val out = ByteArrayOutputStream()
        var closed = false
        var opens = 0
        var discards = 0
        val stream: OutputStream = object : OutputStream() {
            override fun write(b: Int) = out.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun close() {
                closed = true
                if (failClose) throw IOException("disk full on close")
            }
        }
        val opener: (AudioFormat, Long) -> OutputStream = { f, total ->
            opens++
            format = f
            announcedTotal = total
            closed = false
            stream
        }

        /** The production discard deletes the partial file; here the bytes so far are dropped. */
        val discard: () -> Unit = {
            discards++
            out.reset()
        }
    }

    internal fun expectError(error: MyGoError, block: () -> Unit) {
        try {
            block()
            fail("expected $error")
        } catch (e: MyGoException) {
            assertEquals(error, e.error)
        }
    }

    /** A server answering Range with 206 slices of body; honourRange(n) decides per request (n from 1). */
    internal fun rangeServer(body: ByteArray, ranges: MutableList<String>, honourRange: (Int) -> Boolean): MiniHttpServer {
        val n = AtomicInteger()
        return serve { ex ->
            val range = ex.requestHeader("Range")
            ranges += range ?: "none"
            if (range == null || !honourRange(n.incrementAndGet())) {
                ex.send(200, body, "audio/flac")
                return@serve
            }
            val spec = range.removePrefix("bytes=")
            val start = spec.substringBefore('-').toInt()
            if (start >= body.size) {
                ex.responseHeaders["Content-Range"] = "bytes */${body.size}"
                ex.sendResponseHeaders(416, -1)
                return@serve
            }
            val end = minOf(spec.substringAfter('-').toInt(), body.size - 1)
            ex.responseHeaders["Content-Range"] = "bytes $start-$end/${body.size}"
            ex.send(206, body.copyOfRange(start, end + 1), "audio/flac")
        }
    }

    /** A server answering every Range with respond(start, end) (Content-Range value, body). */
    internal fun scriptedRangeServer(respond: (Int, Long, Long) -> Pair<String?, ByteArray>): MiniHttpServer {
        val n = AtomicInteger()
        return serve { ex ->
            val spec = ex.requestHeader("Range")!!.removePrefix("bytes=")
            val (contentRange, bytes) = respond(n.incrementAndGet(), spec.substringBefore('-').toLong(), spec.substringAfter('-').toLong())
            contentRange?.let { ex.responseHeaders["Content-Range"] = it }
            ex.send(206, bytes, "audio/flac")
        }
    }

    internal fun expectIo(messagePart: String, block: () -> Unit) {
        try {
            block()
            fail("expected an IOException with '$messagePart'")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains(messagePart))
        }
    }

    internal val origDownloadImpl = TrackDownloader.downloadImpl

    internal fun statusOf(id: String) = TrackDownloader.listDownloads().first { it.id == id }.status

    internal suspend fun awaitStatus(id: String, status: String) {
        withTimeout(5_000) { while (statusOf(id) != status) delay(5) }
    }

    internal val mediaHandle = FileHandle("media", "content://media/external_primary/audio/media/42")

    internal suspend fun completedDownload(trackId: String, handle: FileHandle?): String {
        TrackDownloader.downloadImpl = { _, _, _, _ ->
            TrackDownloader.Completed("$trackId.flac", "Music/AsukaMujica/$trackId.flac", 10L, 10L, handle)
        }
        val id = TrackDownloader.enqueue(QueueTrack(pluginId = "dl-del", trackId = trackId), "hq").data
        awaitStatus(id, TrackDownloader.COMPLETED)
        return id
    }

    internal suspend fun failedDownload(trackId: String): String {
        TrackDownloader.downloadImpl = { _, _, _, _ -> throw IOException("the stream server answered HTTP 500") }
        val id = TrackDownloader.enqueue(QueueTrack(pluginId = "dl-del", trackId = trackId), "hq").data
        awaitStatus(id, TrackDownloader.FAILED)
        return id
    }

    internal fun has(id: String) = TrackDownloader.listDownloads().any { it.id == id }

    /** A fileDeleter that records every handle and answers outcome. */
    internal class RecordingDeleter(var outcome: DeleteOutcome = DeleteOutcome.Deleted) {
        val calls = Collections.synchronizedList(ArrayList<FileHandle>())
        val fn: (FileHandle) -> DeleteOutcome = { calls += it; outcome }
    }

    /** An in-memory SharedPreferences (strings only are needed). */
    internal class FakePrefs : SharedPreferences {
        val values = HashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String, defValue: String?): String? = values[key] as String? ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as Int? ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as Long? ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as Float? ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as Boolean? ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = Editor()

        inner class Editor : SharedPreferences.Editor {
            private val puts = HashMap<String, Any?>()
            private val removes = HashSet<String>()
            override fun putString(key: String, value: String?) = apply { puts[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { puts[key] = values }
            override fun putInt(key: String, value: Int) = apply { puts[key] = value }
            override fun putLong(key: String, value: Long) = apply { puts[key] = value }
            override fun putFloat(key: String, value: Float) = apply { puts[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { puts[key] = value }
            override fun remove(key: String) = apply { removes += key }
            override fun clear() = apply { removes += values.keys }
            override fun commit(): Boolean {
                synchronized(this@FakePrefs) {
                    for (k in removes) values.remove(k)
                    values.putAll(puts)
                }
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }

    internal fun persisted(prefs: FakePrefs) = DownloadHistoryCodec.decodeHistory(prefs.getString("history", null))

    /** Preferences whose reads throw while failReads (a corrupt or locked store); every edit is counted. */
    internal class FlakyPrefs(val inner: FakePrefs = FakePrefs()) : SharedPreferences by inner {
        @Volatile var failReads = true
        val edits = AtomicInteger()

        override fun getString(key: String, defValue: String?): String? {
            if (failReads) throw ClassCastException("java.util.HashSet cannot be cast to java.lang.String")
            return inner.getString(key, defValue)
        }

        override fun edit(): SharedPreferences.Editor {
            edits.incrementAndGet()
            return inner.edit()
        }
    }

    internal fun <T> withOfflineRoot(block: (File) -> T): T {
        val root = java.nio.file.Files.createTempDirectory("mygo-offline").toFile()
        BridgeCoordinator.testFilesDir = File(root, "files")
        // Cache cleanup runs inline here, so its effects can be asserted right away.
        val origDispatch = TrackDownloader.dispatchCacheCleanup
        TrackDownloader.dispatchCacheCleanup = { it() }
        try {
            return block(root)
        } finally {
            TrackDownloader.dispatchCacheCleanup = origDispatch
            BridgeCoordinator.testFilesDir = null
            root.deleteRecursively()
        }
    }

    internal fun symlinkOrSkip(link: File, target: File): Boolean = try {
        java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath())
        true
    } catch (_: UnsupportedOperationException) {
        false
    } catch (_: IOException) {
        false
    }

    /** A completed download whose fake body also caches a cover (and lyrics) the way downloadTo does. */
    internal suspend fun completedOffline(
        trackId: String,
        handle: FileHandle?,
        withLyrics: Boolean = true,
        coverAt: ((String) -> File)? = null,
    ): String {
        TrackDownloader.downloadImpl = { id, _, _, _ ->
            val cover = (coverAt?.invoke(id) ?: File(TrackDownloader.offlineArtworkDir(), "$id.art"))
                .apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
            if (withLyrics) {
                File(TrackDownloader.offlineLyricsDir(), "$id.lyrics.json")
                    .apply { parentFile!!.mkdirs(); writeText("""{"lines":[]}""") }
            }
            TrackDownloader.Completed("$trackId.flac", "Music/AsukaMujica/$trackId.flac", 10L, 10L, handle, cover.path)
        }
        val id = TrackDownloader.enqueue(
            QueueTrack(pluginId = "dl-off", trackId = trackId, album = "Album", durationMs = 123_000L), "hq",
        ).data
        awaitStatus(id, TrackDownloader.COMPLETED)
        return id
    }

    internal fun artOf(id: String) = File(TrackDownloader.offlineArtworkDir(), "$id.art")
    internal fun lyricsOf(id: String) = File(TrackDownloader.offlineLyricsDir(), "$id.lyrics.json")

    /** Every subclass's @After: its servers stopped, the download body restored and the singleton reset. */
    internal fun tearDownDownloads() {
        servers.forEach { it.stop() }
        TrackDownloader.downloadImpl = origDownloadImpl
        TrackDownloader.resetForTest()
    }
}

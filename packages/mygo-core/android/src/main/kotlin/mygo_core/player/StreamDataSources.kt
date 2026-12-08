package mygo_core.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import java.io.File
import java.io.IOException
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.HeadersStay
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The audio cache: one SimpleCache per process (a second one on the same folder throws). */
@OptIn(UnstableApi::class)
object AudioCache {
    private const val MAX_BYTES = 128L * 1024L * 1024L
    @Volatile private var cache: SimpleCache? = null

    fun get(context: Context): SimpleCache = cache ?: synchronized(this) {
        cache ?: SimpleCache(
            File(context.cacheDir, "audio-cache"),
            LeastRecentlyUsedCacheEvictor(MAX_BYTES),
            StandaloneDatabaseProvider(context.applicationContext),
        ).also { cache = it }
    }

    /**
     * The start of every audio cache key of pluginId ([audioCacheKey]): its
     * hashed directory name, never the raw id.
     */
    fun pluginPrefix(pluginId: String): String = "${BridgeCoordinator.safePluginDirName(pluginId)}|"

    /** Drops every cached resource of pluginId (keys under [pluginPrefix]). */
    fun removePlugin(context: Context, pluginId: String) {
        val c = get(context)
        val prefix = pluginPrefix(pluginId)
        for (key in c.keys.toList()) {
            if (key.startsWith(prefix)) c.removeResource(key)
        }
    }
}

/**
 * One track's resolved stream: the upstream URL (never a loopback relay),
 * the headers for it, and how to request it.
 */
data class TrackStream(
    val pluginId: String,
    val url: String,
    /** stream.headers merged over headersFor(url, "audio"), ffmpeg's -headers over both. */
    val headers: Map<String, String>,
    /** ffmpeg's -request_size: request the body in ranges of this many bytes (0: one request). */
    val requestChunkBytes: Long,
    /** [audioCacheKey] of (pluginId, trackId, quality, sessionGen): the only cache key its audio is stored under. */
    val cacheKey: String,
    val adaptive: Boolean,
    /** The session generation stream() was resolved under (relays resolve only under it). */
    val sessionGen: Long = 0L,
    /** Whether the resolved stream URL was https: then no http sub-request ever gets credentials. */
    val initialWasHttps: Boolean = url.trim().startsWith("https://", ignoreCase = true),
    /** MimeTypes.APPLICATION_M3U8 / APPLICATION_MPD for HLS / DASH, else null (extractors sniff). */
    val mimeType: String? = null,
    /** The virtual ffmpeg relay stream() went through, released when playback leaves the track. */
    val relayInstanceId: Long? = null,
    /** ReplayGain / loudness adjustment in dB reported by the plugin (0 when absent). */
    val gainDb: Double = 0.0,
    /** Linear sample peak reported by the plugin (0..1+, 0 when absent). */
    val peak: Double = 0.0,
)

@OptIn(UnstableApi::class)
object StreamDataSources {
    /**
     * The MediaSource for [item] (whose uri is [stream]'s url):
     * OkHttp (HeadersStay redirects) -> chunked ranges (-request_size) ->
     * per-URL header resolution -> SimpleCache keyed by [TrackStream.cacheKey]
     * (progressive streams only; HLS/DASH segments are not cached). A track
     * that is playing keeps playing across a new session generation (its
     * cache key is of the generation it was resolved under, which an identity
     * change purges); sign-out and uninstall stop it explicitly.
     */
    /**
     * Reusable upstream DataSource.Factory (HeadersStay OkHttp -> optional chunked range ->
     * per-URL header resolution -> optional SimpleCache). Listen Together's source LtBlob filler
     * calls this with bypassCache=true on 403 representation refreshes so an old cached prefix is
     * never spliced with a new upstream representation.
     */
    fun upstreamFactory(context: Context, stream: TrackStream, bypassCache: Boolean = false): DataSource.Factory {
        val http = OkHttpDataSource.Factory(HeadersStay.client)
        val transport: DataSource.Factory = if (stream.requestChunkBytes > 0) {
            DataSource.Factory { ChunkedHttpDataSource(http.createDataSource(), stream.requestChunkBytes) }
        } else {
            http
        }
        val resolving = ResolvingDataSource.Factory(transport, TrackResolver(stream))
        return if (stream.adaptive || bypassCache) {
            resolving
        } else {
            CacheDataSource.Factory()
                .setCache(AudioCache.get(context))
                .setUpstreamDataSourceFactory(resolving)
                .setCacheKeyFactory(trackKeyFactory(stream.cacheKey))
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        }
    }

    fun mediaSource(context: Context, item: MediaItem, stream: TrackStream): MediaSource =
        DefaultMediaSourceFactory(upstreamFactory(context, stream, bypassCache = false)).createMediaSource(item)

    /** Every request of the track is cached under its key, never under its URL. */
    private fun trackKeyFactory(key: String) = CacheKeyFactory { _ -> key }

    private class TrackResolver(private val stream: TrackStream) : ResolvingDataSource.Resolver {
        override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
            val requested = dataSpec.uri.toString()
            val (url, headers) = resolveRequest(
                stream,
                requested,
                relayLookup = { StreamRegistry.resolve(stream.pluginId, stream.sessionGen, it) },
                headersFor = { BridgeCoordinator.headersMap(stream.pluginId, it, "audio") },
            )
            var spec = dataSpec
            if (url != requested) spec = spec.buildUpon().setUri(url.toUri()).build()
            return if (headers.isEmpty()) spec else spec.withAdditionalHeaders(headers)
        }
    }

    /**
     * Where a request of the player for [stream] goes, and with which headers.
     *
     * A loopback URL resolves to the relay that this plugin registered under
     * this session generation (anything else fails rather than connecting to a
     * port nothing on Android listens on), with headers for the relay's own
     * upstream only. Elsewhere [headersForTarget] decides.
     */
    fun resolveRequest(
        stream: TrackStream,
        requested: String,
        relayLookup: (String) -> RelayRegistration?,
        headersFor: (String) -> Map<String, String>,
    ): Pair<String, Map<String, String>> {
        val port = StreamRegistry.loopbackPort(requested)
            ?: return requested to headersForTarget(stream, requested, headersFor)
        val relay = relayLookup(requested)
            ?: throw IOException("loopback stream on port $port is not a relay of ${stream.pluginId} in this session")
        val upstream = relay.spec.url
        val headers = if (isDowngrade(stream, upstream)) {
            HeadersStay.withoutCredentialsAndReferer(mergeHeaders(stream.headers, relay.spec.headers))
        } else {
            mergeHeaders(headersForTarget(stream, upstream, headersFor), relay.spec.headers)
        }
        return upstream to headers
    }

    /**
     * Headers for a request of [target], by HeadersStay's policy: the
     * stream's own on its host or a subdomain of it (same port); on another site or port its
     * non-credential ones (Referer, User-Agent, Range...) plus the plugin's
     * requestHeaders for that very URL. Once the stream was https, an http
     * request (manifest, segment, key) gets neither credentials nor Referer.
     */
    fun headersForTarget(
        stream: TrackStream,
        target: String,
        headersFor: (String) -> Map<String, String>,
    ): Map<String, String> {
        val t = target.toHttpUrlOrNull() ?: return HeadersStay.withoutCredentialsAndReferer(stream.headers)
        if (stream.initialWasHttps && !t.isHttps) return HeadersStay.withoutCredentialsAndReferer(stream.headers)
        val origin = stream.url.toHttpUrlOrNull()
        if (origin != null && HeadersStay.sameHostOrSubdomain(origin, t)) return stream.headers
        // Same host/subdomain on another port: manifest requestHeaders match by hostname alone,
        // so strip credentials from them too; a separately authorized domain keeps its credentials.
        val extra = headersFor(target).let { h ->
            if (origin != null && HeadersStay.sameHostOrSubdomainIgnorePort(origin, t)) {
                HeadersStay.withoutCredentials(h)
            } else {
                h
            }
        }
        return mergeHeaders(HeadersStay.withoutCredentials(stream.headers), extra)
    }

    private fun isDowngrade(stream: TrackStream, target: String): Boolean =
        stream.initialWasHttps && !target.trim().startsWith("https://", ignoreCase = true)

    /** Later maps win; names compare case-insensitively (the later spelling is kept). */
    fun mergeHeaders(vararg maps: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (m in maps) {
            for ((k, v) in m) {
                out.keys.firstOrNull { it.equals(k, ignoreCase = true) }?.let { out.remove(it) }
                out[k] = v
            }
        }
        return out
    }

    private val HLS_TYPES = setOf("hls", "m3u8")
    private val DASH_TYPES = setOf("dash", "mpd")
    private val HLS_CONTENT_TYPES = setOf(
        "application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl",
    )
    private const val DASH_CONTENT_TYPE = "application/dash+xml"

    /**
     * HLS / DASH when any signal says so: the plugin's stream.type, the probed
     * Content-Type, or the path of the URL (as given or after redirects); a
     * progressive type ("mp3") never overrides one. Null: progressive.
     */
    fun adaptiveMimeType(type: String, contentType: String, vararg urls: String): String? {
        val t = type.trim().lowercase()
        if (t in HLS_TYPES) return MimeTypes.APPLICATION_M3U8
        if (t in DASH_TYPES) return MimeTypes.APPLICATION_MPD
        val ct = contentType.substringBefore(';').trim().lowercase()
        if (ct in HLS_CONTENT_TYPES) return MimeTypes.APPLICATION_M3U8
        if (ct == DASH_CONTENT_TYPE) return MimeTypes.APPLICATION_MPD
        for (u in urls) {
            val path = (u.toHttpUrlOrNull()?.encodedPath ?: u.substringBefore('?')).lowercase()
            if (path.endsWith(".m3u8")) return MimeTypes.APPLICATION_M3U8
            if (path.endsWith(".mpd")) return MimeTypes.APPLICATION_MPD
        }
        return null
    }
}

/**
 * ffmpeg's -request_size for an HTTP upstream: reads the body as consecutive
 * Range requests of [chunkBytes] (servers such as googlevideo throttle one
 * long request), transparently to the player. When the server ignores Range
 * (HTTP 200), the chunk-limited request is dropped and the rest of the body is
 * read in one unchunked request instead, so nothing is cut at a chunk's end.
 */
@OptIn(UnstableApi::class)
class ChunkedHttpDataSource(
    private val upstream: HttpDataSource,
    private val chunkBytes: Long,
) : DataSource {
    private var spec: DataSpec? = null
    private var nextPosition = 0L
    private var endPosition = C.LENGTH_UNSET.toLong()
    private var chunkRemaining = 0L
    private var passthrough = false
    private var upstreamOpen = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        passthrough = false
        nextPosition = dataSpec.position
        endPosition = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.position + dataSpec.length else C.LENGTH_UNSET.toLong()
        openChunk()
        if (upstream.responseCode == 200) return reopenUnchunked()
        if (endPosition == C.LENGTH_UNSET.toLong()) {
            totalFromContentRange()?.let { endPosition = it }
        }
        return if (endPosition != C.LENGTH_UNSET.toLong()) endPosition - dataSpec.position else C.LENGTH_UNSET.toLong()
    }

    private fun openChunk(): Long {
        val s = spec ?: throw IOException("not opened")
        val length = if (endPosition != C.LENGTH_UNSET.toLong()) minOf(chunkBytes, endPosition - nextPosition) else chunkBytes
        val sub = s.subrange(nextPosition - s.position, length)
        val n = upstream.open(sub)
        upstreamOpen = true
        chunkRemaining = if (n != C.LENGTH_UNSET.toLong()) n else length
        return n
    }

    /**
     * Range ignored: close the chunk-limited request and read from
     * [nextPosition] to the end (the original length, or unbounded) in one.
     */
    private fun reopenUnchunked(): Long {
        val s = spec ?: throw IOException("not opened")
        closeUpstream()
        val remaining = if (endPosition != C.LENGTH_UNSET.toLong()) endPosition - nextPosition else C.LENGTH_UNSET.toLong()
        val n = upstream.open(s.subrange(nextPosition - s.position, remaining))
        upstreamOpen = true
        passthrough = true
        return n
    }

    private fun totalFromContentRange(): Long? {
        val headers = upstream.responseHeaders
        val value = headers.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value?.firstOrNull() ?: return null
        // bytes 0-1048575/7340032
        return value.substringAfterLast('/', "").trim().toLongOrNull()?.takeIf { it > 0 }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (passthrough) return upstream.read(buffer, offset, length)
        var freshChunk = false
        while (true) {
            if (endPosition != C.LENGTH_UNSET.toLong() && nextPosition >= endPosition) return C.RESULT_END_OF_INPUT
            if (chunkRemaining <= 0L) {
                closeUpstream()
                try {
                    openChunk()
                } catch (e: HttpDataSource.InvalidResponseCodeException) {
                    // Past the end of a body of unknown length.
                    if (e.responseCode == 416 && endPosition == C.LENGTH_UNSET.toLong()) return C.RESULT_END_OF_INPUT
                    throw e
                }
                if (upstream.responseCode == 200) {
                    // The server stopped honouring Range mid-body.
                    reopenUnchunked()
                    return upstream.read(buffer, offset, length)
                }
                freshChunk = true
            }
            val r = upstream.read(buffer, offset, minOf(length.toLong(), chunkRemaining).toInt())
            if (r == C.RESULT_END_OF_INPUT) {
                // A short chunk: the end of a body of unknown length, or of the whole one.
                if (freshChunk || endPosition == C.LENGTH_UNSET.toLong()) return C.RESULT_END_OF_INPUT
                chunkRemaining = 0L // resume at nextPosition with a new range
                continue
            }
            nextPosition += r
            chunkRemaining -= r
            return r
        }
    }

    private fun closeUpstream() {
        if (upstreamOpen) {
            upstreamOpen = false
            upstream.close()
        }
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        spec = null
        passthrough = false
        closeUpstream()
    }
}

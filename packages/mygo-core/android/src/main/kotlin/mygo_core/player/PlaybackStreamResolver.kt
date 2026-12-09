package mygo_core.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import java.io.File
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mygo_core.MyGoError
import mygo_core.QueueTrack
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.TrackDownloader
import mygo_core.runtime.VirtualSpawnManager
import org.json.JSONObject

private const val ARTWORK_WAIT_MS = 1_500L

internal enum class LoadReason { USER, AUTO, RECOVER }

/** The current track as handed to the player. Main thread only. */
internal class Loaded(
    val track: QueueTrack,
    val ctx: LoadContext,
    var artworkPath: String,
    var playedReported: Boolean,
    val relayInstanceId: Long? = null,
    /** It played at some point (a later player error is not a failed load). */
    var started: Boolean = false,
    /** SAF folder grant reference held until playback moves off this track. */
    var offlineTreeUri: String? = null,
    val gainDb: Double = 0.0,
    val peak: Double = 0.0,
    /** The resolved stream is HLS/DASH (a live/segmented stream a Listen room cannot share). */
    val adaptive: Boolean = false,
) {
    fun withLoadGen(gen: Long): Loaded = Loaded(
        track, ctx.copy(loadGen = gen), artworkPath, playedReported, relayInstanceId,
        started = false, offlineTreeUri = offlineTreeUri, gainDb = gainDb, peak = peak, adaptive = adaptive,
    )
}

/** Resolved standby track ready to be prepared on a secondary crossfade deck. */
@OptIn(UnstableApi::class)
internal class StandbyResolved(
    val loaded: Loaded,
    val source: MediaSource,
    val item: MediaItem,
    val lateArtwork: Deferred<String?>?,
)

/** The media metadata a track is shown with (notification, lock screen, controllers). */
internal fun trackMetadata(track: QueueTrack, artworkPath: String): MediaMetadata =
    MediaMetadata.Builder()
        .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        .setTitle(track.title)
        .setDisplayTitle(track.title)
        .setArtist(track.artist)
        .setSubtitle(track.artist)
        .setAlbumTitle(track.album)
        .apply {
            if (track.durationMs > 0) setDurationMs(track.durationMs)
            if (artworkPath.isNotEmpty()) setArtworkUri(Uri.fromFile(File(artworkPath)))
        }
        .build()

/**
 * Resolves a local load's playable source (a downloaded file, or stream()
 * through its relay) and hands it to [loader] ([PlaybackStreamLoader.handOff])
 * while that load is still current. Holds no state of its own: whatever it
 * resolved is released here on any way out before the hand-off. Main thread
 * (the engine calls run on IO).
 */
@OptIn(UnstableApi::class)
internal class PlaybackStreamResolver(
    private val svc: MyGoMediaSessionService,
    private val loader: PlaybackStreamLoader,
) {
    private fun stillLoading(ctx: LoadContext) = loader.stillLoading(ctx)
    private fun abandonLoad(ctx: LoadContext) = loader.abandonLoad(ctx)

    /**
     * A downloaded track (its trackId is the download id), played straight
     * from its saved file: verified first ([TrackDownloader.resolvePlayableOffline]),
     * then a local progressive source (MediaStore / SAF `content://` or
     * `file://`; no HTTP, no audio cache, no engine call, nothing reported).
     */
    suspend fun startOffline(track: QueueTrack, ctx: LoadContext, startPositionMs: Long) {
        // Until the player owns it, this load holds the folder reference a SAF download comes with.
        var heldTreeUri: String? = null
        var handedOff = false
        try {
            val offline = withContext(NonCancellable + Dispatchers.IO) {
                TrackDownloader.resolvePlayableOffline(track.trackId).also { heldTreeUri = it.treeUri }
            }
            if (!stillLoading(ctx)) return
            val item = MediaItem.Builder()
                .setMediaId(ctx.itemId)
                .setUri(offline.uri)
                .apply { offline.mimeType?.let { setMimeType(it) } }
                .setMediaMetadata(trackMetadata(track, offline.artworkPath))
                .build()
            val source = ProgressiveMediaSource.Factory(DefaultDataSource.Factory(svc)).createMediaSource(item)
            val loaded = Loaded(
                track, ctx, offline.artworkPath,
                playedReported = true,
                relayInstanceId = null,
                offlineTreeUri = offline.treeUri,
            )
            handedOff = true
            loader.handOff(loaded, source, startPositionMs)
        } finally {
            if (!handedOff) {
                heldTreeUri?.let { TrackDownloader.releaseTreeRef(it) }
                abandonLoad(ctx)
            }
        }
    }

    suspend fun startStream(
        track: QueueTrack,
        ctx: LoadContext,
        startPositionMs: Long,
        preservePlayedReported: Boolean = false,
    ) {
        // The cover, meanwhile (authenticated, session-isolated, under this load's generation).
        val artwork = if (track.artworkUrl.isBlank()) null else PlayerController.background.async {
            runCatching { BridgeCoordinator.resolveArtworkFor(ctx.pluginId, track.artworkUrl, 600L, ctx.sessionGen) }
                .getOrNull()?.takeIf { it.isNotEmpty() }
        }

        // Until the player owns them, this load holds the resolved relay and the
        // retained engine session: any way out (superseded, the identity changed,
        // a failure, a cancellation) releases them here.
        var relay: Long? = null
        var handedOff = false
        try {
            // stream() itself can't be interrupted; when this load is cancelled while
            // it runs, the result is dropped, and its relay released in finally.
            val stream = withContext(NonCancellable + Dispatchers.IO) {
                resolveStream(track, ctx).also { relay = it.relayInstanceId }
            }
            if (!stillLoading(ctx)) return
            val artPath = artwork?.let { withTimeoutOrNull(ARTWORK_WAIT_MS) { it.await() } }.orEmpty()
            // The cover wait is a suspension: a newer load or another identity may have come.
            if (!stillLoading(ctx)) return

            val item = MediaItem.Builder()
                .setMediaId(ctx.itemId)
                .setUri(stream.url)
                .setCustomCacheKey(stream.cacheKey)
                .apply { stream.mimeType?.let { setMimeType(it) } }
                .setMediaMetadata(trackMetadata(track, artPath))
                .build()
            val source = StreamDataSources.mediaSource(svc, item, stream)
            if (!stillLoading(ctx)) return
            val loaded = Loaded(
                track, ctx, artPath,
                playedReported = preservePlayedReported,
                relayInstanceId = stream.relayInstanceId,
                gainDb = stream.gainDb,
                peak = stream.peak,
                adaptive = stream.adaptive,
            )
            handedOff = true
            loader.handOff(loaded, source, startPositionMs)

            // A cover that arrived late: update the metadata in place (no re-prepare).
            if (artPath.isEmpty() && artwork != null) {
                loader.applyLateArtwork(artwork, ctx, item, track)
            }
        } finally {
            if (!handedOff) {
                relay?.let { VirtualSpawnManager.releaseRelay(it) }
                artwork?.cancel()
                abandonLoad(ctx)
            }
        }
    }

    /**
     * stream() -> the real upstream (through a virtual ffmpeg relay this plugin
     * registered under the load's session generation) and its headers.
     */
    internal fun resolveStream(track: QueueTrack, ctx: LoadContext): TrackStream {
        val pluginId = ctx.pluginId
        val params = JSONObject().put("id", ctx.trackId).put("quality", ctx.quality).toString()
        val data = BridgeCoordinator.callBlocking(pluginId, "stream", params)
        val s = if (data == "null") JSONObject() else JSONObject(data)
        val raw = s.optString("url")
        if (raw.isBlank()) throw BridgeCoordinator.bridgeError(MyGoError.UNAVAILABLE, "stream() returned no URL")
        val relay = StreamRegistry.resolve(pluginId, ctx.sessionGen, raw)
        if (relay == null && StreamRegistry.loopbackPort(raw) != null) {
            throw BridgeCoordinator.bridgeError(
                MyGoError.UNSUPPORTED,
                "stream() returned a loopback URL that no virtual ffmpeg relay of this plugin registered",
            )
        }
        val url = relay?.spec?.url ?: raw
        val streamHeaders = BridgeCoordinator.jsonToMap(s.optJSONObject("headers"))
        val headers = StreamDataSources.mergeHeaders(
            BridgeCoordinator.headersMap(pluginId, url, "audio"),
            streamHeaders,
            relay?.spec?.headers ?: emptyMap(),
        )
        val mime = StreamDataSources.adaptiveMimeType(
            s.optString("type"),
            relay?.spec?.contentType.orEmpty(),
            url,
            relay?.spec?.finalUrl.orEmpty(),
        )
        val gainDb = s.optDouble("gain", 0.0).takeIf { it.isFinite() } ?: 0.0
        val peak = s.optDouble("peak", 0.0).takeIf { it.isFinite() } ?: 0.0
        return TrackStream(
            pluginId = pluginId,
            url = url,
            headers = headers,
            requestChunkBytes = relay?.spec?.requestChunkBytes ?: 0L,
            cacheKey = ctx.cacheKey,
            adaptive = mime != null,
            sessionGen = ctx.sessionGen,
            initialWasHttps = url.trim().startsWith("https://", ignoreCase = true),
            mimeType = mime,
            relayInstanceId = relay?.instanceId,
            gainDb = gainDb,
            peak = peak,
        )
    }

    /** Pre-resolves [track] for a standby crossfade deck under a fresh [LoadContext]. */
    suspend fun resolveStandbyTrack(track: QueueTrack, quality: String, gen: Long): StandbyResolved? {
        val offline = track.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID
        val sessionGen = if (offline) 0L else withContext(Dispatchers.IO) { BridgeCoordinator.sessionGen(track.pluginId) }
        val ctx = LoadContext(
            pluginId = track.pluginId,
            trackId = track.trackId,
            itemId = track.itemId,
            quality = quality,
            sessionGen = sessionGen,
            loadGen = gen,
        )
        return resolveStandby(track, ctx)
    }

    /**
     * Pre-resolves [track] for a standby crossfade deck without touching the active
     * player or held session. Any resource allocated before returning is released on error.
     */
    suspend fun resolveStandby(track: QueueTrack, ctx: LoadContext): StandbyResolved? {
        if (track.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID) {
            var heldTree: String? = null
            var kept = false
            return try {
                val offline = withContext(NonCancellable + Dispatchers.IO) {
                    TrackDownloader.resolvePlayableOffline(track.trackId).also { heldTree = it.treeUri }
                }
                val item = MediaItem.Builder()
                    .setMediaId(ctx.itemId)
                    .setUri(offline.uri)
                    .apply { offline.mimeType?.let { setMimeType(it) } }
                    .setMediaMetadata(trackMetadata(track, offline.artworkPath))
                    .build()
                val source = ProgressiveMediaSource.Factory(DefaultDataSource.Factory(svc)).createMediaSource(item)
                val loaded = Loaded(
                    track, ctx, offline.artworkPath,
                    playedReported = true,
                    relayInstanceId = null,
                    offlineTreeUri = offline.treeUri,
                )
                kept = true
                StandbyResolved(loaded, source, item, null)
            } finally {
                if (!kept) heldTree?.let { TrackDownloader.releaseTreeRef(it) }
            }
        }
        val artwork = if (track.artworkUrl.isBlank()) null else PlayerController.background.async {
            runCatching { BridgeCoordinator.resolveArtworkFor(ctx.pluginId, track.artworkUrl, 600L, ctx.sessionGen) }
                .getOrNull()?.takeIf { it.isNotEmpty() }
        }
        var relay: Long? = null
        var kept = false
        return try {
            val stream = withContext(NonCancellable + Dispatchers.IO) {
                BridgeCoordinator.ensureInitialized()
                resolveStream(track, ctx).also { relay = it.relayInstanceId }
            }
            val artPath = artwork?.let { withTimeoutOrNull(ARTWORK_WAIT_MS) { it.await() } }.orEmpty()
            val item = MediaItem.Builder()
                .setMediaId(ctx.itemId)
                .setUri(stream.url)
                .setCustomCacheKey(stream.cacheKey)
                .apply { stream.mimeType?.let { setMimeType(it) } }
                .setMediaMetadata(trackMetadata(track, artPath))
                .build()
            val source = StreamDataSources.mediaSource(svc, item, stream)
            val loaded = Loaded(
                track, ctx, artPath,
                playedReported = false,
                relayInstanceId = stream.relayInstanceId,
                gainDb = stream.gainDb,
                peak = stream.peak,
                adaptive = stream.adaptive,
            )
            kept = true
            StandbyResolved(loaded, source, item, if (artPath.isEmpty()) artwork else null)
        } finally {
            if (!kept) {
                relay?.let { VirtualSpawnManager.releaseRelay(it) }
                artwork?.cancel()
            }
        }
    }
}

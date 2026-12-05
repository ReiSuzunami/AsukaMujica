package mygo_core.player

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mygo_core.QueueTrack
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.TrackDownloader
import mygo_core.runtime.VirtualSpawnManager
import org.json.JSONObject

private const val TAG = "MyGoPlayer"

internal enum class LoadReason { USER, AUTO }

/** The current track as handed to the player. Main thread; its fields are written only in this file. */
internal class Loaded(
    val track: QueueTrack,
    val ctx: LoadContext,
    var artworkPath: String,
    var playedReported: Boolean,
    val relayInstanceId: Long? = null,
    /** It played at some point (a later player error is not a failed load). */
    var started: Boolean = false,
    /**
     * A downloaded track's SAF folder whose grant reference
     * ([TrackDownloader.resolvePlayableOffline]) this entry holds until
     * playback moves off it ([PlaybackStreamLoader.releaseCurrentOfflineTree]); null once released.
     */
    var offlineTreeUri: String? = null,
)

/**
 * The current track's lifecycle: [load] (each load captures one immutable
 * [LoadContext] used for stream(), its relay, the cache key and the cover;
 * nothing of it is applied once a newer load started), the hand-off to the
 * player, the player's events, and the end of the track or the queue.
 *
 * Automatic advances that fail in a row stop after min(entries, 5), so a queue
 * of unplayable (VIP-only, offline) tracks never loops stream() forever.
 *
 * Sole owner of [loadJob], [loadReason], [loadGen], [loading], [current],
 * [playerErrored] and [replaying]: main thread only, except [loadGen]
 * (@Volatile, read on IO by [PlaybackSessionHolder]). Others change them only
 * through this class's methods.
 */
@OptIn(UnstableApi::class)
internal class PlaybackStreamLoader(private val svc: MyGoMediaSessionService) {
    // The service's collaborators, read where the moved code used the service's fields.
    private val scope get() = svc.scope
    private val mainHandler get() = svc.mainHandler
    private val exo get() = svc.exo
    private val pq get() = svc.pq
    private val status get() = svc.status
    private val streams = PlaybackStreamResolver(svc, this)
    private val remote get() = svc.remotes.remote
    private val desiredPlaying: Boolean get() = svc.status.desiredPlaying
    private fun publish() = svc.publisher.publish()
    private fun persist(immediate: Boolean, positionMs: Long = svc.currentPosition()) =
        svc.publisher.persist(immediate, positionMs)
    private fun releaseHeldSession() = svc.sessions.releaseHeldSession()

    var loadJob: Deferred<Unit>? = null
        private set
    private var loadReason = LoadReason.USER
    /** Bumped by every load/stop (main thread); read under the session mutex on IO. */
    @Volatile var loadGen = 0L
        private set
    var loading = false
        private set
    var current: Loaded? = null
        private set
    /** The player failed on the current track: play() resolves it afresh. */
    var playerErrored = false
        private set
    /**
     * The current entry is being replayed from its prepared stream (repeat one,
     * or repeat all over one entry): a failure before it starts (an expired
     * URL) resolves it afresh ([PlayQueue.afterReplayFailure]).
     */
    private var replaying = false

    // ---- transitions other owners ask for ---------------------------------------------

    /** A stop (or destroy) supersedes any load in flight. */
    fun supersede() {
        loadJob?.cancel()
        loadGen++
    }

    fun clearPlayerError() {
        playerErrored = false
    }

    /** Nothing is loaded (or loading) any more. */
    fun forgetCurrent() {
        current = null
        loading = false
    }

    /** A remote device took ctx's track ([PlaybackRemoteController.startRemote]). */
    fun handOffRemote(loaded: Loaded) {
        current = loaded
        loading = false
    }

    /** The remote device moved to another entry of its slice. */
    fun followRemote(loaded: Loaded) {
        current = loaded
    }

    /** ctx's load hands loaded and its source to the player ([PlaybackStreamResolver]). */
    fun handOff(loaded: Loaded, source: MediaSource, startPositionMs: Long) {
        current = loaded
        exo.setMediaSource(source, startPositionMs.coerceAtLeast(0L))
        exo.playWhenReady = desiredPlaying
        exo.prepare()
        loading = false
        publish()
    }

    /** A cover that arrived late: update the metadata in place (no re-prepare). */
    fun applyLateArtwork(artwork: Deferred<String?>, ctx: LoadContext, item: MediaItem, track: QueueTrack) {
        scope.launch {
            val late = artwork.await() ?: return@launch
            val now = current
            if (now == null || now.ctx != ctx || !isCurrent(ctx) || exo.mediaItemCount == 0) return@launch
            now.artworkPath = late
            try {
                exo.replaceMediaItem(0, item.buildUpon().setMediaMetadata(trackMetadata(track, late)).build())
            } catch (e: Exception) {
                Log.d(TAG, "late artwork not applied: ${e.javaClass.simpleName}")
            }
            publish()
        }
    }

    fun playerListener(): Player.Listener = PlayerEvents()

    // ---- loading a track ---------------------------------------------------------------

    fun load(itemId: String, startPositionMs: Long, reason: LoadReason): Deferred<Unit> {
        loadJob?.cancel()
        val gen = ++loadGen
        pq.moveTo(itemId)
        val track = pq.current() ?: run {
            publish()
            return CompletableDeferred(Unit)
        }
        val quality = pq.quality
        // A downloaded track plays from disk: no engine, no session, never on a remote device.
        val offline = track.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID
        val remoteMode = track.remoteMode && !offline
        loadReason = reason
        loading = true
        status.clearError()
        playerErrored = false
        replaying = false
        releaseCurrentRelay()
        releaseCurrentOfflineTree()
        current = null
        svc.remotes.stopRemotePolling()
        svc.remotes.leaveForLoad(remoteMode, track.pluginId)
        if (remoteMode) {
            // A remote device is the player: nothing local plays (nor holds the foreground).
            exo.stop()
            exo.clearMediaItems()
        } else {
            showPending(track)
            svc.sessions.acquireResolveWakeLock()
        }
        status.resumeAt(startPositionMs.coerceAtLeast(0L))
        persist(immediate = true, positionMs = status.resumePositionMs)
        publish()

        val job = scope.async {
            try {
                if (offline) {
                    // Works with the Go engine never started: no switchSession, no ensureInitialized.
                    // A session the previous track held is let go (only while this load is current).
                    if (gen == loadGen) releaseHeldSession()
                    val ctx = LoadContext(
                        pluginId = TrackDownloader.OFFLINE_PLUGIN_ID,
                        trackId = track.trackId,
                        itemId = track.itemId,
                        quality = quality,
                        sessionGen = 0L,
                        loadGen = gen,
                    )
                    streams.startOffline(track, ctx, startPositionMs)
                    return@async
                }
                svc.sessions.switchSession(track.pluginId, gen)
                // The one snapshot this load uses from here on.
                val ctx = LoadContext(
                    pluginId = track.pluginId,
                    trackId = track.trackId,
                    itemId = track.itemId,
                    quality = quality,
                    sessionGen = withContext(Dispatchers.IO) { BridgeCoordinator.sessionGen(track.pluginId) },
                    loadGen = gen,
                )
                if (track.remoteMode) {
                    svc.remotes.startRemote(track, ctx, startPositionMs)
                } else {
                    streams.startStream(track, ctx, startPositionMs)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (gen == loadGen) {
                    loading = false
                    status.setError(t)
                    Log.w(TAG, "loading a track failed (${status.lastErrorCode}): ${status.lastError}")
                    releaseHeldSession()
                    if (reason == LoadReason.AUTO) {
                        // The placeholder keeps the session in the foreground until the next entry loads (or it stops).
                        mainHandler.post { advanceAfterFailure(gen) }
                    } else {
                        clearPending()
                    }
                    publish()
                }
                throw t
            } finally {
                // Only the load still current lets go: a newer one holds the lock for itself.
                if (gen == loadGen) svc.sessions.releaseResolveWakeLock()
            }
        }
        loadJob = job
        return job
    }

    /**
     * While track's stream() resolves, the player holds a placeholder of it
     * (its metadata, a source that never finishes preparing: buffering)
     * instead of an empty timeline: an empty one makes Media3 remove the
     * notification and leave the foreground, and the player give up audio
     * focus and its wake lock, between two tracks of a background auto-next.
     * The previous track stops at once; playWhenReady follows the listener.
     */
    private fun showPending(track: QueueTrack) {
        val placeholder = MediaItem.Builder()
            .setMediaId(track.itemId)
            .setMediaMetadata(trackMetadata(track, ""))
            .build()
        exo.setMediaSource(PendingMediaSource(placeholder))
        exo.playWhenReady = desiredPlaying
        exo.prepare()
    }

    /** Drops the placeholder of a load that ended without a track (nothing real was handed to the player). */
    private fun clearPending() {
        if (current != null) return
        exo.stop()
        exo.clearMediaItems()
    }

    private fun isCurrent(ctx: LoadContext): Boolean =
        if (ctx.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID) {
            ctx.loadGen == loadGen
        } else {
            ctx.isCurrent(loadGen, BridgeCoordinator.sessionGen(ctx.pluginId))
        }

    /**
     * Whether ctx's load may go on: false once a newer load (or a stop) took
     * over, which then owns the loading flag, the player and the held session.
     * A new session generation meanwhile (a sign-in, a setting) doesn't stop
     * it; sign-out and uninstall stop the plugin's playback explicitly.
     */
    fun stillLoading(ctx: LoadContext): Boolean = ctx.loadGen == loadGen

    /**
     * ctx's load ends without handing anything to the player: unless a newer
     * load took over, it is no longer loading and its engine session is
     * released (a failure's own error, if any, is set by [load]).
     */
    fun abandonLoad(ctx: LoadContext) {
        if (ctx.loadGen != loadGen) return
        loading = false
        releaseHeldSession()
        publish()
    }

    /**
     * A replay of the current entry failed before it started: a fresh stream()
     * for it the first time in a row, then the circuit breaker's way on
     * ([PlayQueue.afterReplayFailure]).
     */
    private fun recoverReplay(gen: Long) {
        if (gen != loadGen) return
        replaying = false
        val next = pq.afterReplayFailure()
        if (next == null) {
            Log.w(TAG, "stopped replaying after ${pq.consecutiveErrors} failed attempt(s) in a row")
            status.wantPlaying(false)
            persist(immediate = true)
            publish()
            return
        }
        load(next, 0L, LoadReason.AUTO)
    }

    /**
     * An automatic load (or its first playback) of gen failed: the next entry,
     * unless min(entries, 5) automatic loads failed in a row (then it stops,
     * keeping the error shown).
     */
    private fun advanceAfterFailure(gen: Long) {
        if (gen != loadGen) return
        val next = if (pq.recordAutoFailure()) pq.nextAfterFailure() else null
        if (next == null) {
            Log.w(TAG, "stopped advancing after ${pq.consecutiveErrors} failed track(s) in a row")
            status.wantPlaying(false)
            clearPending()
            persist(immediate = true)
            publish()
            return
        }
        load(next, 0L, LoadReason.AUTO)
    }

    fun releaseCurrentRelay() {
        current?.relayInstanceId?.let { VirtualSpawnManager.releaseRelay(it) }
    }

    /** Lets go of the current downloaded track's SAF folder reference (idempotent). */
    fun releaseCurrentOfflineTree() {
        val cur = current ?: return
        val tree = cur.offlineTreeUri ?: return
        cur.offlineTreeUri = null
        TrackDownloader.releaseTreeRef(tree)
    }

    private fun reportPlayed(loaded: Loaded) {
        // A downloaded track has no plugin to tell.
        if (loaded.track.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID) return
        if (loaded.playedReported) return
        loaded.playedReported = true
        val t = loaded.track
        PlayerController.background.launch {
            try {
                BridgeCoordinator.callBlocking(t.pluginId, "played", JSONObject().put("id", t.trackId).toString())
            } catch (e: Exception) {
                Log.d(TAG, "played() not recorded: ${BridgeCoordinator.describeSanitized(e)}")
            }
        }
    }

    // ---- the player's events -----------------------------------------------------------

    private inner class PlayerEvents : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED && remote == null && current != null) {
                onTrackEnded()
                return
            }
            publish()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                replaying = false
                current?.let {
                    it.started = true
                    pq.resetErrors()
                    reportPlayed(it)
                }
            } else {
                persist(immediate = false)
            }
            publish()
        }

        override fun onPlayerError(error: PlaybackException) {
            loading = false
            playerErrored = true
            status.setError(
                BridgeCoordinator.sanitizeMessage(
                    error.cause?.message?.let { "${error.errorCodeName}: $it" } ?: error.errorCodeName,
                ),
                MyGoMediaSessionService.playerErrorCode(error.errorCode),
            )
            Log.w(TAG, "playback error (${status.lastErrorCode}): ${status.lastError}")
            persist(immediate = false)
            releaseCurrentRelay()
            // The failed source is never reused (a retry loads, and resolves a downloaded track, afresh):
            // a downloaded track's folder reference goes now, not when playback later moves on.
            releaseCurrentOfflineTree()
            current?.let {
                current = Loaded(
                    it.track, it.ctx, it.artworkPath, it.playedReported,
                    started = it.started, offlineTreeUri = null,
                )
            }
            releaseHeldSession()
            publish()
            val cur = current
            if (cur != null && !cur.started) {
                val gen = loadGen
                when {
                    // A replay of the prepared stream (repeat one) failed: its URL most
                    // likely expired, so resolve it afresh (circuit breaker included).
                    replaying -> mainHandler.post { recoverReplay(gen) }
                    // An automatically reached track that never started is a failed load.
                    loadReason == LoadReason.AUTO -> mainHandler.post { advanceAfterFailure(gen) }
                }
            }
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            publish()
        }
    }

    /**
     * The current track ended (autonomously, no Activity needed): repeat one
     * plays it again from the start (its prepared stream, no new stream()
     * call: an automatic replay, so if that stream expired meanwhile the
     * failure resolves it afresh, see [recoverReplay]), repeat all wraps to the
     * order's first entry, off stops at the end.
     */
    private fun onTrackEnded() {
        val next = pq.next(auto = true)
        val cur = current
        when {
            next == null -> stopAfterQueueEnd()
            next == pq.currentItemId && cur != null -> {
                cur.playedReported = false
                cur.started = false
                loadReason = LoadReason.AUTO
                replaying = true
                exo.seekTo(0L)
                exo.playWhenReady = true
                if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
                publish()
            }
            else -> load(next, 0L, LoadReason.AUTO)
        }
    }

    private fun stopAfterQueueEnd() {
        // Keep the queue (play() restarts its last track); release the relay and the engine session.
        status.wantPlaying(false)
        exo.pause()
        releaseCurrentRelay()
        current?.let {
            current = Loaded(
                it.track, it.ctx, it.artworkPath, it.playedReported,
                started = it.started, offlineTreeUri = it.offlineTreeUri,
            )
        }
        status.resumeAt(0L)
        persist(immediate = true, positionMs = 0L)
        releaseHeldSession()
        publish()
    }
}

package mygo_core.player

import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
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
import mygo_core.ui.AppVisibility
import org.json.JSONObject

private const val TAG = "MyGoPlayer"

/**
 * Manages the active track's load lifecycle, stream() hand-off, ExoPlayer events,
 * mid-track recovery, and autonomous queue advancement. Main thread only except
 * [loadGen] (@Volatile, read on IO by [PlaybackSessionHolder]).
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
    private var replaying = false
    private var manualCrossfadePending = false
    private val recovery = StreamRecoveryPolicy()
    private val pendingRecoveryState = PendingRecoveryState()
    private var pendingRecovery: Runnable? = null
    private val playerEvents = PlayerEvents()

    val hasPendingRecovery: Boolean get() = pendingRecoveryState.active

    private fun cancelPendingRecovery() {
        pendingRecovery?.let { mainHandler.removeCallbacks(it) }
        pendingRecovery = null
        pendingRecoveryState.take()
    }

    fun settleRecoveryAsPaused(): Boolean {
        val snap = pendingRecoveryState.take() ?: return false
        pendingRecovery?.let { mainHandler.removeCallbacks(it) }; pendingRecovery = null
        loading = false; playerErrored = false; current = null
        status.resumeAt(snap.resumePosMs)
        exo.stop(); exo.clearMediaItems()
        svc.sessions.releaseResolveWakeLock()
        persist(immediate = true, positionMs = snap.resumePosMs); publish()
        return true
    }

    /** Retargets the pending recovery seek position if the listener seeks during backoff. */
    fun updatePendingRecoveryPosition(positionMs: Long): Boolean {
        val clamped = pendingRecoveryState.updateSeek(positionMs) ?: return false
        status.resumeAt(clamped); persist(immediate = false, positionMs = clamped); publish()
        return true
    }

    fun supersede() { cancelPendingRecovery(); loadJob?.cancel(); loadGen++ }
    fun clearPlayerError() { playerErrored = false }
    fun forgetCurrent() { current = null; loading = false }
    fun handOffRemote(loaded: Loaded) { current = loaded; loading = false }
    fun followRemote(loaded: Loaded) { current = loaded }

    /** ctx's load hands loaded and its source to the player ([PlaybackStreamResolver]). */
    fun handOff(loaded: Loaded, source: MediaSource, startPositionMs: Long) {
        current = loaded
        svc.crossfade.setActiveNormalization(loaded.gainDb, loaded.peak)
        val useManualCrossfade = manualCrossfadePending
        manualCrossfadePending = false
        exo.setMediaSource(source, startPositionMs.coerceAtLeast(0L))
        if (desiredPlaying) {
            if (useManualCrossfade && svc.crossfade.crossfadeMs > 0L) {
                svc.crossfade.armFadeIn(minOf(svc.crossfade.crossfadeMs, FadeCurves.MANUAL_CROSSFADE_CAP_MS), crossfade = true)
            } else svc.crossfade.armFadeIn()
        } else svc.crossfade.snapFull()
        exo.playWhenReady = desiredPlaying
        exo.prepare()
        loading = false
        publish()
    }

    suspend fun resolveForStandby(track: QueueTrack): StandbyResolved? =
        streams.resolveStandbyTrack(track, pq.quality, loadGen + 1L)

    fun acceptCrossfadedTrack(loaded: Loaded, item: MediaItem, lateArtwork: Deferred<String?>?): Long {
        cancelPendingRecovery(); recovery.reset()
        loadJob?.cancel()
        val gen = ++loadGen
        val adopted = loaded.withLoadGen(gen)
        current = adopted; loadReason = LoadReason.AUTO; loading = false; playerErrored = false; replaying = false; manualCrossfadePending = false
        status.clearError(); status.resumeAt(0L)
        if (adopted.artworkPath.isEmpty() && lateArtwork != null) applyLateArtwork(lateArtwork, adopted.ctx, item, adopted.track)
        persist(immediate = true, positionMs = 0L); publish()
        return gen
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

    internal fun resolveStreamForListen(track: QueueTrack): TrackStream = streams.resolveStream(
        track, LoadContext(track.pluginId, track.trackId, track.itemId, pq.quality, BridgeCoordinator.sessionGen(track.pluginId), loadGen),
    )

    internal fun applyLtPrepared(track: QueueTrack?, source: MediaSource?, startPositionMs: Long, playWhenReady: Boolean, isSourcePeer: Boolean) {
        loadJob?.cancel(); val gen = ++loadGen; playerErrored = false; status.clearError(); status.wantPlaying(playWhenReady)
        if (track == null) { loading = false; current = null; exo.stop(); exo.clearMediaItems(); publish(); return }
        svc.updateWakeModeForTrack(track)
        if (source == null) { loading = true; current = null; showPending(track); publish(); return }
        loading = false
        val ctx = LoadContext(track.pluginId, track.trackId, track.itemId, pq.quality, 0L, gen)
        current = Loaded(track, ctx, "", playedReported = !isSourcePeer, started = false)
        exo.setMediaSource(source, startPositionMs.coerceAtLeast(0L))
        exo.playWhenReady = playWhenReady; exo.prepare(); publish()
    }

    internal fun updateLtArtwork(itemId: String, path: String) {
        val now = current ?: return
        if (now.track.itemId != itemId || path.isEmpty() || now.artworkPath == path) return
        now.artworkPath = path
        if (exo.mediaItemCount > 0) runCatching {
            exo.replaceMediaItem(0, exo.getMediaItemAt(0).buildUpon().setMediaMetadata(trackMetadata(now.track, path)).build())
        }
        publish()
    }

    fun playerListener(): Player.Listener = playerEvents

    // ---- loading a track ---------------------------------------------------------------

    fun load(
        itemId: String,
        startPositionMs: Long,
        reason: LoadReason,
        preservePlayedReported: Boolean = false,
    ): Deferred<Unit> {
        cancelPendingRecovery()
        if (reason != LoadReason.RECOVER) recovery.reset()
        loadJob?.cancel()
        val gen = ++loadGen
        pq.moveTo(itemId)
        val track = pq.current() ?: run {
            publish()
            return CompletableDeferred(Unit)
        }
        val quality = pq.quality
        val offline = track.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID
        val remoteMode = track.remoteMode && !offline
        loadReason = reason
        loading = true
        status.clearError()
        playerErrored = false
        replaying = false
        val retiredOld = !remoteMode && reason == LoadReason.USER &&
            svc.crossfade.retireActiveForManualSkip(current, track.pluginId)
        manualCrossfadePending = retiredOld
        if (!retiredOld) {
            svc.crossfade.cancelDecks()
            releaseCurrentRelay()
            releaseCurrentOfflineTree()
        }
        current = null
        svc.remotes.stopRemotePolling()
        svc.remotes.leaveForLoad(remoteMode, track.pluginId)
        if (remoteMode) {
            exo.stop()
            exo.clearMediaItems()
        } else {
            svc.updateWakeModeForTrack(track)
            showPending(track)
            svc.sessions.acquireResolveWakeLock()
        }
        status.resumeAt(startPositionMs.coerceAtLeast(0L))
        persist(immediate = true, positionMs = status.resumePositionMs)
        publish()

        val job = scope.async {
            var recoveryScheduled = false
            try {
                if (offline) {
                    if (gen == loadGen) releaseHeldSession()
                    val ctx = LoadContext(
                        pluginId = TrackDownloader.OFFLINE_PLUGIN_ID, trackId = track.trackId,
                        itemId = track.itemId, quality = quality, sessionGen = 0L, loadGen = gen,
                    )
                    streams.startOffline(track, ctx, startPositionMs)
                    return@async
                }
                svc.sessions.switchSession(track.pluginId, gen)
                val ctx = LoadContext(
                    pluginId = track.pluginId, trackId = track.trackId,
                    itemId = track.itemId, quality = quality,
                    sessionGen = withContext(Dispatchers.IO) { BridgeCoordinator.sessionGen(track.pluginId) },
                    loadGen = gen,
                )
                if (track.remoteMode) {
                    svc.remotes.startRemote(track, ctx, startPositionMs)
                } else {
                    streams.startStream(track, ctx, startPositionMs, preservePlayedReported)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (gen == loadGen) {
                    val code = BridgeCoordinator.codeOf(t)
                    val decision = if (reason == LoadReason.RECOVER) {
                        recovery.onRecoverResolveFailure(code, offline, desiredPlaying)
                    } else {
                        StreamRecoveryPolicy.Decision(false)
                    }
                    releaseHeldSession()
                    if (decision.retry) {
                        recoveryScheduled = true
                        Log.w(TAG, "recovery stream() failed ($code); retrying in ${decision.delayMs}ms")
                        scheduleRecovery(gen, track, startPositionMs, preservePlayedReported, decision.delayMs)
                    } else {
                        loading = false
                        status.setError(t)
                        Log.w(TAG, "loading a track failed (${status.lastErrorCode}): ${status.lastError}")
                        if (reason == LoadReason.AUTO) mainHandler.post { advanceAfterFailure(gen) } else clearPending()
                    }
                    publish()
                }
                throw t
            } finally {
                if (gen == loadGen && !recoveryScheduled) svc.sessions.releaseResolveWakeLock()
            }
        }
        loadJob = job
        return job
    }

    private fun scheduleRecovery(gen: Long, track: QueueTrack, resumePosMs: Long, playedReported: Boolean, delayMs: Long) {
        cancelPendingRecovery()
        val pos = resumePosMs.coerceAtLeast(0L)
        pendingRecoveryState.arm(gen, track.itemId, pos, playedReported)
        status.resumeAt(pos); loading = true; playerErrored = false; status.clearError()
        showPending(track); svc.sessions.acquireResolveWakeLock()
        val task = Runnable {
            pendingRecovery = null
            if (gen != loadGen || svc.destroyed) { pendingRecoveryState.take(); return@Runnable }
            if (!desiredPlaying) { settleRecoveryAsPaused(); return@Runnable }
            val snap = pendingRecoveryState.take() ?: return@Runnable
            load(snap.itemId, snap.resumePosMs, LoadReason.RECOVER, preservePlayedReported = snap.playedReported)
        }
        pendingRecovery = task
        mainHandler.postDelayed(task, delayMs)
    }

    /** Keeps a placeholder timeline while resolving so Media3 retains foreground notification & focus. */
    private fun showPending(track: QueueTrack) {
        val placeholder = MediaItem.Builder().setMediaId(track.itemId).setMediaMetadata(trackMetadata(track, "")).build()
        exo.setMediaSource(PendingMediaSource(placeholder))
        exo.playWhenReady = desiredPlaying
        exo.prepare()
    }

    private fun clearPending() { if (current == null) { exo.stop(); exo.clearMediaItems() } }

    private fun isCurrent(ctx: LoadContext): Boolean =
        if (ctx.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID) ctx.loadGen == loadGen
        else ctx.isCurrent(loadGen, BridgeCoordinator.sessionGen(ctx.pluginId))

    fun stillLoading(ctx: LoadContext): Boolean = ctx.loadGen == loadGen

    fun abandonLoad(ctx: LoadContext) {
        if (ctx.loadGen != loadGen) return
        loading = false; releaseHeldSession(); publish()
    }

    private fun recoverReplay(gen: Long) {
        if (gen != loadGen) return
        replaying = false
        val next = pq.afterReplayFailure()
        if (next == null) {
            Log.w(TAG, "stopped replaying after ${pq.consecutiveErrors} failed attempt(s) in a row")
            status.wantPlaying(false); persist(immediate = true); publish()
            return
        }
        load(next, 0L, LoadReason.AUTO)
    }

    private fun advanceAfterFailure(gen: Long) {
        if (gen != loadGen || svc.listen.active) return
        val next = if (pq.recordAutoFailure()) pq.nextAfterFailure() else null
        if (next == null) {
            Log.w(TAG, "stopped advancing after ${pq.consecutiveErrors} failed track(s) in a row")
            status.wantPlaying(false); clearPending(); persist(immediate = true); publish()
            return
        }
        load(next, 0L, LoadReason.AUTO)
    }

    fun releaseCurrentRelay() { current?.relayInstanceId?.let { VirtualSpawnManager.releaseRelay(it) } }

    fun releaseCurrentOfflineTree() {
        val cur = current ?: return
        val tree = cur.offlineTreeUri ?: return
        cur.offlineTreeUri = null
        TrackDownloader.releaseTreeRef(tree)
    }

    private fun reportPlayed(loaded: Loaded) {
        if (loaded.track.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID || loaded.track.pluginId == "lt" || loaded.playedReported) return
        loaded.playedReported = true
        val t = loaded.track
        PlayerController.background.launch {
            runCatching { BridgeCoordinator.callBlocking(t.pluginId, "played", JSONObject().put("id", t.trackId).toString()) }
                .onFailure { Log.d(TAG, "played() not recorded: ${BridgeCoordinator.describeSanitized(it)}") }
        }
    }

    // ---- the player's events -----------------------------------------------------------

    private inner class PlayerEvents : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED && remote == null && current != null) {
                onTrackEnded()
                return
            }
            if (playbackState == Player.STATE_READY && !AppVisibility.isForeground && exo.isPlaying) {
                svc.crossfade.syncBackgroundWake()
            }
            publish()
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (!AppVisibility.isForeground && exo.isPlaying) svc.crossfade.syncBackgroundWake()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                svc.crossfade.onActivePlayingStarted()
                replaying = false
                recovery.onPlayingStarted(SystemClock.uptimeMillis())
                current?.let {
                    it.started = true
                    pq.resetErrors()
                    reportPlayed(it)
                }
            } else {
                recovery.onPlayingStopped()
                AudioEnergyTap.reset()
                persist(immediate = false)
            }
            publish()
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            svc.crossfade.applyActiveGain()
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            if (playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS) {
                svc.crossfade.cancelDecks()
            }
            publish()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY && svc.listen.active) {
                svc.listen.onLocalAudioNoisyPause()
            }
            if (PlaybackStatus.clearsDesiredPlaying(playWhenReady, reason)) {
                status.wantPlaying(false); svc.crossfade.cancelDecks()
                if (settleRecoveryAsPaused()) return
            }
            publish()
        }

        override fun onPlayerError(error: PlaybackException) {
            val prevCur = current
            val resumePos = if (prevCur != null && !prevCur.started && loadReason == LoadReason.RECOVER) {
                status.resumePositionMs
            } else {
                exo.currentPosition.coerceAtLeast(0L)
            }
            loading = false
            playerErrored = true
            status.setError(
                BridgeCoordinator.sanitizeMessage(
                    error.cause?.message?.let { "${error.errorCodeName}: $it" } ?: error.errorCodeName,
                ),
                MyGoMediaSessionService.playerErrorCode(error.errorCode),
            )
            Log.w(TAG, "playback error (${status.lastErrorCode}): ${status.lastError}")
            persist(immediate = false, positionMs = resumePos)
            releaseCurrentRelay()
            releaseCurrentOfflineTree()
            if (prevCur != null) {
                current = Loaded(
                    prevCur.track, prevCur.ctx, prevCur.artworkPath, prevCur.playedReported,
                    started = prevCur.started, offlineTreeUri = null,
                )
            }
            releaseHeldSession()
            val cur = current
            if (cur != null && (cur.started || loadReason == LoadReason.RECOVER) && remote == null && !svc.listen.active) {
                val httpStatus = StreamRecoveryPolicy.extractHttpStatusCode(error)
                val decision = recovery.onMidTrackError(
                    errorCode = error.errorCode, httpStatusCode = httpStatus,
                    isOffline = cur.track.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID,
                    desiredPlaying = desiredPlaying, nowMs = SystemClock.uptimeMillis(),
                )
                if (decision.retry) {
                    val gen = loadGen
                    Log.i(TAG, "scheduling mid-track recovery #${recovery.attempts} in ${decision.delayMs}ms at ${resumePos}ms")
                    scheduleRecovery(gen, cur.track, resumePos, cur.playedReported, decision.delayMs)
                    publish()
                    return
                }
            }
            publish()
            if (cur != null && !cur.started) {
                val gen = loadGen
                when {
                    replaying -> mainHandler.post { recoverReplay(gen) }
                    loadReason == LoadReason.AUTO -> mainHandler.post { advanceAfterFailure(gen) }
                }
            }
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            publish()
        }
    }

    /** Autonomous end-of-track handler (repeat one / repeat all / off, or room callback). */
    private fun onTrackEnded() {
        if (svc.listen.active) { svc.listen.onLocalTrackEnded(); return }
        val next = pq.next(auto = true)
        val cur = current
        when {
            next == null -> stopAfterQueueEnd()
            next == pq.currentItemId && cur != null -> {
                cur.playedReported = false; cur.started = false; loadReason = LoadReason.AUTO; replaying = true
                exo.seekTo(0L); exo.playWhenReady = true
                if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
                publish()
            }
            else -> load(next, 0L, LoadReason.AUTO)
        }
    }

    private fun stopAfterQueueEnd() {
        status.wantPlaying(false); exo.pause(); releaseCurrentRelay()
        current?.let { current = Loaded(it.track, it.ctx, it.artworkPath, it.playedReported, started = it.started, offlineTreeUri = it.offlineTreeUri) }
        status.resumeAt(0L); persist(immediate = true, positionMs = 0L); releaseHeldSession(); publish()
    }
}

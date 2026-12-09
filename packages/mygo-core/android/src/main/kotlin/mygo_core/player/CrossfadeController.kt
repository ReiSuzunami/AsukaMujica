package mygo_core.player

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.TrackDownloader
import mygo_core.runtime.VirtualSpawnManager
import mygo_core.ui.AppVisibility
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates smooth fade-in/out, loudness normalization, and dual-deck crossfade
 * for [MyGoMediaSessionService] (main thread only; at most one retiring and one standby deck).
 */
@OptIn(UnstableApi::class)
internal class CrossfadeController(private val svc: MyGoMediaSessionService) {
    companion object { private const val TAG = "MyGoCrossfade" }

    var fadeEnabled: Boolean = true; private set
    var crossfadeMs: Long = 0L; private set
    var normalizeEnabled: Boolean = false; private set
    var userVolume: Float = 1f; private set

    private var activeNormLinear: Double = 1.0
    private val activeLoudness = DeckLoudnessEffect()
    private val activeRamp = DeckGainRamp(svc.mainHandler) { applyActiveGain() }
    private var pendingPauseAction: (() -> Unit)? = null
    private var pendingFadeInMs: Long = 0L
    private var pendingFadeInCrossfade: Boolean = false

    private var retiring: RetiringDeck? = null
    private var standby: StandbyDeck? = null
    private var preloadJob: Job? = null
    private var preloadItemId: String = ""
    private var preloadPluginId: String = ""
    private var preloadDownloadId: String = ""
    private var preloadGen: Long = 0L
    private var triggerScheduled = false
    /** Crossfade off: the shared 70% next-track cache warm (this controller's standby deck owns it otherwise). */
    internal val warmer = NextTrackWarmer(svc)

    private val triggerCheck = Runnable {
        triggerScheduled = false
        onPlaybackTick()
    }

    fun hasPendingPause(): Boolean = pendingPauseAction != null

    fun cancelAuxiliaryForPlugin(pluginId: String): Boolean {
        warmer.cancelForPlugin(pluginId)
        var matched = false
        if (preloadPluginId == pluginId || standby?.loaded?.track?.pluginId == pluginId) { cancelPreload(); matched = true }
        if (retiring?.pluginId == pluginId) { cancelRetiring(); matched = true }
        return matched
    }

    fun cancelAuxiliaryForOffline(downloadId: String): Boolean {
        var matched = false
        val st = standby?.loaded?.track
        if (preloadDownloadId == downloadId || (st?.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID && st.trackId == downloadId)) {
            cancelPreload(); matched = true
        }
        if (retiring?.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID && retiring?.downloadId == downloadId) {
            cancelRetiring(); matched = true
        }
        return matched
    }

    // ---- settings -----------------------------------------------------------------------

    fun setFadeEnabled(enabled: Boolean) {
        fadeEnabled = enabled
        if (!enabled) {
            val pendingPause = pendingPauseAction
            pendingPauseAction = null
            if (pendingPause != null) {
                activeRamp.cancel()
                pendingPause.invoke()
                activeRamp.snap(1f)
            } else if (activeRamp.isRunning()) {
                activeRamp.snap(1f)
            }
        }
    }

    fun setCrossfadeMs(ms: Long) {
        val next = FadeCurves.clampCrossfadeMs(ms)
        if (crossfadeMs == next) return
        crossfadeMs = next
        if (next <= 0L) { cancelPreload(); warmer.evaluate() } else { onPlaybackTick(); syncBackgroundWake() }
    }

    fun setNormalizeEnabled(enabled: Boolean) {
        if (normalizeEnabled != enabled) { normalizeEnabled = enabled; applyActiveGain() }
    }

    fun setUserVolume(volume: Double) {
        userVolume = volume.coerceIn(0.0, 1.0).toFloat()
        applyActiveGain()
        retiring?.let { r -> r.player.volume = (userVolume * r.normScale * r.ramp.level).coerceIn(0f, 1f) }
    }

    fun setActiveNormalization(gainDb: Double, peak: Double) {
        activeNormLinear = LoudnessNormalizer.computeGain(gainDb, peak); applyActiveGain()
    }

    fun resetActiveNormalization() { activeNormLinear = 1.0; applyActiveGain() }

    private fun normSplitFor(linearGain: Double): LoudnessNormalizer.GainSplit =
        if (normalizeEnabled) LoudnessNormalizer.splitGain(linearGain) else LoudnessNormalizer.GainSplit(1f, 0)

    private fun hasPendingSwap(curPid: String, nextPid: String): Boolean =
        BridgeCoordinator.pluginHasPendingSwap(curPid) || BridgeCoordinator.pluginHasPendingSwap(nextPid)

    private fun releaseDeckResources(player: ExoPlayer?, relayId: Long?, offlineTreeUri: String?, sessionToken: String?) {
        player?.let { runCatching { it.stop(); it.release() } }
        relayId?.let { VirtualSpawnManager.releaseRelay(it) }
        offlineTreeUri?.let { TrackDownloader.releaseTreeRef(it) }
        svc.sessions.releaseAuxiliary(sessionToken)
    }

    fun applyActiveGain() {
        if (svc.destroyed || !svc.isPlayerInitialized()) return
        val split = normSplitFor(activeNormLinear)
        svc.exo.volume = (userVolume * split.exoScale * activeRamp.level).coerceIn(0f, 1f)
        activeLoudness.apply(svc.exo.audioSessionId, split.boostMillibels)
    }

    /** Arms a deferred fade-in at 0 gain until ExoPlayer actually starts audible playback. */
    fun armFadeIn(durationMs: Long = FadeCurves.PLAY_FADE_IN_MS, crossfade: Boolean = false) {
        pendingPauseAction = null
        if ((crossfade && durationMs > 0L) || (fadeEnabled && durationMs > 0L)) {
            pendingFadeInMs = durationMs
            pendingFadeInCrossfade = crossfade
            activeRamp.snap(0f)
        } else {
            pendingFadeInMs = 0L
            pendingFadeInCrossfade = false
            activeRamp.snap(1f)
        }
    }

    /** Fires any armed start fade once ExoPlayer transitions into audible playback. */
    fun onActivePlayingStarted() {
        val ms = pendingFadeInMs
        if (ms <= 0L) return
        val cf = pendingFadeInCrossfade
        pendingFadeInMs = 0L
        pendingFadeInCrossfade = false
        fadeInOnPlay(durationMs = ms, crossfade = cf)
    }

    /** Starts active fade-in when playback begins or resumes, cancelling any pending pause fade. */
    fun fadeInOnPlay(durationMs: Long = FadeCurves.PLAY_FADE_IN_MS, crossfade: Boolean = false) {
        pendingPauseAction = null
        pendingFadeInMs = 0L
        pendingFadeInCrossfade = false
        if (crossfade && durationMs > 0L) {
            activeRamp.start(from = 0f, to = 1f, durationMs = durationMs, curve = DeckGainRamp.Curve.EQUAL_POWER_IN)
        } else if (fadeEnabled) {
            val from = if (activeRamp.isRunning()) activeRamp.level else 0f
            activeRamp.start(from = from, to = 1f, durationMs = durationMs, curve = DeckGainRamp.Curve.COSINE)
        } else {
            activeRamp.snap(1f)
        }
    }

    /** Smoothly fades out active playback before calling [commitPause]. */
    fun fadeOutAndPause(commitPause: () -> Unit) {
        pendingFadeInMs = 0L
        pendingFadeInCrossfade = false
        cancelDecks()
        if (!fadeEnabled || !svc.exo.isPlaying) {
            pendingPauseAction = null
            activeRamp.snap(1f)
            commitPause()
            return
        }
        pendingPauseAction = commitPause
        activeRamp.start(
            from = activeRamp.level,
            to = 0f,
            durationMs = FadeCurves.PAUSE_FADE_OUT_MS,
            curve = DeckGainRamp.Curve.COSINE,
        ) {
            val action = pendingPauseAction
            pendingPauseAction = null
            action?.invoke()
            activeRamp.snap(1f)
        }
    }

    fun snapFull() {
        pendingPauseAction = null
        pendingFadeInMs = 0L
        pendingFadeInCrossfade = false
        activeRamp.snap(1f)
    }

    // ---- manual skip crossfade ----------------------------------------------------------

    /**
     * Moves the currently playing [svc.exo] to the retiring deck and hands [svc] a fresh
     * primary [ExoPlayer] when manual crossfade is enabled and no pending hot-swap blocks it.
     * Returns true if the current track's relay/offlineTree/session ownership transferred to [retiring].
     */
    fun retireActiveForManualSkip(current: Loaded?, nextPluginId: String): Boolean {
        cancelDecks()
        if (svc.listen.active || crossfadeMs <= 0L || current == null || !svc.exo.isPlaying || svc.remotes.remote != null) {
            return false
        }
        if (hasPendingSwap(current.track.pluginId, nextPluginId)) return false
        val fadeMs = minOf(crossfadeMs, FadeCurves.MANUAL_CROSSFADE_CAP_MS)
        val outgoing = svc.exo
        val fresh = svc.buildExoPlayer(handleAudioFocus = false, wakeMode = C.WAKE_MODE_LOCAL)
        val deck = startRetiringDeck(outgoing, current, fadeMs)
        svc.sessions.detachActiveForRetiring { detached ->
            svc.mainHandler.post { attachRetiringSessionToken(deck, detached) }
        }
        svc.swapActivePlayer(fresh, takeAudioFocus = true)
        return true
    }

    // ---- auto-next pre-resolution & overlap crossfade -----------------------------------

    fun onPlaybackTick() {
        warmer.evaluate()
        if (svc.destroyed || !svc.isPlayerInitialized() || svc.listen.active) return
        val cur = svc.loader.current ?: return
        if (svc.remotes.remote != null || svc.loader.loading || pendingPauseAction != null) return

        val nextId = svc.pq.next(auto = true)
        val duration = svc.exo.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: cur.track.durationMs
        val pos = svc.exo.currentPosition.coerceAtLeast(0L)
        val ready = standby?.let { it.loaded.track.itemId == nextId && it.ready && !it.failed } == true

        when (
            CrossfadePolicy.evaluate(
                crossfadeMs = crossfadeMs,
                durationMs = duration,
                positionMs = pos,
                playing = svc.exo.isPlaying,
                remoteMode = false,
                hasNextTrack = nextId != null,
                standbyReady = ready,
                desiredPlaying = svc.status.desiredPlaying,
            )
        ) {
            CrossfadePolicy.Action.NONE -> {
                if (standby != null && standby?.loaded?.track?.itemId != nextId) cancelPreload()
                if (!AppVisibility.isForeground) syncBackgroundWake()
            }
            CrossfadePolicy.Action.PRELOAD -> {
                if (nextId != null) ensurePreload(nextId)
                scheduleExactTrigger(duration, pos, ready)
            }
            CrossfadePolicy.Action.TRIGGER -> {
                if (nextId != null) triggerAutoCrossfade(nextId)
            }
        }
    }

    fun cancelScheduledWake() {
        warmer.cancelWake()
        svc.mainHandler.removeCallbacks(triggerCheck)
        triggerScheduled = false
    }

    /** Arms one exact delayed wake for background crossfade (zero 1 s polling). */
    fun syncBackgroundWake() {
        cancelScheduledWake()
        warmer.evaluate()
        if (svc.listen.active || AppVisibility.isForeground || crossfadeMs <= 0L || svc.destroyed || !svc.isPlayerInitialized()) return
        val cur = svc.loader.current ?: return
        if (svc.remotes.remote != null || svc.loader.loading || pendingPauseAction != null) return
        val nextId = svc.pq.next(auto = true)
        val duration = svc.exo.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: cur.track.durationMs
        val pos = svc.exo.currentPosition.coerceAtLeast(0L)
        val preStarted = nextId != null && (preloadItemId == nextId || standby?.loaded?.track?.itemId == nextId)
        val ready = nextId != null && standby?.let { it.loaded.track.itemId == nextId && it.ready && !it.failed } == true
        val delayMs = CrossfadePolicy.nextWakeDelayMs(
            crossfadeMs, duration, pos, svc.exo.isPlaying, remoteMode = false,
            hasNextTrack = nextId != null, preloadStarted = preStarted, standbyReady = ready,
            desiredPlaying = svc.status.desiredPlaying,
        ) ?: return
        triggerScheduled = true
        svc.mainHandler.postDelayed(triggerCheck, delayMs)
    }

    private fun scheduleExactTrigger(durationMs: Long, positionMs: Long, standbyReady: Boolean) {
        if (triggerScheduled || crossfadeMs <= 0L) return
        val untilTrigger = (durationMs - positionMs - crossfadeMs).coerceAtLeast(0L)
        if (untilTrigger <= 0L) return
        val shouldSchedule = if (AppVisibility.isForeground) untilTrigger <= 2_500L else standbyReady
        if (shouldSchedule) {
            triggerScheduled = true
            svc.mainHandler.postDelayed(triggerCheck, untilTrigger)
        }
    }

    private fun ensurePreload(nextItemId: String) {
        if (preloadItemId == nextItemId && (preloadJob?.isActive == true || standby?.loaded?.track?.itemId == nextItemId)) {
            return
        }
        cancelPreload()
        val curPlugin = svc.loader.current?.track?.pluginId.orEmpty()
        val nextTrack = svc.pq.item(nextItemId) ?: return
        if (nextTrack.remoteMode) return
        // Staged hot-updates need a clean drop-to-zero session boundary (normal track-end load).
        if (hasPendingSwap(curPlugin, nextTrack.pluginId)) return

        val gen = ++preloadGen
        preloadItemId = nextItemId
        preloadPluginId = nextTrack.pluginId
        preloadDownloadId = if (nextTrack.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID) nextTrack.trackId else ""
        preloadJob = svc.scope.launch {
            var player: ExoPlayer? = null
            var relay: Long? = null
            var tree: String? = null
            val retainedRef = AtomicReference<String?>(null)
            var kept = false
            try {
                svc.sessions.retainAuxiliary(nextTrack.pluginId) { retainedRef.set(it) }
                if (svc.destroyed || gen != preloadGen || preloadItemId != nextItemId) return@launch
                val resolved = svc.loader.resolveForStandby(nextTrack) ?: return@launch
                relay = resolved.loaded.relayInstanceId
                tree = resolved.loaded.offlineTreeUri
                if (svc.destroyed || gen != preloadGen || preloadItemId != nextItemId) return@launch

                val p = svc.buildExoPlayer(handleAudioFocus = false, wakeMode = C.WAKE_MODE_LOCAL)
                player = p
                p.volume = 0f
                val deck = StandbyDeck(resolved.loaded, p, resolved.item, resolved.lateArtwork, retainedRef.get())
                p.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (gen != preloadGen || standby !== deck) return
                        if (playbackState == Player.STATE_READY) {
                            deck.ready = true
                            onPlaybackTick()
                        }
                    }

                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        if (gen != preloadGen || standby !== deck) return
                        deck.failed = true
                        Log.d(TAG, "standby preload failed: ${error.errorCodeName}")
                    }
                })
                p.setMediaSource(resolved.source, 0L)
                p.playWhenReady = false
                p.prepare()
                standby = deck
                kept = true
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.d(TAG, "standby resolve skipped: ${t.javaClass.simpleName}")
            } finally {
                if (!kept) releaseDeckResources(player, relay, tree, retainedRef.getAndSet(null))
            }
        }
    }

    private fun triggerAutoCrossfade(expectedItemId: String) {
        val next = standby ?: return
        if (next.loaded.track.itemId != expectedItemId || !next.ready || next.failed) return
        if (!svc.status.desiredPlaying || pendingPauseAction != null) return
        val outgoing = svc.exo
        val outgoingLoaded = svc.loader.current
        if (outgoingLoaded == null || !outgoing.isPlaying) return

        val nextPid = next.loaded.track.pluginId
        val staleGen = nextPid != TrackDownloader.OFFLINE_PLUGIN_ID &&
            BridgeCoordinator.sessionGen(nextPid) != next.loaded.ctx.sessionGen
        if (staleGen || hasPendingSwap(outgoingLoaded.track.pluginId, nextPid)) {
            cancelPreload()
            return
        }

        // Detach standby ownership before mutating queue/players.
        standby = null
        clearPreloadTracking(cancelJob = false)
        cancelRetiring()

        // 1. Move outgoing deck to retiring (releases audio focus listener first!).
        val retiringDeck = startRetiringDeck(outgoing, outgoingLoaded, crossfadeMs)

        // 2. Promote pre-buffered standby deck to active player and transfer session tokens atomically.
        svc.pq.moveTo(next.loaded.track.itemId)
        svc.swapActivePlayer(next.player, takeAudioFocus = true)
        setActiveNormalization(next.loaded.gainDb, next.loaded.peak)
        activeRamp.snap(0f)
        val newGen = svc.loader.acceptCrossfadedTrack(next.loaded, next.item, next.lateArtwork)
        val standbyToken = next.heldSessionPluginId
        next.heldSessionPluginId = null
        svc.sessions.transferAndAdoptForCrossfade(standbyToken, newGen) { detached ->
            svc.mainHandler.post { attachRetiringSessionToken(retiringDeck, detached) }
        }
        svc.exo.playWhenReady = true
        svc.exo.play()
        fadeInOnPlay(durationMs = crossfadeMs, crossfade = true)
    }

    private fun attachRetiringSessionToken(deck: RetiringDeck, token: String?) {
        if (token.isNullOrEmpty()) return
        if (deck.released || svc.destroyed) {
            svc.sessions.releaseAuxiliary(token)
        } else {
            deck.heldSessionPluginId = token
        }
    }

    private fun startRetiringDeck(outgoing: ExoPlayer, loaded: Loaded, fadeMs: Long): RetiringDeck {
        val normSplit = normSplitFor(LoudnessNormalizer.computeGain(loaded.gainDb, loaded.peak))
        val retiringFx = DeckLoudnessEffect()
        retiringFx.apply(outgoing.audioSessionId, normSplit.boostMillibels)
        svc.detachFromActivePlayer(outgoing)
        runCatching { outgoing.setWakeMode(C.WAKE_MODE_NONE) }
        runCatching { outgoing.setAudioAttributes(svc.mediaAudioAttributes(), false) }
        val startVol = activeRamp.level
        var holder: RetiringDeck? = null
        val ramp = DeckGainRamp(svc.mainHandler) { lvl ->
            outgoing.volume = (userVolume * normSplit.exoScale * lvl).coerceIn(0f, 1f)
        }
        val deck = RetiringDeck(
            pluginId = loaded.track.pluginId,
            downloadId = if (loaded.track.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID) loaded.track.trackId else "",
            player = outgoing,
            relayInstanceId = loaded.relayInstanceId,
            offlineTreeUri = loaded.offlineTreeUri,
            normScale = normSplit.exoScale,
            loudness = retiringFx,
            ramp = ramp,
        )
        holder = deck
        retiring = deck
        ramp.start(from = startVol, to = 0f, durationMs = fadeMs, curve = DeckGainRamp.Curve.EQUAL_POWER_OUT) {
            if (retiring === holder) releaseRetiring(deck)
        }
        return deck
    }

    private fun releaseRetiring(deck: RetiringDeck) {
        if (retiring === deck) retiring = null
        deck.released = true
        deck.ramp.cancel()
        deck.loudness.release()
        val tok = deck.heldSessionPluginId
        deck.heldSessionPluginId = null
        releaseDeckResources(deck.player, deck.relayInstanceId, deck.offlineTreeUri, tok)
    }

    private fun clearPreloadTracking(cancelJob: Boolean) {
        if (cancelJob) preloadJob?.cancel()
        preloadJob = null; preloadItemId = ""; preloadPluginId = ""; preloadDownloadId = ""
        cancelScheduledWake()
    }

    fun cancelPreload() {
        preloadGen++
        clearPreloadTracking(cancelJob = true)
        val s = standby ?: return
        standby = null
        s.lateArtwork?.cancel()
        val tok = s.heldSessionPluginId; s.heldSessionPluginId = null
        releaseDeckResources(s.player, s.loaded.relayInstanceId, s.loaded.offlineTreeUri, tok)
    }

    fun cancelRetiring() { retiring?.let { releaseRetiring(it) } }
    fun cancelDecks() { cancelPreload(); cancelRetiring(); warmer.cancel() }

    fun onSeek() {
        cancelDecks(); warmer.evaluate()
        if (pendingPauseAction == null && pendingFadeInMs <= 0L && activeRamp.level < 1f) activeRamp.snap(1f)
    }

    fun onSeekOrQueueChanged() { cancelPreload(); syncBackgroundWake() }

    fun release() {
        pendingPauseAction = null; pendingFadeInMs = 0L; pendingFadeInCrossfade = false
        activeRamp.cancel(); activeLoudness.release()
        cancelDecks()
    }
}

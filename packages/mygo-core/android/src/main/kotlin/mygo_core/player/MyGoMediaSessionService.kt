package mygo_core.player

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull
import mygo_core.QueueSnapshot
import mygo_core.QueueTrack
import mygo_core.R
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.TrackDownloader

/**
 * The process-wide player: owns ExoPlayer, the MediaSession, the queue
 * ([PlayQueue]: entries with stable itemIds, the play order, repeat and
 * shuffle), live stream() resolution, played() reports and PlaybackRemote
 * polling, so lockscreen / notification / Bluetooth / Android Auto controls
 * keep working (and the next track's stream is resolved) with no AsukaActivity
 * alive.
 *
 * ExoPlayer holds only the current track (stream URLs expire, so the next one
 * is resolved when it is reached) and never repeats or shuffles anything
 * itself: [QueuePlayer] answers repeat / shuffle / next / previous from the
 * service's queue, so every controller changes the service's state.
 *
 * Each load captures one immutable [LoadContext] ([PlaybackStreamLoader]). A
 * new session generation (sign-in, a setting) never cuts the playing track;
 * sign-out, uninstall and a clean-reset install stop the plugin's playback
 * explicitly ([stopPluginPlayback]). The queue state is persisted and
 * hydrated by [PlaybackStatePublisher], so a cold start shows the last track
 * and a media button resumes it ([SessionCallback.onPlaybackResumption]).
 *
 * This class keeps the lifecycle and the main-thread command facade; each
 * piece of state has one owner, changed only through that owner's methods:
 * the load and current track ([PlaybackStreamLoader]), the remote device
 * ([PlaybackRemoteController]), the held engine session and resolve wake lock
 * ([PlaybackSessionHolder]), the listener status ([PlaybackStatus]) and the
 * published state, ticker and persistence ([PlaybackStatePublisher]).
 *
 * Every field below is touched on the main thread only, except where noted.
 */
@OptIn(UnstableApi::class)
class MyGoMediaSessionService : MediaSessionService() {
    companion object {
        private const val TAG = "MyGoPlayer"
        private const val PREVIOUS_RESTARTS_AFTER_MS = 3_000L
        /** How long stopping a plugin's playback waits for the remote device's pause. */
        private const val REMOTE_PAUSE_WAIT_MS = 2_000L
        const val STATE_FILE = "mygo_queue_state.json"
        /** The playback notification's channel (named, low importance, public on the lock screen). */
        const val NOTIFICATION_CHANNEL_ID = "mygo_playback"

        @Volatile
        internal var instance: MyGoMediaSessionService? = null
            private set

        /**
         * The index in a dispatched slice (its [trackIds]) of the track a
         * remote device now reports, searched forward from just after the one
         * it played ([current]), then from the start; -1 when it isn't in the
         * slice. Positional, so the same trackId queued twice maps to the
         * entry the device really reached.
         */
        fun remoteFollow(trackIds: List<String>, current: Int, trackId: String): Int {
            if (trackId.isEmpty()) return -1
            val from = (current + 1).coerceIn(0, trackIds.size)
            for (i in from until trackIds.size) if (trackIds[i] == trackId) return i
            for (i in 0 until from) if (trackIds[i] == trackId) return i
            return -1
        }

        /** Only the system, trusted controllers (Bluetooth, SystemUI, Auto) and this app may connect. */
        fun controllerAllowed(isTrusted: Boolean, uid: Int, myUid: Int): Boolean = isTrusted || uid == myUid

        /** PlaybackState.errorCode of a player error: network / HTTP failures are "unavailable". */
        fun playerErrorCode(errorCode: Int): String =
            if (errorCode in 2000..2999) "unavailable" else BridgeCoordinator.CODE_INTERNAL

        fun repeatToPlayer(mode: String): Int = when (mode) {
            PlayQueue.REPEAT_ONE -> Player.REPEAT_MODE_ONE
            PlayQueue.REPEAT_ALL -> Player.REPEAT_MODE_ALL
            else -> Player.REPEAT_MODE_OFF
        }

        fun repeatFromPlayer(mode: Int): String = when (mode) {
            Player.REPEAT_MODE_ONE -> PlayQueue.REPEAT_ONE
            Player.REPEAT_MODE_ALL -> PlayQueue.REPEAT_ALL
            else -> PlayQueue.REPEAT_OFF
        }
    }

    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val mainHandler = Handler(Looper.getMainLooper())

    /** Set first thing in [onDestroy]: a command posted before then must not touch released players. */
    @Volatile
    internal var destroyed = false
        private set

    internal lateinit var exo: ExoPlayer
        private set
    private lateinit var sessionHost: ServiceSessionPlayerHost
    private lateinit var queuePlayer: QueuePlayer
    private var session: MediaSession? = null

    internal val pq = PlayQueue()
    internal val status = PlaybackStatus()
    /** A user pause while onPlaybackResumption resolved wins over Media3's play() after it. */
    internal val resumption = ResumptionGate()

    // The state owners, created after scope and pq (the remote queue sync captures scope).
    internal val sessions = PlaybackSessionHolder(this) { loader.loadGen }
    internal val publisher = PlaybackStatePublisher(this)
    internal val loader = PlaybackStreamLoader(this)
    internal val remotes = PlaybackRemoteController(this)
    internal val crossfade = CrossfadeController(this)
    internal val likeController = NotificationLikeController(this)
    private val queueCommands = PlaybackQueueCommands(this)

    internal fun isPlayerInitialized(): Boolean = this::exo.isInitialized
    internal fun mediaSession(): MediaSession? = session
    internal fun mediaAudioAttributes(): AudioAttributes = mygoMediaAudioAttributes()

    internal fun buildExoPlayer(handleAudioFocus: Boolean): ExoPlayer =
        buildMyGoExoPlayer(this, handleAudioFocus) { it === exo }

    internal fun detachFromActivePlayer(player: ExoPlayer) {
        player.removeListener(loader.playerListener())
    }

    internal fun swapActivePlayer(next: ExoPlayer, takeAudioFocus: Boolean) {
        exo = next
        next.setAudioAttributes(mediaAudioAttributes(), takeAudioFocus)
        next.addListener(loader.playerListener())
        queuePlayer = QueuePlayer(next, sessionHost)
        session?.setPlayer(queuePlayer)
        likeController.applySessionButton()
    }

    // ---- lifecycle -------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        BridgeCoordinator.attach(this)
        publisher.openStore(filesDir)
        // Our channel exists (public on the lock screen) before Media3 posts
        // anything: the provider only creates one when it is missing.
        ensurePlaybackChannel(this)
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelId(NOTIFICATION_CHANNEL_ID)
                .setChannelName(R.string.mygo_playback_channel_name)
                .build()
                .apply { setSmallIcon(R.drawable.ic_mygo_media_notification) },
        )
        exo = buildExoPlayer(handleAudioFocus = true)
        exo.addListener(loader.playerListener())
        PlayerController.hydrateAudioSettings(this)
        crossfade.setFadeEnabled(PlayerController.fadeEnabled)
        crossfade.setCrossfadeMs(PlayerController.crossfadeMs)
        crossfade.setNormalizeEnabled(PlayerController.normalizeEnabled)
        sessionHost = ServiceSessionPlayerHost(this)
        queuePlayer = QueuePlayer(exo, sessionHost)
        val builder = MediaSession.Builder(this, queuePlayer).setCallback(SessionCallback(sessionHost))
        launchIntent(this)?.let { builder.setSessionActivity(it) }
        session = builder.build()
        instance = this
        // Before the first publish (the MiniPlayer shows the last track) and
        // before any appendToQueue (which must extend it, not replace it).
        publisher.ensureHydrated()
        likeController.applySessionButton()
        publisher.publish()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        if (controllerAllowed(controllerInfo.isTrusted, controllerInfo.uid, Process.myUid())) session else null

    /**
     * The app was swiped away from Recents: active (or resolving) local
     * playback keeps running in the foreground, as does a remote device's;
     * anything else (paused, stopped, ended, nothing loaded) stops the service.
     * The UI's MediaController is let go first, or its binding would keep the
     * stopped service alive.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (remotes.remote != null) return
        val idle = !exo.playWhenReady ||
            exo.mediaItemCount == 0 ||
            exo.playbackState == Player.STATE_ENDED ||
            exo.playbackState == Player.STATE_IDLE
        if (!idle) return
        PlayerController.releaseController()
        // Players are already paused here; this also ends Media3's
        // user-engaged foreground grace period before stopSelf().
        pauseAllPlayersAndStopSelf()
    }

    /**
     * Reposts the playback notification (e.g. right after POST_NOTIFICATIONS
     * was granted, so the shade and lock-screen player appear without a track
     * change). Main thread (posts itself there otherwise); never throws.
     *
     * Goes through [triggerNotificationUpdate]: calling onUpdateNotification
     * directly only flags Media3's default hook and posts nothing.
     */
    internal fun refreshNotification() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { refreshNotification() }
            return
        }
        if (session == null || !this::exo.isInitialized) return
        if (loader.current == null && !loader.loading && exo.mediaItemCount == 0) return
        runCatching { triggerNotificationUpdate() }
            .onFailure { Log.w(TAG, "notification not refreshed: ${it.javaClass.simpleName}") }
    }

    override fun onDestroy() {
        destroyed = true
        instance = null
        publisher.persist(immediate = true)
        publisher.release()
        crossfade.release()
        likeController.release()
        AudioEnergyTap.reset()
        loader.supersede() // an in-flight load must not retain a session after this
        remotes.stopRemotePolling()
        sessions.releaseResolveWakeLock()
        scope.cancel()
        session?.release()
        session = null
        exo.release()
        loader.releaseCurrentRelay()
        loader.releaseCurrentOfflineTree()
        sessions.releaseHeldSession()
        // Not a fresh PlaybackState(): its queueVersion 0 would read as a queue
        // change and make the UI's queue sync rebind (restart) this service at
        // once. The queue stays resumable; only playing / loading are over.
        PlayerController.publish(PlayerController.currentState().copy(playing = false, loading = false))
        super.onDestroy()
    }

    /** Where the current entry is: the device's, the player's, else where it resumes. */
    internal fun currentPosition(): Long = remotes.remote?.positionMs
        ?: if (loader.current != null && this::exo.isInitialized) exo.currentPosition.coerceAtLeast(0L) else status.resumePositionMs

    /** The session's next / previous commands follow the queue ([PlaybackStatePublisher.publish]). */
    internal fun refreshQueueCommands() {
        if (this::queuePlayer.isInitialized) queuePlayer.refreshCommands()
    }

    // ---- commands (main thread) ---------------------------------------------------

    /** Replaces the queue and starts startIndex; completes once it plays (or fails). */
    internal fun setQueue(tracks: List<QueueTrack>, startIndex: Int, quality: String): Deferred<Unit> =
        queueCommands.setQueue(tracks, startIndex, quality)

    /** Inserts track right after the current entry (display order and play order); its entry. */
    internal fun enqueueNext(track: QueueTrack): QueueTrack = queueCommands.enqueueNext(track)

    /** Inserts track at display index (clamped) in the (hydrated) queue, e.g. a removal's undo; its entry. */
    internal fun insertAt(track: QueueTrack, index: Int): QueueTrack = queueCommands.insertAt(track, index)

    /** Appends tracks after the (hydrated) queue; their entries. */
    internal fun append(tracks: List<QueueTrack>): List<QueueTrack> = queueCommands.append(tracks)

    /**
     * Removes itemId. A non-current entry goes without touching playback; the
     * current one hands over to the entry after it (loaded only if something
     * was loaded or loading), or playback stops when nothing follows. Null
     * when itemId isn't queued, else the load (or a completed one).
     */
    internal fun remove(itemId: String): Deferred<Unit>? = queueCommands.remove(itemId)

    /** Plays the entry itemId (exactly that entry, even when its trackId is queued twice). */
    internal fun playItem(itemId: String): Deferred<Unit>? = queueCommands.playItem(itemId)

    /**
     * A MiniPlayer queue step ([PlayQueue.step]): desiredPlaying is left as it
     * is (a step while paused stays paused) and there is no 3-second restart
     * rule ([skipPrev] keeps it for transport and notification controls). The
     * move is committed and published before this returns (load() moves the
     * queue, persists and publishes synchronously, then resolves in the
     * background); nothing here waits for the load. The selected itemId, ""
     * for a boundary no-op, null when the explicit itemId isn't queued.
     */
    internal fun stepQueue(delta: Int, itemId: String): String? = queueCommands.stepQueue(delta, itemId)

    internal fun queueSnapshot(): QueueSnapshot = queueCommands.queueSnapshot()

    internal fun play() {
        resumption.onUserPlay()
        val r = remotes.liveRemote()
        status.wantPlaying(true)
        if (r != null) {
            remotes.resume(r)
            return
        }
        val entry = pq.currentItemId
        when {
            // Resolving: it starts once ready (desiredPlaying); the placeholder keeps the session playing meanwhile.
            loader.loadJob?.isActive == true -> if (loader.current == null && exo.mediaItemCount > 0) exo.playWhenReady = true
            loader.current == null && entry.isNotEmpty() -> loader.load(entry, status.resumePositionMs, LoadReason.USER)
            // The stream failed (often an expired URL): resolve it afresh where it stopped.
            loader.playerErrored && entry.isNotEmpty() -> loader.load(entry, exo.currentPosition.coerceAtLeast(0L), LoadReason.USER)
            // After the queue's end the session was released: resolve afresh.
            exo.playbackState == Player.STATE_ENDED && entry.isNotEmpty() -> loader.load(entry, 0L, LoadReason.USER)
            exo.playbackState == Player.STATE_IDLE && loader.current != null -> {
                crossfade.armFadeIn()
                exo.prepare()
                exo.play()
            }
            else -> {
                if (!exo.isPlaying || crossfade.hasPendingPause()) crossfade.fadeInOnPlay()
                exo.play()
            }
        }
    }

    internal fun pause() {
        resumption.onPause()
        status.wantPlaying(false)
        val r = remotes.liveRemote()
        if (r != null) {
            remotes.pause(r)
            return
        }
        crossfade.fadeOutAndPause {
            if (!destroyed && !status.desiredPlaying) {
                exo.pause()
                publisher.persist(immediate = false)
            }
        }
    }

    internal fun seekTo(positionMs: Long) {
        crossfade.onSeek()
        val r = remotes.liveRemote()
        if (r != null) {
            remotes.seekTo(r, positionMs)
            return
        }
        if (loader.current == null) {
            // Nothing loaded (cold start): where play() will start.
            status.resumeAt(positionMs.coerceAtLeast(0L))
            publisher.persist(immediate = false)
            publisher.publish()
            return
        }
        exo.seekTo(positionMs.coerceAtLeast(0L))
        publisher.persist(immediate = false)
    }

    internal fun setVolume(volume: Double) {
        val v = volume.coerceIn(0.0, 1.0)
        val r = remotes.liveRemote()
        if (r != null) {
            remotes.setVolume(r, v)
            return
        }
        crossfade.setUserVolume(v)
    }

    internal fun setFadeEnabled(enabled: Boolean) = crossfade.setFadeEnabled(enabled)
    internal fun setCrossfadeMs(ms: Long) = crossfade.setCrossfadeMs(ms)
    internal fun setNormalizeEnabled(enabled: Boolean) = crossfade.setNormalizeEnabled(enabled)
    internal fun syncLikedState(pluginId: String, trackId: String, liked: Boolean, known: Boolean) =
        likeController.syncFromUi(pluginId, trackId, liked, known)

    internal fun skipNext(): Deferred<Unit> {
        val next = pq.next(auto = false) ?: return CompletableDeferred(Unit)
        pq.resetErrors()
        return loader.load(next, 0L, LoadReason.USER)
    }

    internal fun skipPrev(): Deferred<Unit> {
        if (remotes.remote == null && loader.current != null && exo.currentPosition > PREVIOUS_RESTARTS_AFTER_MS) {
            crossfade.onSeek()
            exo.seekTo(0L)
            return CompletableDeferred(Unit)
        }
        val prev = pq.previous()
        if (prev != null) {
            pq.resetErrors()
            return loader.load(prev, 0L, LoadReason.USER)
        }
        if (remotes.remote == null) { crossfade.onSeek(); exo.seekTo(0L) } else seekTo(0L)
        return CompletableDeferred(Unit)
    }

    /** "off" | "all" | "one"; anything else is ignored. */
    internal fun setRepeatMode(mode: String) = applyUnifiedPlayMode(pq.shuffle, mode)

    /** Shuffle on (a new order starting at the current entry) or off; the current track keeps playing. */
    internal fun setShuffle(enabled: Boolean) = applyUnifiedPlayMode(enabled, pq.repeatMode)

    internal fun applyUnifiedPlayMode(shuffle: Boolean, repeatMode: String) {
        val repeatChanged = pq.repeatMode != repeatMode && pq.setRepeat(repeatMode)
        val shuffleChanged = pq.shuffle != shuffle
        if (shuffleChanged) pq.setShuffle(shuffle)
        if (!repeatChanged && !shuffleChanged) return
        crossfade.onSeekOrQueueChanged()
        publisher.persist(immediate = true)
        if (repeatChanged) queuePlayer.repeatModeChanged()
        if (shuffleChanged) queuePlayer.shuffleModeChanged()
        remotes.syncRemoteQueue()
        likeController.applySessionButton()
        publisher.publish()
    }

    /** The quality for the next loads (the playing track keeps its stream). */
    internal fun setQuality(quality: String) = queueCommands.setQuality(quality)

    /**
     * Stops playback, forgets the current track and releases the engine
     * session (the queue is kept); the remote device's pause (when one was
     * playing) and the release, to wait for.
     */
    internal fun stopAll(): Pair<Job?, Job> {
        status.resumeAt(currentPosition())
        publisher.persist(immediate = true, positionMs = status.resumePositionMs)
        val pendingRemoteLoad = loader.loadJob?.takeIf { it.isActive && pq.current()?.remoteMode == true }
        loader.supersede()
        remotes.cancelQueueSync()
        remotes.stopRemotePolling()
        // If remotePlay is still in-flight (before remote is assigned), loadJob's NonCancellable
        // block sends the compensating remotePause once loadGen advances; wait for it too.
        val paused = remotes.detach() ?: pendingRemoteLoad
        status.wantPlaying(false)
        crossfade.cancelDecks()
        crossfade.resetActiveNormalization()
        crossfade.snapFull()
        AudioEnergyTap.reset()
        loader.clearPlayerError()
        exo.stop()
        exo.clearMediaItems()
        loader.releaseCurrentRelay()
        loader.releaseCurrentOfflineTree()
        loader.forgetCurrent()
        sessions.releaseResolveWakeLock()
        val released = sessions.releaseHeldSession()
        publisher.publish()
        return paused to released
    }

    /**
     * Stops pluginId's playback (local, loading or a remote device), showing
     * reason ("Signed out": errorCode "signIn"), and waits until a remote
     * device's pause was sent (bounded: [REMOTE_PAUSE_WAIT_MS]) and its engine
     * session is released; another plugin's playback is left alone. With
     * nothing of pluginId's playing, a release already under way is still
     * waited for (the engine refuses to change a plugin whose session is held).
     */
    internal suspend fun stopPluginPlayback(pluginId: String, reason: String) {
        crossfade.cancelAuxiliaryForPlugin(pluginId)
        val loadingIt = loader.loadJob?.isActive == true && pq.current()?.pluginId == pluginId
        if (loader.current?.track?.pluginId != pluginId && remotes.remote?.pluginId != pluginId && !loadingIt) {
            sessions.lastReleaseJob?.join()
            return
        }
        status.setError(reason, if (reason.isNotEmpty()) "signIn" else "")
        val (paused, released) = stopAll()
        if (paused != null) withTimeoutOrNull(REMOTE_PAUSE_WAIT_MS) { paused.join() }
        released.join()
        sessions.lastReleaseJob?.join()
    }

    internal suspend fun stopIfPlayingOffline(downloadId: String) {
        crossfade.cancelAuxiliaryForOffline(downloadId)
        fun isIt(t: QueueTrack?) =
            t != null && t.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID && t.trackId == downloadId
        val loadingIt = loader.loadJob?.isActive == true && isIt(pq.current())
        if (!isIt(loader.current?.track) && !loadingIt) return
        val (_, released) = stopAll()
        released.join()
    }
}

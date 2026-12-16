package mygo_core.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import androidx.media3.common.C
import androidx.media3.common.Player
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import mygo_core.PlaybackState
import mygo_core.QueueTrack
import mygo_core.R
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.buildHostLaunchPendingIntent
import mygo_core.ui.AppVisibility
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "MyGoPlayer"
private const val POSITION_PREFS = "mygo_playback_pos"
private const val POS_KEY_ITEM_ID = "itemId"
private const val POS_KEY_QUEUE_VERSION = "queueVersion"
private const val POS_KEY_MS = "positionMs"
private const val BG_POSITION_CHECKPOINT_MS = 60_000L

/** Media3's unnamed default channel earlier builds posted to; deleted once ours exists. */
private const val LEGACY_NOTIFICATION_CHANNEL_ID = "default_channel_id"

// M0's SharedPreferences queue, migrated once into STATE_FILE.
private const val LEGACY_PREFS = "mygo_core.player"
private const val LEGACY_QUEUE = "queue"
private const val LEGACY_INDEX = "index"
private const val LEGACY_POSITION = "positionMs"

/**
 * What the listener asked for and sees besides the queue and the player: the
 * wish to play, where a stopped entry resumes, and the last error. Sole owner
 * of these fields; main thread only, except [desiredPlaying] (@Volatile, read
 * on IO too).
 */
internal class PlaybackStatus {
    /** What the listener asked for: a pause while a track resolves holds once it is ready. Read on IO too. */
    @Volatile var desiredPlaying = false
        private set
    /** Where the current entry resumes when nothing is loaded (cold start, after a stop). */
    var resumePositionMs = 0L
        private set
    var lastError = ""
        private set
    var lastErrorCode = ""
        private set

    fun wantPlaying(playing: Boolean) {
        desiredPlaying = playing
    }

    fun resumeAt(positionMs: Long) {
        resumePositionMs = positionMs
    }

    fun setError(message: String, code: String) {
        lastError = message
        lastErrorCode = code
    }

    fun setError(t: Throwable) = setError(BridgeCoordinator.describeSanitized(t), BridgeCoordinator.codeOf(t))

    fun clearError() = setError("", "")

    companion object {
        /**
         * Whether a seek would land. With nothing loaded yet (the app just reopened, paused) it moves where
         * play() will start, so a track of known length can be sought; a room's position is its host's.
         */
        fun canSeek(loaded: Boolean, loading: Boolean, loadedSeekable: Boolean, durationMs: Long, listening: Boolean): Boolean =
            !loading && if (loaded) loadedSeekable else durationMs > 0L && !listening

        /**
         * Returns true when an ExoPlayer `onPlayWhenReadyChanged` pause must also clear
         * [desiredPlaying] (unplugged headset / disconnected Bluetooth or permanent focus loss),
         * so an in-flight stream resolve or subsequent track step never blasts out of the speaker.
         */
        fun clearsDesiredPlaying(playWhenReady: Boolean, reason: Int): Boolean =
            !playWhenReady && (
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
                )
    }
}

/**
 * Creates (or renames, after a locale change) the playback channel: low
 * importance (no sound, no heads-up), no badge, fully visible on the lock
 * screen. The visibility applies only when the channel is first created.
 */
internal fun ensurePlaybackChannel(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val nm = context.getSystemService(NotificationManager::class.java) ?: return
    try {
        val channel = NotificationChannel(
            MyGoMediaSessionService.NOTIFICATION_CHANNEL_ID,
            context.getString(R.string.mygo_playback_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    } catch (e: Exception) {
        Log.w(TAG, "playback channel not created: ${e.javaClass.simpleName}")
        return
    }
    try {
        if (nm.getNotificationChannel(LEGACY_NOTIFICATION_CHANNEL_ID) != null) {
            nm.deleteNotificationChannel(LEGACY_NOTIFICATION_CHANNEL_ID)
        }
    } catch (e: Exception) {
        Log.d(TAG, "legacy channel kept: ${e.javaClass.simpleName}")
    }
}

/** The session activity: the host Activity itself, so switching launcher icons never strands it. */
internal fun launchIntent(context: Context): PendingIntent? = buildHostLaunchPendingIntent(context)

/**
 * The foreground position ticker's one-second steps: lightweight position
 * checkpoints run every [PERSIST_EVERY] ticks (SharedPreferences.apply(), zero
 * full-queue JSON writes), while background playback disables the 1 s ticker
 * entirely ([shouldRunTicker]) to avoid idle CPU wakeups.
 */
internal class PositionTickPolicy(private val persistEvery: Int = PERSIST_EVERY) {
    private var ticks = 0

    /** One tick: (persistPosition, publishToUi). */
    fun tick(foreground: Boolean): Pair<Boolean, Boolean> = ((++ticks % persistEvery) == 0) to foreground

    companion object {
        const val PERSIST_EVERY = 30

        fun shouldRunTicker(playingLocally: Boolean, foreground: Boolean): Boolean = playingLocally && foreground
    }
}

/**
 * Publishes the service's [PlaybackState] (and the UI position ticker), and
 * persists / hydrates the queue: `mygo_queue_state.json` on IO (debounced,
 * atomically replaced; never a stream URL: they expire), hydrated in
 * [MyGoMediaSessionService.onCreate] so a cold start shows the last track and
 * a media button resumes it.
 *
 * Sole owner of [tickJob], [tickPolicy], [hydrated], [store] and [writer];
 * main thread only. Reads the rest of the service's state through its owners.
 * Back on screen ([AppVisibility]), a playing state is published at once.
 */
internal class PlaybackStatePublisher(private val svc: MyGoMediaSessionService) {
    // The service's collaborators, read where the moved code used the service's fields.
    private val scope get() = svc.scope
    private val exo get() = svc.exo
    private val pq get() = svc.pq
    private val status get() = svc.status
    private val remote get() = svc.remotes.remote
    private val current get() = svc.loader.current
    private val loading: Boolean get() = svc.loader.loading

    private var tickJob: Job? = null
    private val tickPolicy = PositionTickPolicy()
    private var bgCheckpointScheduled = false
    private val bgCheckpoint = object : Runnable {
        override fun run() {
            bgCheckpointScheduled = false
            if (svc.destroyed || AppVisibility.isForeground || remote != null || !exo.isPlaying) return
            persistPosition()
            bgCheckpointScheduled = true
            svc.mainHandler.postDelayed(this, BG_POSITION_CHECKPOINT_MS)
        }
    }
    /** Visibility changes: foreground resumes UI ticks immediately; background stops ticks and saves position once. */
    private val onVisibility: (Boolean) -> Unit = { foreground ->
        if (!svc.destroyed) {
            if (foreground) {
                if (remote != null || exo.isPlaying) publish() else updateTicker()
            } else {
                if (remote != null || exo.isPlaying) persistPosition()
                updateTicker()
            }
        }
    }

    /** Hooked at the first publish (the player exists by then), unhooked by [release]. */
    private var visibilityHooked = false

    /** The service is going (onDestroy): no visibility change reaches it any more. */
    fun release() {
        AppVisibility.removeListener(onVisibility)
        cancelBgCheckpoint()
    }

    private fun cancelBgCheckpoint() {
        svc.mainHandler.removeCallbacks(bgCheckpoint)
        bgCheckpointScheduled = false
    }

    private fun ensureBgCheckpoint() {
        if (bgCheckpointScheduled || svc.destroyed) return
        bgCheckpointScheduled = true
        svc.mainHandler.postDelayed(bgCheckpoint, BG_POSITION_CHECKPOINT_MS)
    }

    private var hydrated = false
    private lateinit var store: QueueStore
    private lateinit var writer: DebouncedWriter

    /** The queue's file under filesDir (onCreate, before anything persists or hydrates). */
    fun openStore(filesDir: File) {
        store = QueueStore(File(filesDir, MyGoMediaSessionService.STATE_FILE))
        writer = DebouncedWriter(PlayerController.background, store::write)
    }

    // ---- persistence --------------------------------------------------------------

    /** The persisted queue, once per service: STATE_FILE, else M0's preferences (migrated). */
    fun ensureHydrated() {
        if (hydrated) return
        hydrated = true
        val raw = store.read() ?: migrateLegacy()
        if (raw != null) {
            try {
                pq.restore(JSONObject(raw))?.let { filePos ->
                    val posPrefs = svc.getSharedPreferences(POSITION_PREFS, Context.MODE_PRIVATE)
                    val pos = resolveHydratedPosition(
                        queueItemId = pq.currentItemId,
                        queueVersion = pq.version,
                        filePosMs = filePos,
                        savedItemId = posPrefs.getString(POS_KEY_ITEM_ID, null),
                        savedVersion = posPrefs.getLong(POS_KEY_QUEUE_VERSION, -1L),
                        savedPosMs = posPrefs.getLong(POS_KEY_MS, -1L),
                    )
                    status.resumeAt(pos)
                }
            } catch (e: Exception) {
                Log.w(TAG, "persisted queue unreadable: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun migrateLegacy(): String? {
        val prefs = svc.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(LEGACY_QUEUE, null) ?: return null
        return try {
            val o = JSONObject(raw)
            val arr = o.optJSONArray("tracks") ?: JSONArray()
            val tracks = List(arr.length()) { i ->
                val t = arr.getJSONObject(i)
                QueueTrack(
                    pluginId = t.optString("pluginId"),
                    trackId = t.optString("trackId"),
                    title = t.optString("title"),
                    artist = t.optString("artist"),
                    album = t.optString("album"),
                    artworkUrl = t.optString("artworkUrl"),
                    durationMs = t.optLong("durationMs"),
                    remoteMode = t.optBoolean("remoteMode"),
                    url = t.optString("url"),
                )
            }
            val q = PlayQueue()
            q.quality = o.optString("quality")
            q.set(tracks, prefs.getInt(LEGACY_INDEX, 0))
            val json = q.toJson(prefs.getLong(LEGACY_POSITION, 0L)).toString()
            store.write(json)
            prefs.edit { remove(LEGACY_QUEUE).remove(LEGACY_INDEX).remove(LEGACY_POSITION) }
            json
        } catch (e: Exception) {
            Log.w(TAG, "M0 queue not migrated: ${e.javaClass.simpleName}")
            null
        }
    }

    /** Resets hydration flag so leaving a Listen Together room reloads mygo_queue_state.json cleanly. */
    fun resetHydrated() {
        hydrated = false
    }

    /**
     * Synchronous pre-room persistence barrier (spec §5.3): confirms atomic STATE_FILE
     * replacement and synchronized position prefs before closing the persistence gate.
     */
    fun persistForRoomEntrySync(): Boolean {
        if (!this::store.isInitialized) return false
        val pos = svc.currentPosition().coerceAtLeast(0L)
        return try {
            if (this::writer.isInitialized) writer.flush()
            store.writeAtomicStrict(pq.toJson(pos).toString())
            val prefsOk = svc.getSharedPreferences(POSITION_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(POS_KEY_ITEM_ID, pq.currentItemId)
                .putLong(POS_KEY_QUEUE_VERSION, pq.version)
                .putLong(POS_KEY_MS, pos)
                .commit()
            prefsOk
        } catch (e: Exception) {
            Log.w(TAG, "pre-room queue persistence failed: ${e.javaClass.simpleName}")
            false
        }
    }

    /** Lightweight position-only checkpoint (SharedPreferences.apply(), zero JSON serialization or fsync). */
    fun persistPosition(positionMs: Long = svc.currentPosition()) {
        if (svc.listen.active) return
        val pos = positionMs.coerceAtLeast(0L)
        runCatching {
            svc.getSharedPreferences(POSITION_PREFS, Context.MODE_PRIVATE).edit {
                putString(POS_KEY_ITEM_ID, pq.currentItemId)
                putLong(POS_KEY_QUEUE_VERSION, pq.version)
                putLong(POS_KEY_MS, pos)
            }
        }
    }

    /**
     * Persists playback state: structural/lifecycle changes (`immediate = true`) write
     * the full queue snapshot to [MyGoMediaSessionService.STATE_FILE] on IO; position-only
     * checkpoints (`immediate = false`) write only the lightweight [POSITION_PREFS] entry.
     */
    fun persist(immediate: Boolean, positionMs: Long = svc.currentPosition()) {
        if (svc.listen.active) return
        val pos = positionMs.coerceAtLeast(0L)
        persistPosition(pos)
        if (!immediate || !this::writer.isInitialized) return
        writer.submit(pq.toJson(pos).toString(), 0L)
    }

    // ---- state ------------------------------------------------------------------------------

    fun publish() {
        if (!visibilityHooked && !svc.destroyed) {
            visibilityHooked = true
            AppVisibility.addListener(onVisibility)
        }
        val r = remote
        val cur = current
        val track = cur?.track ?: pq.current()
        val effectivePluginId = r?.pluginId ?: track?.pluginId.orEmpty()
        val effectiveTrackId = r?.trackId ?: track?.trackId.orEmpty()
        svc.likeController.syncTrack(effectivePluginId, effectiveTrackId)
        val common = PlaybackState(
            pluginId = track?.pluginId.orEmpty(),
            trackId = track?.trackId.orEmpty(),
            currentItemId = track?.itemId.orEmpty(),
            title = track?.title.orEmpty(),
            artist = track?.artist.orEmpty(),
            album = track?.album.orEmpty(),
            artworkPath = cur?.artworkPath.orEmpty().ifEmpty { svc.listen.handoffArtworkFor(track?.itemId.orEmpty()) },
            queueIndex = pq.currentIndex.coerceAtLeast(0).toLong(),
            queueLength = pq.size.toLong(),
            queueVersion = pq.version,
            repeatMode = pq.repeatMode,
            shuffle = pq.shuffle,
            quality = pq.quality,
            errorCode = status.lastErrorCode,
            error = status.lastError,
            liked = svc.likeController.liked,
            likeSupported = svc.likeController.likeSupported,
            likeKnown = svc.likeController.likeKnown,
        )
        val state = if (r != null) {
            common.copy(
                playing = r.playing,
                loading = loading,
                pluginId = r.pluginId,
                trackId = r.trackId,
                positionMs = r.positionMs,
                durationMs = r.durationMs,
                // remoteSeek is sent whenever the device reported a duration to seek within.
                canSeek = r.durationMs > 0L,
                remoteMode = true,
            )
        } else {
            val duration = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: (track?.durationMs ?: 0L)
            common.copy(
                playing = exo.isPlaying,
                loading = loading || exo.playbackState == Player.STATE_BUFFERING,
                positionMs = if (cur != null && !loading && !svc.loader.hasPendingRecovery) {
                    exo.currentPosition.coerceAtLeast(0L)
                } else {
                    status.resumePositionMs
                },
                durationMs = duration,
                canSeek = PlaybackStatus.canSeek(
                    loaded = cur != null, loading = loading, loadedSeekable = exo.isCurrentMediaItemSeekable, durationMs = duration, listening = svc.listen.active,
                ) || (duration > 0L && svc.listen.canSeekDeferredSeed()),
                remoteMode = false,
            )
        }
        PlayerController.publish(state)
        updateTicker()
        svc.refreshQueueCommands()
    }

    /**
     * Foreground-only 1 s position ticker (updates UI and checkpoints lightweight position
     * every 30 s). Background playback runs zero 1 s ticks; crossfade uses a single-shot wake.
     */
    private fun updateTicker() {
        val playingLocally = remote == null && exo.isPlaying
        val runForegroundTicker = PositionTickPolicy.shouldRunTicker(playingLocally, AppVisibility.isForeground)
        if (runForegroundTicker) {
            cancelBgCheckpoint()
            if (tickJob?.isActive != true) {
                tickJob = scope.launch {
                    while (isActive) {
                        delay(1_000L)
                        if (remote != null || !exo.isPlaying || !AppVisibility.isForeground) break
                        svc.crossfade.onPlaybackTick()
                        val (persistNow, publishNow) = tickPolicy.tick(AppVisibility.isForeground)
                        if (persistNow) persistPosition()
                        if (publishNow) publish()
                    }
                }
            }
        } else {
            tickJob?.cancel()
            tickJob = null
            if (playingLocally) {
                ensureBgCheckpoint()
                svc.crossfade.syncBackgroundWake()
            } else {
                cancelBgCheckpoint()
                svc.crossfade.cancelScheduledWake()
            }
        }
    }
}

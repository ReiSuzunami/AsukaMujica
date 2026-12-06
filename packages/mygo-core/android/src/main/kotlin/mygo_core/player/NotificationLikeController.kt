package mygo_core.player

import android.os.Bundle
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mygo_core.R
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.TrackDownloader
import org.json.JSONArray
import org.json.JSONObject

/** Pure JVM-testable capability and response helpers for the notification heart action. */
object NotificationLikeLogic {
    const val ACTION_TOGGLE_LIKE = "dev.asukamujica.ACTION_TOGGLE_LIKE"

    /** True only when [pluginId] is an online source whose manifest exports `"like"`. */
    fun isSupported(pluginId: String, exports: Set<String>): Boolean =
        pluginId.isNotEmpty() &&
            pluginId != TrackDownloader.OFFLINE_PLUGIN_ID &&
            "like" in exports

    fun supportsIsLiked(pluginId: String, exports: Set<String>): Boolean =
        isSupported(pluginId, exports) && "isLiked" in exports

    /** Parses `isLiked([trackId])` response `{"<trackId>": true/false}`; null if malformed/absent. */
    fun parseIsLiked(dataJson: String, trackId: String): Boolean? {
        if (trackId.isEmpty() || dataJson.isBlank() || dataJson == "null") return null
        return runCatching {
            val obj = JSONObject(dataJson)
            if (obj.has(trackId) && !obj.isNull(trackId)) obj.optBoolean(trackId, false) else null
        }.getOrNull()
    }
}

/** Unified play mode matching `PlayerStore`'s cycle (`sequence -> repeatAll -> repeatOne -> shuffle`). */
enum class UnifiedPlayMode {
    SEQUENCE,
    REPEAT_ALL,
    REPEAT_ONE,
    SHUFFLE,
}

/** Pure JVM-testable mapping between [PlayQueue] flags and the notification Play Mode button. */
object NotificationPlayModeLogic {
    const val ACTION_CYCLE_PLAY_MODE = "dev.asukamujica.ACTION_CYCLE_PLAY_MODE"

    fun current(shuffle: Boolean, repeatMode: String): UnifiedPlayMode = when {
        shuffle -> UnifiedPlayMode.SHUFFLE
        repeatMode == PlayQueue.REPEAT_ONE -> UnifiedPlayMode.REPEAT_ONE
        repeatMode == PlayQueue.REPEAT_ALL -> UnifiedPlayMode.REPEAT_ALL
        else -> UnifiedPlayMode.SEQUENCE
    }

    fun next(mode: UnifiedPlayMode): UnifiedPlayMode = when (mode) {
        UnifiedPlayMode.SEQUENCE -> UnifiedPlayMode.REPEAT_ALL
        UnifiedPlayMode.REPEAT_ALL -> UnifiedPlayMode.REPEAT_ONE
        UnifiedPlayMode.REPEAT_ONE -> UnifiedPlayMode.SHUFFLE
        UnifiedPlayMode.SHUFFLE -> UnifiedPlayMode.SEQUENCE
    }

    /** Returns `(shuffle, repeatMode)` matching `playerApplyPlayMode` in `PlayerStore`. */
    fun toQueueFlags(mode: UnifiedPlayMode): Pair<Boolean, String> = when (mode) {
        UnifiedPlayMode.SEQUENCE -> false to PlayQueue.REPEAT_OFF
        UnifiedPlayMode.REPEAT_ALL -> false to PlayQueue.REPEAT_ALL
        UnifiedPlayMode.REPEAT_ONE -> false to PlayQueue.REPEAT_ONE
        UnifiedPlayMode.SHUFFLE -> true to PlayQueue.REPEAT_ALL
    }
}

/**
 * Owns the Android Media3 media-notification custom action buttons:
 * - Left flanking slot ([CommandButton.SLOT_BACK_SECONDARY]): Heart (Like / Unlike) when supported.
 * - Right flanking slot ([CommandButton.SLOT_FORWARD_SECONDARY]): Play Mode toggle
 *   (`sequence -> repeatAll -> repeatOne -> shuffle`), keeping the 5-slot notification bar balanced.
 *
 * Main thread only.
 */
@OptIn(UnstableApi::class)
internal class NotificationLikeController(private val svc: MyGoMediaSessionService) {
    companion object {
        private const val TAG = "MyGoLikeAction"
        val TOGGLE_LIKE_COMMAND = SessionCommand(NotificationLikeLogic.ACTION_TOGGLE_LIKE, Bundle.EMPTY)
        val CYCLE_PLAY_MODE_COMMAND = SessionCommand(NotificationPlayModeLogic.ACTION_CYCLE_PLAY_MODE, Bundle.EMPTY)
    }

    var trackKey: String = ""
        private set
    var pluginId: String = ""
        private set
    var trackId: String = ""
        private set
    var liked: Boolean = false
        private set
    var likeSupported: Boolean = false
        private set
    var likeKnown: Boolean = false
        private set

    private var togglePending = false
    private var seq = 0L
    private var queryJob: Job? = null

    /** Updates heart capability & state whenever the active queue track changes. */
    fun syncTrack(newPluginId: String, newTrackId: String) {
        val nextKey = if (newPluginId.isEmpty() || newTrackId.isEmpty()) "" else "$newPluginId|$newTrackId"
        val exports = if (newPluginId.isEmpty()) emptySet() else BridgeCoordinator.pluginExports(newPluginId)
        val supported = NotificationLikeLogic.isSupported(newPluginId, exports)

        if (nextKey == trackKey && supported == likeSupported) return

        queryJob?.cancel()
        queryJob = null
        seq++
        val mySeq = seq
        trackKey = nextKey
        pluginId = newPluginId
        trackId = newTrackId
        likeSupported = supported
        togglePending = false
        liked = false
        likeKnown = false
        applySessionButton()

        if (!supported || nextKey.isEmpty() || !NotificationLikeLogic.supportsIsLiked(newPluginId, exports)) return

        queryJob = svc.scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    BridgeCoordinator.ensureInitialized()
                    val params = JSONObject().put("ids", JSONArray().put(newTrackId)).toString()
                    BridgeCoordinator.callBlocking(newPluginId, "isLiked", params)
                }.getOrNull()
            }
            if (svc.destroyed || seq != mySeq || trackKey != nextKey) return@launch
            val parsed = result?.let { NotificationLikeLogic.parseIsLiked(it, newTrackId) } ?: return@launch
            liked = parsed
            likeKnown = true
            applySessionButton()
            svc.publisher.publish()
        }
    }

    /** Called when `PlayerStore` loads or toggles liked state inside the UI. */
    fun syncFromUi(uiPluginId: String, uiTrackId: String, uiLiked: Boolean, uiKnown: Boolean) {
        val key = if (uiPluginId.isEmpty() || uiTrackId.isEmpty()) "" else "$uiPluginId|$uiTrackId"
        if (key.isEmpty() || key != trackKey) return
        if (togglePending) return
        if (uiKnown) {
            queryJob?.cancel()
            queryJob = null
            seq++
        }
        val changed = liked != uiLiked || likeKnown != uiKnown
        liked = uiLiked
        likeKnown = uiKnown
        if (changed) {
            applySessionButton()
            svc.publisher.publish()
        }
    }

    /** Handles a Heart button press from the system media notification / lock screen / Auto. */
    fun toggleFromNotification(): Boolean {
        if (!likeSupported || trackKey.isEmpty() || togglePending) return false
        val pid = pluginId
        val tid = trackId
        val key = trackKey
        val prevLiked = liked
        val prevKnown = likeKnown
        val target = !prevLiked

        queryJob?.cancel()
        queryJob = null
        togglePending = true
        val mySeq = ++seq
        liked = target
        likeKnown = true
        applySessionButton()
        svc.publisher.publish()

        svc.scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    BridgeCoordinator.ensureInitialized()
                    val params = JSONObject().put("id", tid).put("on", target).toString()
                    BridgeCoordinator.callBlocking(pid, "like", params)
                    true
                }.onFailure {
                    Log.w(TAG, "notification like toggle failed: ${BridgeCoordinator.describeSanitized(it)}")
                }.getOrDefault(false)
            }
            if (svc.destroyed || seq != mySeq || trackKey != key) return@launch
            togglePending = false
            if (!ok) {
                liked = prevLiked
                likeKnown = prevKnown
                applySessionButton()
                svc.publisher.publish()
            }
        }
        return true
    }

    /** Cycles unified playback mode (`sequence -> repeatAll -> repeatOne -> shuffle`) from the notification. */
    fun cyclePlayModeFromNotification() {
        val nextMode = NotificationPlayModeLogic.next(NotificationPlayModeLogic.current(svc.pq.shuffle, svc.pq.repeatMode))
        val (targetShuffle, targetRepeat) = NotificationPlayModeLogic.toQueueFlags(nextMode)
        svc.applyUnifiedPlayMode(targetShuffle, targetRepeat)
    }

    /** Pushes the notification Heart (left) and Play Mode (right) buttons into the active MediaSession. */
    fun applySessionButton(session: MediaSession? = svc.mediaSession()) {
        val s = session ?: return
        val buttons = ArrayList<CommandButton>(2)
        if (likeSupported && trackKey.isNotEmpty()) {
            val icon = if (liked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED
            val labelRes = if (liked) R.string.mygo_action_unlike else R.string.mygo_action_like
            buttons.add(
                CommandButton.Builder(icon)
                    .setSessionCommand(TOGGLE_LIKE_COMMAND)
                    .setDisplayName(svc.getString(labelRes))
                    .setEnabled(true)
                    .setSlots(CommandButton.SLOT_BACK_SECONDARY, CommandButton.SLOT_OVERFLOW)
                    .build(),
            )
        }
        val mode = NotificationPlayModeLogic.current(svc.pq.shuffle, svc.pq.repeatMode)
        val modeButton = when (mode) {
            UnifiedPlayMode.SEQUENCE -> CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                .setCustomIconResId(R.drawable.mygo_ic_sequence)
                .setDisplayName(svc.getString(R.string.mygo_action_mode_sequence))
            UnifiedPlayMode.REPEAT_ALL -> CommandButton.Builder(CommandButton.ICON_REPEAT_ALL)
                .setDisplayName(svc.getString(R.string.mygo_action_mode_repeat_all))
            UnifiedPlayMode.REPEAT_ONE -> CommandButton.Builder(CommandButton.ICON_REPEAT_ONE)
                .setDisplayName(svc.getString(R.string.mygo_action_mode_repeat_one))
            UnifiedPlayMode.SHUFFLE -> CommandButton.Builder(CommandButton.ICON_SHUFFLE_ON)
                .setDisplayName(svc.getString(R.string.mygo_action_mode_shuffle))
        }
            .setSessionCommand(CYCLE_PLAY_MODE_COMMAND)
            .setEnabled(true)
            .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
            .build()
        buttons.add(modeButton)
        runCatching { s.setMediaButtonPreferences(buttons) }
            .onFailure { Log.w(TAG, "setMediaButtonPreferences failed: ${it.javaClass.simpleName}") }
    }

    fun release() {
        queryJob?.cancel()
        queryJob = null
        seq++
    }
}

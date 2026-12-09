package mygo_core.player

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mygo_core.AudioOutputDevice
import mygo_core.CallResult
import mygo_core.ListenState
import mygo_core.MyGoError
import mygo_core.PlaybackState
import mygo_core.QueueSnapshot
import mygo_core.QueueTrack
import mygo_core.listen.ListenController
import mygo_core.listen.LtBridgeClient
import mygo_core.listen.ListenUiState
import mygo_core.runtime.BridgeCoordinator
import org.json.JSONArray

/**
 * The UI's handle on [MyGoMediaSessionService]: connects a MediaController
 * (binding the service, so Media3 can promote it to a foreground service
 * while playing), forwards commands to the service's main thread, and
 * exposes the service's live state.
 */
object PlayerController {
    private val state = MutableStateFlow(PlaybackState())

    /** The service's latest snapshot (pushed by the service, main thread). */
    val stateFlow: StateFlow<PlaybackState> get() = state

    /** Fire-and-forget engine work that must outlive a load or the service. */
    internal val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val connectMutex = Mutex()

    private const val AUDIO_PREFS = "mygo_audio_prefs"
    private const val KEY_FADE = "fadeEnabled"
    private const val KEY_CROSSFADE_MS = "crossfadeMs"
    private const val KEY_NORMALIZE = "normalizeEnabled"

    @Volatile internal var fadeEnabled: Boolean = true
    @Volatile internal var crossfadeMs: Long = 0L
    @Volatile internal var normalizeEnabled: Boolean = false
    @Volatile private var audioPrefsHydrated = false
    @Volatile private var audioPrefsExplicit = false

    internal fun hydrateAudioSettings(context: Context) {
        if (audioPrefsHydrated || audioPrefsExplicit) return
        audioPrefsHydrated = true
        runCatching {
            val prefs = context.getSharedPreferences(AUDIO_PREFS, Context.MODE_PRIVATE)
            fadeEnabled = prefs.getBoolean(KEY_FADE, true)
            crossfadeMs = FadeCurves.clampCrossfadeMs(prefs.getLong(KEY_CROSSFADE_MS, 0L))
            normalizeEnabled = prefs.getBoolean(KEY_NORMALIZE, false)
        }
    }

    private fun saveAudioSettings() {
        audioPrefsExplicit = true
        runCatching {
            BridgeCoordinator.context.getSharedPreferences(AUDIO_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_FADE, fadeEnabled)
                .putLong(KEY_CROSSFADE_MS, crossfadeMs)
                .putBoolean(KEY_NORMALIZE, normalizeEnabled)
                .apply()
        }
    }

    // Main thread only. controllerGen is bumped by releaseController(): a build
    // that started before it is released on completion, never published.
    private var controller: MediaController? = null
    private var pendingController: ListenableFuture<MediaController>? = null
    private var controllerGen = 0L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    internal fun publish(s: PlaybackState) {
        state.value = s
    }

    /** The running service, started and bound through a MediaController if needed. */
    suspend fun service(): MyGoMediaSessionService = connectMutex.withLock {
        withContext(Dispatchers.Main.immediate) {
            val connected = controller?.isConnected == true
            val running = MyGoMediaSessionService.instance
            if (connected && running != null && !running.destroyed) return@withContext running
            controller?.let { runCatching { it.release() } }
            controller = null
            val gen = ++controllerGen
            val ctx = BridgeCoordinator.context
            val token = SessionToken(ctx, ComponentName(ctx, MyGoMediaSessionService::class.java))
            val future = MediaController.Builder(ctx, token).buildAsync()
            pendingController = future
            val built = try {
                future.await()
            } catch (e: CancellationException) {
                // Our own cancellation, or releaseController() cancelled the build.
                MediaController.releaseFuture(future)
                currentCoroutineContext().ensureActive()
                throw serviceStopped()
            } finally {
                if (pendingController === future) pendingController = null
            }
            if (gen != controllerGen) {
                // releaseController() ran while this build was in flight: the
                // service is being stopped, so this binding must not keep it alive.
                runCatching { built.release() }
                throw serviceStopped()
            }
            controller = built
            MyGoMediaSessionService.instance?.takeIf { !it.destroyed }
                ?: throw BridgeCoordinator.bridgeError(MyGoError.INTERNAL_ERROR, "playback service did not start")
        }
    }

    private fun serviceStopped() =
        BridgeCoordinator.bridgeError(MyGoError.INTERNAL_ERROR, "playback service was stopped")

    suspend fun setQueueAndPlay(tracks: List<QueueTrack>, startIndex: Long, quality: String): CallResult =
        BridgeCoordinator.callResult {
            // Fire-and-forget: playback never waits for the permission dialog.
            NotificationPermissionPrompt.requestIfNeeded()
            val s = service()
            val job = withContext(Dispatchers.Main.immediate) {
                s.setQueue(tracks, startIndex.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(), quality)
            }
            awaitLoad(job)
            ""
        }

    /** data: the new entry's itemId. */
    suspend fun enqueueNext(track: QueueTrack): CallResult = try {
        val s = service()
        val roomDeferred = withContext(Dispatchers.Main.immediate) {
            if (s.listen.active) s.listen.onUserEnqueueNextAsync(track) else null
        }
        if (roomDeferred != null) {
            val res = roomDeferred.await()
            if (!res.ok) res
            else {
                val ids = runCatching { org.json.JSONObject(res.data).optJSONArray("acceptedIds") }.getOrNull()
                if (ids == null || ids.length() == 0) CallResult(false, "queue_full", "room queue is full", "")
                else CallResult(true, "", "", ids.getString(0))
            }
        } else {
            BridgeCoordinator.callResult { withContext(Dispatchers.Main.immediate) { s.enqueueNext(track).itemId } }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        CallResult(false, BridgeCoordinator.codeOf(t), BridgeCoordinator.describeSanitized(t), "")
    }

    /** data: the inserted entry's itemId. */
    suspend fun insertIntoQueue(track: QueueTrack, index: Long): CallResult = BridgeCoordinator.callResult {
        val s = service()
        val at = index.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        withContext(Dispatchers.Main.immediate) { s.insertAt(track, at).itemId }
    }

    /** data: JSON array of the new entries' itemIds. */
    suspend fun appendToQueue(tracks: List<QueueTrack>): CallResult = try {
        val s = service()
        val roomDeferred = withContext(Dispatchers.Main.immediate) {
            if (s.listen.active) s.listen.onUserAppendBatchAsync(tracks) else null
        }
        if (roomDeferred != null) {
            val res = roomDeferred.await()
            if (!res.ok) res
            else {
                val ids = runCatching { org.json.JSONObject(res.data).optJSONArray("acceptedIds") }.getOrNull()
                if (ids == null || ids.length() == 0) CallResult(false, "queue_full", "room queue is full", "")
                else CallResult(true, "", "", ids.toString())
            }
        } else {
            BridgeCoordinator.callResult { withContext(Dispatchers.Main.immediate) { JSONArray(s.append(tracks).map { it.itemId }).toString() } }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        CallResult(false, BridgeCoordinator.codeOf(t), BridgeCoordinator.describeSanitized(t), "")
    }

    suspend fun removeFromQueue(itemId: String): CallResult = try {
        val s = service()
        val roomDeferred = withContext(Dispatchers.Main.immediate) {
            if (s.listen.active) s.listen.onUserRemoveAsync(itemId) else null
        }
        if (roomDeferred != null) {
            roomDeferred.await()
        } else {
            BridgeCoordinator.callResult {
                val job = withContext(Dispatchers.Main.immediate) { s.remove(itemId) } ?: throw notQueued()
                awaitLoad(job); ""
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        CallResult(false, BridgeCoordinator.codeOf(t), BridgeCoordinator.describeSanitized(t), "")
    }

    suspend fun playItem(itemId: String): CallResult = BridgeCoordinator.callResult {
        val s = service()
        val job = withContext(Dispatchers.Main.immediate) { s.playItem(itemId) } ?: throw notQueued()
        awaitLoad(job)
        ""
    }

    private fun notQueued() = BridgeCoordinator.bridgeError(MyGoError.NOT_FOUND, "no such queue entry")

    /** The service's queue, read on its main thread (empty when the service can't start). */
    suspend fun getQueue(): QueueSnapshot = try {
        val s = service()
        withContext(Dispatchers.Main.immediate) { s.queueSnapshot() }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        QueueSnapshot()
    }

    suspend fun skipNext(): CallResult = BridgeCoordinator.callResult {
        val s = service()
        awaitLoad(withContext(Dispatchers.Main.immediate) { s.skipNext() })
        ""
    }

    suspend fun skipPrev(): CallResult = BridgeCoordinator.callResult {
        val s = service()
        awaitLoad(withContext(Dispatchers.Main.immediate) { s.skipPrev() })
        ""
    }

    /**
     * data: the selected itemId ("" on a boundary no-op). Returns once the
     * queue move is committed and published, never waiting for the load
     * (stream() resolution), so rapid swipes are never blocked.
     */
    suspend fun stepQueue(delta: Long, itemId: String): CallResult = BridgeCoordinator.callResult {
        val s = service()
        val step = delta.coerceIn(-1L, 1L).toInt()
        withContext(Dispatchers.Main.immediate) { s.stepQueue(step, itemId) } ?: throw notQueued()
    }

    /** A load superseded by a newer one (the user picked another track) is not a failure. */
    private suspend fun awaitLoad(job: Deferred<Unit>) {
        try {
            job.await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive() // our own cancellation still propagates
        }
    }

    fun play() {
        NotificationPermissionPrompt.requestIfNeeded()
        onService { it.play() }
    }
    fun pause() = onService(reconnectIfDestroyed = false) { it.pause() }
    fun seekTo(positionMs: Long) = onService { it.seekTo(positionMs) }
    fun setVolume(volume: Double) = onService { it.setVolume(volume) }
    fun setRepeatMode(mode: String) = onService { it.setRepeatMode(mode) }
    fun setShuffle(enabled: Boolean) = onService { it.setShuffle(enabled) }
    fun setQuality(quality: String) = onService { it.setQuality(quality) }

    private fun onLiveService(block: (MyGoMediaSessionService) -> Unit) {
        MyGoMediaSessionService.instance?.takeIf { !it.destroyed }?.let { svc ->
            svc.mainHandler.post { if (!svc.destroyed) block(svc) }
        }
    }

    fun setFadeEnabled(enabled: Boolean) {
        fadeEnabled = enabled
        saveAudioSettings()
        onLiveService { it.setFadeEnabled(enabled) }
    }

    fun setCrossfadeMs(ms: Long) {
        val clamped = FadeCurves.clampCrossfadeMs(ms)
        crossfadeMs = clamped
        saveAudioSettings()
        onLiveService { it.setCrossfadeMs(clamped) }
    }

    fun setNormalizeEnabled(enabled: Boolean) {
        normalizeEnabled = enabled
        saveAudioSettings()
        onLiveService { it.setNormalizeEnabled(enabled) }
    }

    fun syncLikedState(pluginId: String, trackId: String, liked: Boolean, known: Boolean) {
        onLiveService { it.syncLikedState(pluginId, trackId, liked, known) }
    }

    fun currentAudioOutput(): AudioOutputDevice = AudioOutputController.currentDevice()

    suspend fun watchAudioOutput(onDevice: (AudioOutputDevice) -> Unit) = AudioOutputController.watch(onDevice)

    fun openAudioOutputSwitcher(): Boolean = AudioOutputController.openSwitcher()

    fun currentState(): PlaybackState = state.value

    /**
     * Lets go of the UI's MediaController (main thread; posts itself there
     * otherwise), so a service told to stop (the app swiped away while idle)
     * is not kept alive by its binding: the published controller is released,
     * an in-flight build is cancelled (or released once built), and a build
     * that completes afterwards is released instead of published. The next
     * [service] call connects afresh.
     */
    internal fun releaseController() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { releaseController() }
            return
        }
        controllerGen++
        pendingController?.let {
            pendingController = null
            runCatching { MediaController.releaseFuture(it) }
        }
        controller?.let {
            controller = null
            runCatching { it.release() }
        }
    }

    /**
     * Stops pluginId's playback, if it is playing, loading or controlling a
     * remote device (sign-out, uninstall, clean-reset install), and waits for
     * its engine session's release. Nothing to do without a running service.
     */
    suspend fun stopPluginPlayback(pluginId: String, reason: String) {
        if (MyGoMediaSessionService.instance == null) return
        withContext(Dispatchers.Main.immediate) {
            MyGoMediaSessionService.instance?.stopPluginPlayback(pluginId, reason)
        }
    }

    /**
     * Stops playback when the downloaded track downloadId is playing or
     * loading (before its file is deleted), and returns once the player let
     * go of it and of its folder reference. Nothing to do without a running service.
     */
    internal suspend fun stopIfPlayingOffline(downloadId: String) {
        if (MyGoMediaSessionService.instance == null) return
        withContext(Dispatchers.Main.immediate) {
            MyGoMediaSessionService.instance?.stopIfPlayingOffline(downloadId)
        }
    }

    private fun ListenUiState.toAsuka(): ListenState = ListenState(
        active = active,
        roomId = roomId,
        role = role,
        status = status,
        peerId = peerId,
        remotePeerId = remotePeerId,
        remoteNickname = remoteNickname,
        roomCode = roomCode,
        joinUrl = joinUrl,
        guestPolicy = guestPolicy,
        phase = phase,
        rttMs = rttMs, error = error, lyricsJson = lyricsJson, lyricsItemId = lyricsItemId, lyricsVersion = lyricsVersion,
        transition = transition,
    )

    fun currentListenState(): ListenState = ListenController.currentUiState().toAsuka()

    suspend fun watchListenState(onState: (ListenState) -> Unit) {
        kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
            val remove = ListenController.addUiListener { st ->
                val mapped = st.toAsuka()
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    onState(mapped)
                } else {
                    mainHandler.post { onState(mapped) }
                }
            }
            cont.invokeOnCancellation { remove() }
        }
    }

    private suspend fun runListenCall(block: suspend () -> CallResult): CallResult = try {
        block()
    } catch (e: CancellationException) { throw e }
    catch (t: Throwable) { CallResult(false, BridgeCoordinator.codeOf(t), BridgeCoordinator.describeSanitized(t), "") }

    suspend fun createListenRoom(signalUrl: String): CallResult = runListenCall {
        NotificationPermissionPrompt.requestIfNeeded()
        val s = service(); withContext(Dispatchers.Main.immediate) { s.listen.createRoom(signalUrl) }
    }

    suspend fun joinListenRoom(joinUrl: String, signalUrl: String): CallResult = runListenCall {
        NotificationPermissionPrompt.requestIfNeeded()
        // A short code is looked up on IO first: a wrong or expired code fails here, before the
        // room barrier, so private playback never stops and the main thread never waits on it.
        val target = joinUrl.trim()
        val inviteUrl = if (!LtBridgeClient.isShortCode(target)) target else {
            val env = withContext(Dispatchers.IO) { LtBridgeClient.resolveCode(target, signalUrl.trim()) }
            if (!env.optBoolean("ok")) {
                return@runListenCall CallResult(false, env.optString("code", "notFound").ifEmpty { "notFound" },
                    BridgeCoordinator.sanitizeMessage(env.optString("error", "room code not found")), "")
            }
            env.optJSONObject("data")?.optString("joinUrl").orEmpty()
                .ifEmpty { return@runListenCall CallResult(false, "notFound", "room code not found", "") }
        }
        val s = service(); withContext(Dispatchers.Main.immediate) { s.listen.joinRoom(inviteUrl, signalUrl) }
    }

    suspend fun leaveListenRoom(): CallResult = runListenCall {
        val s = MyGoMediaSessionService.instance
        if (s != null && !s.destroyed) withContext(Dispatchers.Main.immediate) { s.listen.leaveRoom() }
        CallResult(true, "", "", "")
    }

    fun setListenNickname(nickname: String) {
        ListenController.setStoredNickname(nickname)
        val s = MyGoMediaSessionService.instance
        if (s != null && !s.destroyed) s.mainHandler.post { s.listen.setLocalNickname(nickname) }
    }

    suspend fun setListenGuestPolicy(policy: String): CallResult = runListenCall {
        val s = service(); withContext(Dispatchers.Main.immediate) { s.listen.setGuestPolicy(policy) }
    }

    suspend fun pickInListenRoom(track: QueueTrack): CallResult = runListenCall {
        val s = service(); withContext(Dispatchers.Main.immediate) { s.listen.onUserPickNowAsync(track) }.await()
    }

    suspend fun appendBatchInListenRoom(tracks: List<QueueTrack>): CallResult = runListenCall {
        val s = service(); withContext(Dispatchers.Main.immediate) { s.listen.onUserAppendBatchAsync(tracks) }.await()
    }

    /** Streams every state until the caller is cancelled. Must invoke Asuka callback on main thread. */
    suspend fun watchState(onState: (PlaybackState) -> Unit) {
        withContext(Dispatchers.Main) {
            state.collect { onState(it) }
        }
    }

    /**
     * Runs block on the service's main thread (connecting first when needed).
     * A service destroyed before the posted block ran is never touched: the
     * command reconnects (starting the service afresh) once, unless
     * reconnectIfDestroyed is false (pause: nothing to pause in a stopped service).
     */
    private fun onService(reconnectIfDestroyed: Boolean = true, block: (MyGoMediaSessionService) -> Unit) {
        val s = MyGoMediaSessionService.instance
        if (s != null && !s.destroyed) {
            s.mainHandler.post { runOnLive(s, reconnectIfDestroyed, block) }
            return
        }
        connectThen(block)
    }

    private fun connectThen(block: (MyGoMediaSessionService) -> Unit) {
        background.launch {
            val svc = runCatching { service() }.getOrNull() ?: return@launch
            // A second teardown race is not chased again.
            svc.mainHandler.post { runOnLive(svc, reconnect = false, block) }
        }
    }

    /** Main thread: block(svc) only while svc is still the live service. */
    private fun runOnLive(svc: MyGoMediaSessionService, reconnect: Boolean, block: (MyGoMediaSessionService) -> Unit) {
        if (MyGoMediaSessionService.instance === svc && !svc.destroyed) {
            block(svc)
        } else if (reconnect) {
            connectThen(block)
        }
    }
}

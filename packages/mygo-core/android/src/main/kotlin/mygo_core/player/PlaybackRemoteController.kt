package mygo_core.player

import android.os.SystemClock
import android.util.Log
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mygo_core.MyGoError
import mygo_core.QueueTrack
import mygo_core.runtime.BridgeCoordinator
import mygo_core.ui.AppVisibility
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "MyGoPlayer"

/**
 * PlaybackRemote: a remote device gets [PlayQueue.remoteSlice] of the started
 * entry: the run of that plugin's remote entries in the play order (shuffle
 * included) from it on, just it under repeat one, snapshotted by itemId; while
 * it plays it advances by itself within that slice, and the service follows it
 * back to the exact entry ([MyGoMediaSessionService.remoteFollow]: by position
 * in the dispatched slice, so a trackId queued twice is never confused). The
 * service's own navigation (skip, playItem) re-dispatches with the new entry's
 * slice, and a queue change meanwhile (enqueueNext, append, remove, shuffle,
 * repeat) re-dispatches the changed slice at the current position.
 *
 * Sole owner of [remote] (and every field of its [Remote]), [remotePoll],
 * [remoteQueueSync] and [playbackOpMutex]. Main thread only (remote engine
 * calls run on IO under [playbackOpMutex]); the load state and the listener
 * status it changes go through their owners' methods.
 */
internal class PlaybackRemoteController(private val svc: MyGoMediaSessionService) {
    /** The slice dispatched to a device (entries and their trackIds) and where in it the device is. */
    class Remote(
        val pluginId: String,
        /** The plugin's session generation the device was started under: commands go out only while it is current. */
        val sessionGen: Long,
        var itemIds: List<String>,
        var trackIds: List<String>,
    ) {
        var index = 0
        var playing = false
        var trackId = ""
        var positionMs = 0L
        var durationMs = 0L
        var volume = 100
        var lastSeekAtMs = 0L
    }

    /** A queue sync's target: the device, under the load generation it was computed in. */
    private data class RemoteSyncTarget(val remote: Remote, val loadGen: Long)

    /** A remote call for a device whose plugin session generation moved on (another account, a sign-out). */
    private class RemoteSessionExpired : IllegalStateException("the remote playback session's account changed")

    // The service's collaborators, read where the moved code used the service's fields.
    private val scope get() = svc.scope
    private val pq get() = svc.pq
    private val status get() = svc.status
    private val loader get() = svc.loader
    private val loadGen: Long get() = svc.loader.loadGen
    private val desiredPlaying: Boolean get() = svc.status.desiredPlaying
    private fun publish() = svc.publisher.publish()
    private fun persist(immediate: Boolean, positionMs: Long = svc.currentPosition()) =
        svc.publisher.persist(immediate, positionMs)

    var remote: Remote? = null
        private set
    private var remotePoll: Job? = null
    private var visibilityHooked = false
    private val onVisibility: (Boolean) -> Unit = { foreground ->
        val r = remote
        if (foreground && r != null && !svc.destroyed) {
            startRemotePolling(r, immediate = true)
        }
    }

    /** Keeps the device's slice converging on the queue's ([syncRemoteQueue]). */
    private val remoteQueueSync = RemoteQueueSync(
        scope = scope,
        desired = ::desiredRemoteSlice,
        acknowledged = { t -> t.remote.itemIds.drop(t.remote.index) },
        send = ::sendRemoteSlice,
        onFailed = ::remoteSyncFailed,
    )

    /** Serializes every remote engine call: start, pause on leaving, commands and polls. */
    private val playbackOpMutex = Mutex()

    // ---- the service's transitions of the device -------------------------------------------

    /** A load leaves the device (for a local track or another source): paused there first, then forgotten. */
    fun leaveForLoad(remoteMode: Boolean, pluginId: String) {
        remote?.let { old ->
            // Leaving a remote device (for a local track or another source): stop it
            // there, ordered before anything this load sends.
            if (!remoteMode || pluginId != old.pluginId) pauseRemoteOrdered(old)
        }
        remote = null
    }

    /** stopAll: the device's remotePause (to wait for), then it is forgotten. */
    fun detach(): Job? {
        val paused = remote?.let { pauseRemoteOrdered(it) }
        remote = null
        return paused
    }

    fun cancelQueueSync() = remoteQueueSync.cancel()

    fun resume(r: Remote) = remoteCommand("remoteResume", JSONObject()) { r.playing = true }

    fun pause(r: Remote) = remoteCommand("remotePause", JSONObject()) { r.playing = false }

    fun seekTo(r: Remote, positionMs: Long) {
        val targetPos = positionMs.coerceAtLeast(0L)
        r.lastSeekAtMs = System.currentTimeMillis()
        remoteCommand("remoteSeek", JSONObject().put("position", targetPos)) {
            r.positionMs = targetPos
            r.lastSeekAtMs = System.currentTimeMillis()
        }
    }

    fun setVolume(r: Remote, v: Double) {
        val percent = (v * 100).roundToInt()
        remoteCommand("remoteVolume", JSONObject().put("percent", percent)) { r.volume = percent }
    }

    // ---- PlaybackRemote ------------------------------------------------------------------

    suspend fun startRemote(track: QueueTrack, ctx: LoadContext, startPositionMs: Long) {
        var handedOff = false
        try {
            val slice = pq.remoteSlice(track.itemId)
            if (slice.isEmpty()) {
                throw BridgeCoordinator.bridgeError(MyGoError.NOT_FOUND, "the remote entry is no longer queued")
            }
            val trackIds = slice.map { pq.item(it)?.trackId.orEmpty() }
            val position = startPositionMs.coerceAtLeast(0L)
            // Bound to the generation this load captured: no command once it moved on.
            val r = Remote(track.pluginId, ctx.sessionGen, slice, trackIds).apply {
                trackId = track.trackId
                durationMs = track.durationMs
                positionMs = position
            }
            val gen = ctx.loadGen
            // Not cancellable: once remotePlay went out, a superseded load must pause it again.
            val superseded = try {
                withContext(NonCancellable) {
                    playbackOpMutex.withLock {
                        withContext(Dispatchers.IO) {
                            remoteCallBlocking(r, "remotePlay", remotePlayParams(trackIds, position))
                            val stale = gen != loadGen
                            if (stale || !desiredPlaying) {
                                // Compensate: the listener moved on (or paused) while remotePlay was in flight
                                // (only while the session is still r's: never under a replacement account).
                                try {
                                    remoteCallBlocking(r, "remotePause", "null")
                                } catch (e: Exception) {
                                    Log.d(TAG, "compensating remotePause: ${BridgeCoordinator.describeSanitized(e)}")
                                }
                            }
                            stale
                        }
                    }
                }
            } catch (_: RemoteSessionExpired) {
                if (gen != loadGen) return
                throw BridgeCoordinator.bridgeError(
                    MyGoError.UNAVAILABLE,
                    "the plugin's account or settings changed before remote playback started; play again",
                )
            }
            if (superseded) return
            if (!loader.stillLoading(ctx)) return
            r.playing = desiredPlaying
            remote = r
            handedOff = true
            loader.handOffRemote(Loaded(track, ctx, "", playedReported = true, started = true))
            pq.resetErrors()
            publish()
            // Re-sync immediately if the queue, shuffle, or repeat mode changed while remotePlay was in flight.
            syncRemoteQueue()
            startRemotePolling(r)
        } finally {
            if (!handedOff) loader.abandonLoad(ctx)
        }
    }

    private fun remotePlayParams(trackIds: List<String>, positionMs: Long): String =
        JSONObject().put("ids", JSONArray(trackIds)).put("start", 0).put("position", positionMs.coerceAtLeast(0L)).toString()

    /**
     * After a queue change while a remote device plays: when the current
     * entry's slice ([PlayQueue.remoteSlice]) is no longer what the device
     * acknowledged having ahead of it, remotePlay again with the new slice
     * from the current entry, at its current position (paused again when the
     * listener paused). One sync is in flight at a time and the queue is
     * compared again whenever one ends ([RemoteQueueSync]), so a change made
     * meanwhile (an undo restoring the old slice) still reaches the device.
     * The current entry itself changing is a load's job.
     */
    fun syncRemoteQueue() {
        remoteQueueSync.request()
    }

    /** The live device and its current entry's slice, while the device is on the queue's current entry. */
    private fun desiredRemoteSlice(): RemoteQueueSync.Want<RemoteSyncTarget>? {
        val r = liveRemote() ?: return null
        val itemId = pq.currentItemId
        if (itemId.isEmpty() || r.itemIds.getOrNull(r.index) != itemId) return null
        val slice = pq.remoteSlice(itemId)
        if (slice.isEmpty()) return null
        return RemoteQueueSync.Want(RemoteSyncTarget(r, loadGen), slice)
    }

    /** remotePlay of slice; its commit maps the device's queue to slice (only while the target is current). */
    private suspend fun sendRemoteSlice(t: RemoteSyncTarget, slice: List<String>): () -> Unit {
        val r = t.remote
        val trackIds = slice.map { pq.item(it)?.trackId.orEmpty() }
        val position = r.positionMs
        // remotePlay failing fails the sync; a failed follow-up remotePause
        // does not: the device has the slice either way (playSliceThenPause).
        val pauseError = playbackOpMutex.withLock {
            withContext(Dispatchers.IO) {
                playSliceThenPause(
                    play = { remoteCallBlocking(r, "remotePlay", remotePlayParams(trackIds, position)) },
                    pause = if (desiredPlaying) null else ({ remoteCallBlocking(r, "remotePause", "null") }),
                )
            }
        }
        // Committed ONLY after remotePlay succeeded so polling never
        // misinterprets the old device queue if the remote call failed.
        return {
            if (remote === r && t.loadGen == loadGen) {
                r.itemIds = slice
                r.trackIds = trackIds
                r.index = 0
                r.lastSeekAtMs = System.currentTimeMillis()
                if (pauseError == null) {
                    status.clearError()
                } else if (pauseError !is RemoteSessionExpired) {
                    // remotePlay left it playing (polling keeps r.playing honest from here).
                    r.playing = true
                    status.setError(pauseError)
                }
                publish()
                if (pauseError is RemoteSessionExpired) dropExpiredRemote(r)
            }
        }
    }

    private fun remoteSyncFailed(t: RemoteSyncTarget, error: Throwable) {
        val r = t.remote
        if (error is RemoteSessionExpired) {
            dropExpiredRemote(r)
            return
        }
        if (remote === r && t.loadGen == loadGen) {
            status.setError(error)
            publish()
        }
    }

    /** Whether r's plugin is still in the session generation r was started under. */
    private fun remoteSessionCurrent(r: Remote): Boolean =
        BridgeCoordinator.sessionGen(r.pluginId) == r.sessionGen

    /**
     * The one way a remote engine call goes out (IO, under [playbackOpMutex]):
     * only while r's session generation is current, and its answer only when
     * it still is afterwards; else [RemoteSessionExpired].
     */
    private fun remoteCallBlocking(r: Remote, method: String, params: String): String {
        if (!remoteSessionCurrent(r)) throw RemoteSessionExpired()
        val data = BridgeCoordinator.callBlocking(r.pluginId, method, params)
        if (!remoteSessionCurrent(r)) throw RemoteSessionExpired()
        return data
    }

    /** The remote device, unless its session expired (then it is dropped locally first): null. */
    fun liveRemote(): Remote? {
        val r = remote ?: return null
        if (remoteSessionCurrent(r)) return r
        dropExpiredRemote(r)
        return null
    }

    /**
     * r's plugin moved to another session generation (account switch, sign-out,
     * uninstall): forget the device locally, sending it nothing (no
     * compensating pause under the replacement account). The current entry
     * stays; play() resolves it afresh under the new session.
     */
    private fun dropExpiredRemote(r: Remote) {
        if (remote !== r) return
        Log.i(TAG, "remote playback session expired; the device is no longer controlled")
        remoteQueueSync.cancel()
        stopRemotePolling()
        status.resumeAt(r.positionMs)
        remote = null
        loader.forgetCurrent()
        status.wantPlaying(false)
        status.setError("the plugin's account changed; remote playback was stopped here", "unavailable")
        persist(immediate = true, positionMs = status.resumePositionMs)
        svc.sessions.releaseHeldSession()
        publish()
    }

    /** Remote commands go out one at a time, in order, with remote start / pause transitions. */
    private suspend fun remoteCall(r: Remote, method: String, params: JSONObject): String =
        playbackOpMutex.withLock {
            withContext(Dispatchers.IO) { remoteCallBlocking(r, method, params.toString()) }
        }

    private fun remoteCommand(method: String, params: JSONObject, onOk: () -> Unit) {
        val r = liveRemote() ?: return
        val gen = loadGen
        scope.launch {
            try {
                remoteCall(r, method, params)
                if (remote === r && gen == loadGen) {
                    onOk()
                    status.clearError()
                    publish()
                    if (method == "remoteResume") startRemotePolling(r)
                    if (method == "remotePause") persist(immediate = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: RemoteSessionExpired) {
                dropExpiredRemote(r)
            } catch (t: Throwable) {
                if (remote === r && gen == loadGen) {
                    status.setError(t)
                    publish()
                }
            }
        }
    }

    /** remoteState polling adapted to playback state and foreground visibility ([RemotePollPolicy]). */
    private fun startRemotePolling(r: Remote, immediate: Boolean = false) {
        if (!visibilityHooked && !svc.destroyed) {
            visibilityHooked = true
            AppVisibility.addListener(onVisibility)
        }
        remotePoll?.cancel()
        remotePoll = scope.launch {
            var bgPausedSince = 0L
            var first = immediate
            while (isActive && remote === r) {
                if (first) {
                    first = false
                } else {
                    val fg = AppVisibility.isForeground
                    val bgPausedMs = if (!r.playing && !fg) {
                        val now = SystemClock.uptimeMillis()
                        if (bgPausedSince == 0L) bgPausedSince = now
                        (now - bgPausedSince).coerceAtLeast(0L)
                    } else {
                        bgPausedSince = 0L
                        0L
                    }
                    val waitMs = RemotePollPolicy.nextDelayMs(r.playing, fg, bgPausedMs) ?: break
                    delay(waitMs)
                }
                if (remote !== r) break
                if (!remoteSessionCurrent(r)) {
                    dropExpiredRemote(r)
                    break
                }
                val gen = loadGen
                try {
                    val data = remoteCall(r, "remoteState", JSONObject())
                    if (remote !== r || gen != loadGen) continue
                    // The answer of a session that expired meanwhile is not applied.
                    if (!remoteSessionCurrent(r)) {
                        dropExpiredRemote(r)
                        break
                    }
                    val st = if (data == "null") null else JSONObject(data)
                    if (st == null) {
                        // Nothing playing there (any more).
                        r.playing = false
                    } else {
                        val prevPos = r.positionMs
                        r.playing = st.optBoolean("playing", r.playing)
                        r.positionMs = st.optLong("position", r.positionMs)
                        r.durationMs = st.optLong("duration", r.durationMs)
                        r.volume = st.optInt("volume", r.volume)
                        val tid = st.optString("trackId")
                        val recentlySeeked = System.currentTimeMillis() - r.lastSeekAtMs < 4_000L
                        val idx = remoteAdvanceIndex(
                            trackIds = r.trackIds,
                            currentIndex = r.index,
                            currentTrackId = r.trackId,
                            reportedTrackId = tid,
                            prevPosMs = prevPos,
                            newPosMs = r.positionMs,
                            durationMs = r.durationMs,
                            recentlySeeked = recentlySeeked,
                        )
                        if (tid.isNotEmpty() && (tid != r.trackId || idx >= 0)) {
                            r.trackId = tid
                            val track = if (idx >= 0) r.itemIds.getOrNull(idx)?.let { pq.item(it) } else null
                            val ctx = loader.current?.ctx
                            if (track != null && ctx != null) {
                                r.index = idx
                                pq.moveTo(track.itemId)
                                loader.followRemote(
                                    Loaded(
                                        track,
                                        ctx.copy(trackId = track.trackId, itemId = track.itemId),
                                        "",
                                        playedReported = true,
                                        started = true,
                                    ),
                                )
                                persist(immediate = true, positionMs = r.positionMs)
                            }
                        }
                    }
                    status.clearError()
                    publish()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: RemoteSessionExpired) {
                    dropExpiredRemote(r)
                    break
                } catch (t: Throwable) {
                    if (remote === r && gen == loadGen) {
                        status.setError(t)
                        publish()
                    }
                    delay(4_000L)
                }
            }
        }
    }

    fun stopRemotePolling() {
        remotePoll?.cancel()
        remotePoll = null
    }

    fun release() {
        stopRemotePolling()
        AppVisibility.removeListener(onVisibility)
        visibilityHooked = false
    }

    /**
     * remotePause on a device being left, queued on [playbackOpMutex] right now
     * (undispatched), so it lands before any later remotePlay; to wait for.
     */
    private fun pauseRemoteOrdered(r: Remote): Job =
        PlayerController.background.launch(start = CoroutineStart.UNDISPATCHED) {
            playbackOpMutex.withLock {
                withContext(Dispatchers.IO) {
                    try {
                        // Never under another account: a device of an expired session is only forgotten.
                        remoteCallBlocking(r, "remotePause", "null")
                    } catch (e: Exception) {
                        Log.d(TAG, "remotePause on leaving a device: ${BridgeCoordinator.describeSanitized(e)}")
                    }
                }
            }
        }
}

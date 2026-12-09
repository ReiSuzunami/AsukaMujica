package mygo_core.listen

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import mygo_core.CallResult
import mygo_core.QueueTrack
import mygo_core.player.MyGoMediaSessionService
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.NativeBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Process-wide Listen Together coordinator owned by [MyGoMediaSessionService] (spec §2, §5).
 * Main thread only except where Go callbacks hop onto [mainHandler].
 */
@OptIn(UnstableApi::class)
internal class ListenController(private val svc: MyGoMediaSessionService) {
    companion object {
        private const val TAG = "MyGoListen"
        const val DEFAULT_SIGNAL_URL = "https://jam.asuka-mujica.rei.ci"
        private const val DRIFT_POLL_INTERVAL_MS = 2_000L
        private const val MAX_NICKNAME_LEN = 24
        @Volatile private var pendingNickname: String = ""

        fun sanitizeNickname(raw: String): String =
            raw.replace(Regex("[\\r\\n\\t\\u0000-\\u001F\\u007F]"), " ").trim().take(MAX_NICKNAME_LEN)

        fun setStoredNickname(raw: String) { pendingNickname = sanitizeNickname(raw) }
        fun currentUiState(): ListenUiState = ListenUiHub.current()
        fun addUiListener(listener: (ListenUiState) -> Unit): () -> Unit = ListenUiHub.addListener(listener)
    }

    /** Single source of truth gating PlaybackStatePublisher persistence & CrossfadeController. */
    @Volatile var active: Boolean = false; private set

    private var roomId = ""; private var isHost = false; private var localPeerId = ""; private var remotePeerId = ""; private var remoteNickname = ""; private var roomCode = ""
    private var joinUrl = ""; private var roomCacheDir: File? = null; private var connStatus = "idle"
    private var lastRttMs = 0L; private var lastError = ""; private var clockCalibrated = false; private var localMutedPause = false
    private var roomTransition = ""; private val handoff = LtSeamlessHandoff(svc)
    private var currentLyricsJson = ""; private var currentLyricsItemId = ""; private var lyricsVersion = 0L
    private var sequencer: LtSequencer? = null
    private var appliedSnapshot = LtWireSnapshot(); private var appliedPlayRev = -1L; private var appliedSeekSeq = -1L; private var appliedBlobId = ""

    private val privateTracks = LinkedHashMap<String, QueueTrack>()
    private val unackedGuestTracks = LinkedHashMap<String, QueueTrack>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingGuest = GuestPendingQueue(mainHandler)
    private var deferredFillRev = -1L
    private val drift = LtDriftPoller(mainHandler, DRIFT_POLL_INTERVAL_MS, { active && connStatus == "connected" && !appliedSnapshot.paused && !localMutedPause }) { checkPlaybackDrift() } // only while really playing

    private val transfer = ListenBlobTransfer(
        svc = svc, mainHandler = mainHandler, isRoomActive = { id -> active && roomId == id },
        onSourceReady = { itemId, playRev, meta, replacingOld -> if (replacingOld != null) reportSourceReplaceBlob(itemId, playRev, replacingOld, meta) else reportSourceReady(itemId, playRev, meta) },
        onSourceFailed = { itemId, playRev, reason -> reportSourceFailed(itemId, playRev, reason) },
        onReceiverTransportAbort = { bid, _ -> mainHandler.post { if (active && appliedBlobId == bid) appliedBlobId = "" } },
    )
    private val extras = ListenExtrasTransfer(
        mainHandler = mainHandler, isRoomActive = { id -> active && roomId == id },
        onArtworkReady = { itemId, path -> if (active && appliedSnapshot.currentItemId == itemId) svc.loader.updateLtArtwork(itemId, path) },
        onLyricsReady = { itemId, raw -> if (active && appliedSnapshot.currentItemId == itemId) { currentLyricsJson = raw; currentLyricsItemId = itemId; lyricsVersion++; emitUiState() } },
        onSourceExtrasPublished = { itemId, playRev, artId, lyrId -> reportSourceExtras(itemId, playRev, artId, lyrId) },
    )
    private val port = object : LtRoomPort {
        override val roomId: String get() = this@ListenController.roomId; override val roomDir: File? get() = roomCacheDir; override val snapshot: LtWireSnapshot get() = appliedSnapshot
        override val localPeerId: String get() = this@ListenController.localPeerId; override val remotePeerId: String get() = this@ListenController.remotePeerId
        override val connected: Boolean get() = connStatus == "connected"; override fun isRoomActive(id: String) = active && this@ListenController.roomId == id
        override fun roomNowMs(): Long? = this@ListenController.roomNowMs().let { (now, cal) -> now.takeIf { cal } }; override fun privateTrack(itemId: String) = privateTracks[itemId]
        override fun send(type: String, payload: JSONObject) { sendWire(type, payload) }
    }
    private val prefetch = ListenPrefetch(svc, transfer, mainHandler, port) // next-track preload at 70% + queue covers

    private fun newRoomItemId(): String = "r_" + UUID.randomUUID().toString().replace("-", "").take(12)
    internal fun isGuestReadOnly(): Boolean = active && !isHost && appliedSnapshot.guestPolicy == LtGuestPolicy.READ_ONLY

    // ---- Room Lifecycle (§5.3 Pre-Room Queue Preservation Barrier) -------------------------

    fun setLocalNickname(raw: String) {
        val clean = sanitizeNickname(raw); pendingNickname = clean
        if (active && connStatus == "connected") sendWire("peer.hello", JSONObject().put("nickname", clean))
    }

    fun createRoom(signalUrl: String): CallResult {
        val url = signalUrl.trim().ifEmpty { DEFAULT_SIGNAL_URL }
        if (!url.startsWith("https://") && !url.startsWith("http://")) return CallResult(false, "invalidUrl", "Invalid signaling server URL", "")
        val origin = if (active) null else handoff.capture()
        val res = startRoomCall(true, "create_room failed", deferPublish = origin != null) { LtBridgeClient.createRoom(svc.cacheDir.absolutePath, url) }
        if (res.ok && active && isHost && origin != null) seedFromOrigin(origin)
        roomTransition = ""; emitUiState(); svc.publisher.publish()
        return if (res.ok) res.copy(data = joinUrl) else res
    }

    /** Host-only: the private queue becomes the room queue; its current track continues (position + paused kept). */
    private fun seedFromOrigin(origin: LtSeamlessHandoff.Origin) {
        val seeded = sequencer?.let { handoff.seed(it, origin, localPeerId, roomNowMs().first, ::newRoomItemId) } ?: return
        for (e in seeded.entries) privateTracks[e.roomItemId] = e.track.copy(itemId = e.roomItemId)
        broadcastAndApply(seeded.snapshot, includeQueue = true)
    }

    fun joinRoom(inviteUrl: String, signalUrlOverride: String = ""): CallResult =
        startRoomCall(false, "join_room failed", inviteUrl.trim()) { LtBridgeClient.joinRoom(svc.cacheDir.absolutePath, inviteUrl.trim(), signalUrlOverride.trim()) }
            .also { roomTransition = ""; emitUiState() }

    private fun startRoomCall(host: Boolean, fallbackErr: String, defaultInvite: String = "", deferPublish: Boolean = false, call: () -> JSONObject): CallResult {
        roomTransition = "entering"; emitUiState()
        if (!enterRoomBarrier()) { roomTransition = ""; emitUiState(); return CallResult(false, "internalError", "Failed to preserve queue before room entry", "") }
        val env = call()
        if (!env.optBoolean("ok")) { exitRoomRestore(); return CallResult(false, env.optString("code", "internalError"), BridgeCoordinator.sanitizeMessage(env.optString("error", fallbackErr)), "") }
        val d = env.getJSONObject("data")
        startRoomRuntime(d.getString("roomId"), host, d.getString("peerId"), d.optString("roomCode"), d.optString("joinUrl").ifEmpty { defaultInvite }, d.optString("cacheDir"), deferPublish)
        return CallResult(true, "", "", roomId)
    }

    fun canSeekDeferredSeed(): Boolean = active && isHost && appliedSnapshot.phase == LtPhase.PREPARING && appliedSnapshot.paused && appliedSnapshot.currentItem()?.itemId == handoff.seededRoomItemId

    fun leaveRoom() { if (active) exitRoomRestore(userInitiated = true) }

    private fun enterRoomBarrier(): Boolean {
        if (active) exitRoomRestore()
        svc.publisher.ensureHydrated()
        if (!svc.publisher.persistForRoomEntrySync()) return false
        active = true; svc.crossfade.cancelDecks(); svc.stopAll(); svc.pq.set(emptyList(), 0); svc.status.resumeAt(0L)
        return true
    }

    private fun startRoomRuntime(newRoomId: String, host: Boolean, peerId: String, code: String, inviteUrl: String, cacheDirPath: String, deferPublish: Boolean = false) {
        roomId = newRoomId; isHost = host; localPeerId = peerId; remotePeerId = ""; remoteNickname = ""; roomCode = code; joinUrl = inviteUrl
        val dir = if (cacheDirPath.isNotEmpty()) File(cacheDirPath) else File(svc.cacheDir, "lt/$newRoomId")
        roomCacheDir = dir; extras.setActiveRoomDir(dir)
        connStatus = "connecting"; lastRttMs = 0L; lastError = ""; clockCalibrated = host; localMutedPause = false
        clearLyricsState()
        privateTracks.clear(); unackedGuestTracks.clear(); pendingGuest.failAll("reset", "room restarted"); extras.cancelAll(newRoomId); prefetch.cancelAll()
        appliedSnapshot = LtWireSnapshot(); appliedPlayRev = -1L; appliedSeekSeq = -1L; appliedBlobId = ""
        sequencer = if (host) LtSequencer(svc.pq) else null
        NativeBridge.setHostCallbackEnabled(true)
        NativeBridge.ltEventHandler = { payload -> mainHandler.post { onGoEvent(payload) } }
        svc.updateWakeModeForTrack(null); svc.queuePlayer.refreshCommands(force = true)
        if (!deferPublish) { emitUiState(); svc.publisher.publish() }
    }

    private fun exitRoomRestore(endedError: String = "", userInitiated: Boolean = false) {
        val keepEntering = roomTransition == "entering"; roomTransition = "leaving"; emitUiState()
        val exitPlan = handoff.planExit(userInitiated, endedError, appliedSnapshot, localMutedPause, privateTracks[appliedSnapshot.currentItemId]); handoff.beginExit()
        cancelDriftCheck(); val leavingRoomId = roomId; NativeBridge.ltEventHandler = null
        LtBridgeClient.leaveRoom(leavingRoomId)
        prefetch.cancelAll(); transfer.cancelSource(leavingRoomId); transfer.cancelReceiver(leavingRoomId); extras.cancelAll(leavingRoomId); extras.setActiveRoomDir(null)
        pendingGuest.failAll("disconnected", "left room")
        roomId = ""; isHost = false; localPeerId = ""; remotePeerId = ""; remoteNickname = ""; roomCode = ""; joinUrl = ""; roomCacheDir = null
        connStatus = "idle"; lastRttMs = 0L; lastError = endedError; clockCalibrated = false; localMutedPause = false
        clearLyricsState()
        sequencer = null; appliedSnapshot = LtWireSnapshot(); appliedPlayRev = -1L; appliedSeekSeq = -1L; appliedBlobId = ""
        privateTracks.clear(); unackedGuestTracks.clear()
        // Gate stays CLOSED through stopAll + room clear + re-hydration (§5.3).
        svc.stopAll(); svc.pq.set(emptyList(), 0); svc.status.resumeAt(0L); svc.publisher.resetHydrated(); svc.publisher.ensureHydrated()
        active = false; roomTransition = if (keepEntering) "entering" else ""; handoff.finishExit(exitPlan)
        // Publish the restored track before the UI sees listenActive=false (never hasTrack=false + inactive).
        svc.updateWakeModeForTrack(svc.pq.current()); svc.queuePlayer.refreshCommands(force = true); svc.publisher.publish(); emitUiState()
    }

    internal fun handoffArtworkFor(itemId: String): String = handoff.artworkFor(itemId, active).ifEmpty { if (active) prefetch.artworkPathFor(itemId) else "" } // §3.3: local UI only, never on the wire
    internal fun decorateQueue(snapshot: mygo_core.QueueSnapshot): mygo_core.QueueSnapshot = prefetch.decorate(snapshot)
    private fun clearLyricsState() { if (currentLyricsJson.isNotEmpty() || currentLyricsItemId.isNotEmpty()) { currentLyricsJson = ""; currentLyricsItemId = ""; lyricsVersion++ } }

    private fun emitUiState() = ListenUiHub.publish(ListenUiState(
        active = active, roomId = roomId, role = if (!active) "" else if (isHost) "host" else "guest",
        status = connStatus, peerId = localPeerId, remotePeerId = remotePeerId, remoteNickname = remoteNickname, roomCode = roomCode, joinUrl = joinUrl,
        guestPolicy = appliedSnapshot.guestPolicy, phase = appliedSnapshot.phase, rttMs = lastRttMs, error = lastError,
        lyricsJson = currentLyricsJson, lyricsItemId = currentLyricsItemId, lyricsVersion = lyricsVersion, transition = roomTransition,
    ))

    // ---- Public Room Intents (Service / UI / MediaSession / Bluetooth) ---------------------

    fun setGuestPolicy(policy: String): CallResult {
        if (!active || !isHost) return CallResult(false, "host_only", "Only host can change guest policy", "")
        val seq = sequencer ?: return CallResult(false, "internalError", "no sequencer", "")
        val res = seq.commitSetGuestPolicy(policy, fromGuest = false)
        res.snapshot?.let { broadcastAndApply(it, includeQueue = false) }
        return CallResult(res.ok, res.errorCode, res.errorCode, seq.guestPolicy)
    }

    fun onLocalAudioNoisyPause() {
        if (!active) return
        localMutedPause = true; cancelDriftCheck()
        if (svc.isPlayerInitialized() && svc.exo.playWhenReady) svc.exo.pause()
        svc.status.wantPlaying(false); svc.publisher.publish()
    }

    fun onUserPlay() {
        if (!active) return
        val wasLocalPaused = localMutedPause; localMutedPause = false
        if (isGuestReadOnly() || (wasLocalPaused && appliedSnapshot.phase == LtPhase.PLAYING && !appliedSnapshot.paused)) {
            if (appliedSnapshot.phase == LtPhase.PLAYING && !appliedSnapshot.paused && svc.isPlayerInitialized()) {
                svc.exo.seekTo(expectedPositionSafe(appliedSnapshot)); svc.exo.playWhenReady = true; svc.exo.play()
                svc.status.wantPlaying(true); svc.publisher.publish(); scheduleDriftCheck()
            }
            return
        }
        dispatchTransport("play", JSONObject().put("expectedPlayRev", appliedSnapshot.playRev)) { it.commitPlay(appliedSnapshot.playRev, false, roomNowMs().first) }
    }

    fun onUserPause() {
        if (!active) return
        if (isGuestReadOnly()) {
            localMutedPause = true; cancelDriftCheck(); if (svc.isPlayerInitialized()) svc.exo.pause(); svc.status.wantPlaying(false); svc.publisher.publish(); return
        }
        dispatchTransport("pause", JSONObject().put("expectedPlayRev", appliedSnapshot.playRev)) { it.commitPause(appliedSnapshot.playRev, false, roomNowMs().first) }
    }

    fun onUserSeek(posMs: Long) {
        val pos = posMs.coerceAtLeast(0L)
        dispatchTransport("seek", JSONObject().put("expectedPlayRev", appliedSnapshot.playRev).put("positionMs", pos)) { it.commitSeek(appliedSnapshot.playRev, pos, false, roomNowMs().first) }
    }
    fun onUserSkipNext(): Deferred<Unit> = CompletableDeferred(Unit).also { val r = appliedSnapshot.playRev; dispatchTransport("skipNext", JSONObject().put("expectedPlayRev", r)) { s -> s.commitSkipNext(r, false, roomNowMs().first) } }
    fun onUserSkipPrev(): Deferred<Unit> = CompletableDeferred(Unit).also { val r = appliedSnapshot.playRev; dispatchTransport("skipPrev", JSONObject().put("expectedPlayRev", r)) { s -> s.commitSkipPrev(r, false, roomNowMs().first) } }
    fun onUserPlayItem(itemId: String): Deferred<Unit> = CompletableDeferred(Unit).also { val r = appliedSnapshot.playRev; dispatchTransport("playItem", JSONObject().put("itemId", itemId).put("expectedPlayRev", r)) { s -> s.commitPlayItem(itemId, r, false, roomNowMs().first) } }
    fun onUserStepQueue(delta: Int, itemId: String): String {
        if (!active || isGuestReadOnly()) return ""
        if (itemId.isNotEmpty()) { onUserPlayItem(itemId); return itemId }
        if (delta > 0) onUserSkipNext() else if (delta < 0) onUserSkipPrev()
        return svc.pq.currentItemId
    }
    fun onUserSetRepeat(mode: String) = dispatchTransport("setRepeat", JSONObject().put("mode", mode)) { it.commitSetRepeat(mode, false) }
    fun onUserSetShuffle(enabled: Boolean) {
        if (!active || isGuestReadOnly()) return
        if (isHost) sequencer?.commitSetShuffle(enabled, false)?.snapshot?.let { broadcastAndApply(it, true) } else sendIntent("setShuffle", JSONObject().put("enabled", enabled))
    }
    fun onUserSetPlayMode(shuffle: Boolean, repeatMode: String) {
        if (!active || isGuestReadOnly()) return
        if (isHost) sequencer?.commitSetPlayMode(shuffle, repeatMode, false)?.snapshot?.let { broadcastAndApply(it, true) }
        else sendIntent("setPlayMode", JSONObject().put("shuffle", shuffle).put("repeat", repeatMode))
    }
    fun onUserRemove(itemId: String): Deferred<Unit> = CompletableDeferred(Unit).also { onUserRemoveAsync(itemId) }

    fun onUserRemoveAsync(itemId: String): Deferred<CallResult> {
        if (!active) return CompletableDeferred(CallResult(false, "not_in_room", "not in room", ""))
        if (isGuestReadOnly()) return CompletableDeferred(CallResult(false, LtGuestPolicy.READ_ONLY, "Host set room to read-only", ""))
        return if (isHost) {
            val res = sequencer!!.commitRemove(itemId, false, roomNowMs().first)
            if (res.ok) { privateTracks.remove(itemId); res.snapshot?.let { broadcastAndApply(it, true) } }
            CompletableDeferred(CallResult(res.ok, res.errorCode, res.errorCode, ""))
        } else {
            pendingGuest.send(connStatus == "connected", emptyList()) { reqId -> sendIntent("remove", JSONObject().put("itemId", itemId), reqId) }
        }
    }

    fun onUserEnqueueNextAsync(track: QueueTrack): Deferred<CallResult> = commitSingleTrackAsync(track, "enqueueNext") { s, w -> s.commitEnqueueNext(w, false, roomNowMs().first) }
    fun onUserPickNowAsync(track: QueueTrack): Deferred<CallResult> = commitSingleTrackAsync(track, "pick") { s, w -> s.commitPick(w, false, roomNowMs().first) }

    private fun commitSingleTrackAsync(track: QueueTrack, action: String, hostCommit: (LtSequencer, LtWireItem) -> LtCommitResult): Deferred<CallResult> {
        if (!active) return CompletableDeferred(CallResult(false, "not_in_room", "not in room", ""))
        if (isGuestReadOnly()) return CompletableDeferred(CallResult(false, LtGuestPolicy.READ_ONLY, "Host set room to read-only", ""))
        if (track.remoteMode) return CompletableDeferred(CallResult(false, "unsupported", "Remote-mode tracks unsupported in Listen Together", ""))
        val id = newRoomItemId(); val copied = track.copy(itemId = id)
        val wire = LtWireItem.sanitize(track, id, localPeerId)
        return if (isHost) {
            val res = hostCommit(sequencer!!, wire)
            if (res.ok && id in res.acceptedIds) privateTracks[id] = copied
            res.snapshot?.let { broadcastAndApply(it, includeQueue = true) }
            CompletableDeferred(CallResult(res.ok, res.errorCode, res.errorCode, res.toAckJson().toString()))
        } else {
            unackedGuestTracks[id] = copied
            pendingGuest.send(connStatus == "connected", listOf(id to copied)) { reqId -> sendIntent(action, JSONObject().put("item", wire.toJson()), reqId) }
        }
    }

    fun onUserAppendBatchAsync(tracks: List<QueueTrack>): Deferred<CallResult> {
        if (!active) return CompletableDeferred(CallResult(false, "not_in_room", "not in room", ""))
        if (isGuestReadOnly()) return CompletableDeferred(CallResult(false, LtGuestPolicy.READ_ONLY, "Host set room to read-only", ""))
        val playable = tracks.filter { !it.remoteMode }.take(LtSequencer.MAX_QUEUE_SIZE)
        if (playable.isEmpty()) return CompletableDeferred(CallResult(false, "unsupported", "No playable tracks", ""))
        val pairs = playable.map { val id = newRoomItemId(); id to it.copy(itemId = id) }
        val wireItems = pairs.map { (id, t) -> LtWireItem.sanitize(t, id, localPeerId) }
        return if (isHost) {
            val res = sequencer!!.commitAppend(wireItems, false, roomNowMs().first)
            val acceptedSet = res.acceptedIds.toHashSet()
            for ((id, t) in pairs) if (id in acceptedSet) privateTracks[id] = t
            if (res.acceptedIds.isNotEmpty()) res.snapshot?.let { broadcastAndApply(it, includeQueue = true) }
            CompletableDeferred(CallResult(res.ok, res.errorCode, res.errorCode, res.toAckJson().toString()))
        } else {
            for ((id, t) in pairs) unackedGuestTracks[id] = t
            val arr = JSONArray().apply { wireItems.forEach { put(it.toJson()) } }
            pendingGuest.send(connStatus == "connected", pairs) { reqId -> sendIntent("append", JSONObject().put("items", arr), reqId) }
        }
    }

    fun onLocalTrackEnded() {
        if (!active) return
        val curPlayRev = appliedSnapshot.playRev
        if (isHost) sequencer?.onTrackEnded(curPlayRev, roomNowMs().first, fromGuest = false)?.let { broadcastAndApply(it, includeQueue = false) }
        else if (!isGuestReadOnly()) sendIntent("trackEnded", JSONObject().put("expectedPlayRev", curPlayRev))
    }

    fun onPluginRevoked(pluginId: String) {
        if (!active || pluginId.isEmpty()) return
        prefetch.onPluginRevoked(pluginId)
        val audioMatch = transfer.activeSourcePluginId == pluginId && transfer.activeSourceBlobId.isNotEmpty()
        val extrasMatch = extras.activeSourcePluginId == pluginId
        if (extrasMatch) { extras.cancelAll(roomId); clearLyricsState(); emitUiState() }
        if (audioMatch) {
            val itemId = appliedSnapshot.currentItemId; val playRev = appliedSnapshot.playRev
            transfer.cancelSource(roomId); reportSourceFailed(itemId, playRev, "revoked")
        }
    }

    private fun dispatchTransport(action: String, fields: JSONObject, hostOp: (LtSequencer) -> LtCommitResult) {
        if (!active || isGuestReadOnly()) return
        if (isHost) sequencer?.let(hostOp)?.snapshot?.let { broadcastAndApply(it, includeQueue = false) }
        else sendIntent(action, fields)
    }

    // ---- Go Events & Wire Dispatch --------------------------------------------------------

    private fun onGoEvent(ev: JSONObject) {
        if (!active || ev.optString("roomId") != roomId) return
        when (ev.optString("type")) {
            "room.connecting" -> { connStatus = "connecting"; emitUiState() }
            // The short code failed to publish or was used up: offer only the full invite link.
            "room.code" -> { roomCode = ev.optString("roomCode"); emitUiState() }
            "room.reconnecting" -> { connStatus = "reconnecting"; lastError = LtConnError.onReconnecting(lastError, ev.optString("reason"), ev.optInt("failStreak")); cancelDriftCheck(); emitUiState() }
            "room.waiting" -> { connStatus = "connecting"; lastError = LtConnError.onSignalOk(lastError); emitUiState() }
            "room.connected" -> {
                connStatus = "connected"; remotePeerId = ev.optString("remotePeer"); lastError = ""
                sendWire("peer.hello", JSONObject().put("nickname", pendingNickname)); emitUiState(); scheduleDriftCheck()
                if (isHost) sequencer?.snapshot()?.let { broadcastAndApply(it, includeQueue = true) } else transfer.resendActiveSource(appliedSnapshot)
                prefetch.onConnected()
            }
            "room.disconnected" -> {
                connStatus = "reconnecting"; appliedBlobId = ""; prefetch.onDisconnected()
                pendingGuest.failAll("disconnected", "Connection interrupted")
                cancelDriftCheck(); emitUiState()
            }
            "peer.left" -> {
                if (!isHost) { exitRoomRestore(endedError = "host_left"); return }
                connStatus = "connecting"; remotePeerId = ""; remoteNickname = ""; appliedBlobId = ""; lastError = ""; prefetch.onPeerLeft()
                cancelDriftCheck(); emitUiState()
            }
            "clock.sync" -> {
                val firstCal = !clockCalibrated; clockCalibrated = true; lastRttMs = ev.optLong("rttMs", 0L); emitUiState()
                if (firstCal && appliedSnapshot.phase == LtPhase.PLAYING) checkPlaybackDrift()
            }
            "blob.progress" -> if (!extras.onBlobProgress(ev) && !prefetch.onBlobProgress(ev)) transfer.onRecvBlobProgress(ev)
            "wire.msg" -> {
                val payloadRaw = ev.optString("payload")
                val payload = if (payloadRaw.isBlank()) JSONObject() else runCatching { JSONObject(payloadRaw) }.getOrElse { JSONObject() }
                onWireMessage(ev.optString("msgType"), ev.optString("reqId"), payload)
            }
        }
    }

    private fun onWireMessage(msgType: String, reqId: String, payload: JSONObject) {
        when (msgType) {
            "peer.hello" -> { remoteNickname = sanitizeNickname(payload.optString("nickname")); emitUiState() }
            "snapshot" -> if (!isHost) LtWireSnapshot.fromJson(payload, appliedSnapshot).takeIf { it.rev >= appliedSnapshot.rev }?.let(::applySnapshotLocally)
            "intent" -> if (isHost) handleHostIntent(reqId, payload)
            "source.ready" -> if (isHost) LtBlobMeta.fromJson(payload.optJSONObject("blob"))?.let { b ->
                sequencer?.onSourceReady(remotePeerId, payload.optString("itemId"), payload.optLong("playRev", -1L), b, roomNowMs().first)?.let { broadcastAndApply(it, false) }
            }
            "source.failed" -> if (isHost) sequencer?.onSourceFailed(remotePeerId, payload.optString("itemId"), payload.optLong("playRev", -1L), roomNowMs().first)?.let { broadcastAndApply(it, false) }
            "source.replaceBlob" -> if (isHost) LtBlobMeta.fromJson(payload.optJSONObject("newBlob"))?.let { b ->
                sequencer?.onSourceReplaceBlob(remotePeerId, payload.optString("itemId"), payload.optLong("playRev", -1L), payload.optString("oldBlobId"), b, roomNowMs().first)?.let { broadcastAndApply(it, false) }
            }
            "source.extras" -> if (isHost) sequencer?.onSourceExtras(remotePeerId, payload.optString("itemId"), payload.optLong("playRev", -1L), payload.optString("artBlobId"), payload.optString("lyricsBlobId"))?.let { broadcastAndApply(it, false) }
            "ack" -> pendingGuest.onAck(reqId, payload) { id, track -> privateTracks[id] = track; unackedGuestTracks.remove(id) }
            "nack" -> payload.optString("code", "rejected").let { code -> pendingGuest.onNack(reqId, code); lastError = code; emitUiState() }
            else -> prefetch.onWire(msgType, payload) // source.preload / source.queueArt
        }
    }

    private fun handleHostIntent(reqId: String, payload: JSONObject) {
        val seq = sequencer ?: return
        val action = payload.optString("action")
        val now = roomNowMs().first
        if (action == "trackEnded") {
            seq.onTrackEnded(payload.optLong("expectedPlayRev", -1L), now, fromGuest = true)?.let { broadcastAndApply(it, false) }
            return
        }
        val res = LtIntentDispatch.applyGuestIntent(seq, remotePeerId, payload, now) ?: return
        if (!res.ok) { sendWire("nack", JSONObject().put("code", res.errorCode), reqId); return }
        if (reqId.isNotEmpty()) sendWire("ack", res.toAckJson(), reqId)
        res.snapshot?.let { broadcastAndApply(it, action in LtIntentDispatch.QUEUE_MUTATING_ACTIONS) }
    }

    private fun broadcastAndApply(snap: LtWireSnapshot, includeQueue: Boolean) {
        if (connStatus == "connected") sendWire("snapshot", snap.toJson(includeQueue))
        applySnapshotLocally(snap)
    }

    private fun applySnapshotLocally(snap: LtWireSnapshot) {
        val prevPolicy = appliedSnapshot.guestPolicy
        val prevPlayRev = appliedPlayRev; val prevSeekSeq = appliedSeekSeq; val prevBlobId = appliedBlobId
        appliedSnapshot = snap
        if (!isHost) {
            // Reconcile any unacked guest tracks that the host committed before a disconnect.
            for (it in snap.items) {
                if (it.sourcePeer == localPeerId && it.itemId !in privateTracks) {
                    unackedGuestTracks.remove(it.itemId)?.let { t -> privateTracks[it.itemId] = t }
                }
            }
            svc.pq.applyRoomSnapshot(snap.items.map { it.toDisplayQueueTrack() }, snap.playOrder, snap.currentItemId, snap.repeatMode, snap.shuffle)
        }
        if (prevPolicy != snap.guestPolicy) svc.queuePlayer.refreshCommands(force = true)
        val curBlobId = snap.blob?.blobId.orEmpty()
        val pendingReplaceForCur = transfer.activeSourceReplacingOld == curBlobId &&
            transfer.activeSourceItemId == snap.currentItemId && transfer.activeSourcePlayRev == snap.playRev
        if (transfer.activeSourceBlobId.isNotEmpty() && transfer.activeSourceBlobId != curBlobId && snap.phase != LtPhase.PREPARING && !pendingReplaceForCur) {
            transfer.cancelSource(roomId)
        }
        if (transfer.activeRecvBlobId.isNotEmpty() && transfer.activeRecvBlobId != curBlobId) transfer.cancelReceiver(roomId)
        val cacheDir = roomCacheDir ?: File(svc.cacheDir, "lt/$roomId")
        prefetch.onSnapshot(snap) // drops a preload whose item is no longer next-up (a just-current one stays for promotion)
        when (snap.phase) {
            LtPhase.EMPTY, LtPhase.ENDED -> {
                appliedPlayRev = snap.playRev; appliedSeekSeq = snap.seekSeq; appliedBlobId = ""; clearLyricsState()
                transfer.cancelSource(roomId); transfer.cancelReceiver(roomId); extras.cancelAll(roomId); svc.stopAll()
            }
            LtPhase.PREPARING -> {
                val changed = snap.playRev != prevPlayRev
                appliedPlayRev = snap.playRev; appliedSeekSeq = snap.seekSeq; appliedBlobId = ""
                val cur = snap.currentItem()
                // Paused seeded track stays deferred until playback starts, so connecting never auto-skips it.
                val deferFill = isHost && snap.paused && cur?.itemId == handoff.seededRoomItemId
                if (!changed && snap.seekSeq != prevSeekSeq && deferFill) svc.status.resumeAt(snap.positionMs.coerceAtLeast(0L))
                if (!changed && deferredFillRev == snap.playRev && !deferFill && cur != null) {
                    deferredFillRev = -1L; startSource(cacheDir, cur, snap.playRev)
                }
                if (changed) {
                    clearLyricsState(); extras.cancelAll(roomId); deferredFillRev = -1L
                    if (cur != null && cur.sourcePeer == localPeerId) {
                        if (deferFill) { deferredFillRev = snap.playRev; svc.status.resumeAt(snap.positionMs.coerceAtLeast(0L)) }
                        else startSource(cacheDir, cur, snap.playRev)
                    } else {
                        transfer.cancelSource(roomId); transfer.cancelReceiver(roomId)
                        svc.loader.applyLtPrepared(cur?.toDisplayQueueTrack(), null, 0L, !snap.paused && !localMutedPause, false)
                    }
                }
            }
            LtPhase.PLAYING -> {
                val meta = snap.blob
                val playRevChanged = snap.playRev != prevPlayRev
                val seekChanged = snap.seekSeq != prevSeekSeq
                val blobChanged = meta != null && meta.blobId != prevBlobId
                appliedPlayRev = snap.playRev; appliedSeekSeq = snap.seekSeq; appliedBlobId = meta?.blobId.orEmpty()
                val targetPos = expectedPositionSafe(snap)
                val wantPlay = !snap.paused && !localMutedPause
                svc.status.wantPlaying(wantPlay)
                val curItem = snap.currentItem()
                when {
                    meta != null && blobChanged -> {
                        val cur = curItem ?: return
                        val srcHandle = transfer.activeSourceHandle
                        if (cur.sourcePeer == localPeerId && srcHandle != null && transfer.activeSourceBlobId == meta.blobId) {
                            transfer.startPlayback(cur.toDisplayQueueTrack(), srcHandle, meta.mime, targetPos, wantPlay, true)
                            extras.prepareSourceExtras(roomId, cacheDir, cur.itemId, snap.playRev, privateTracks[cur.itemId])
                        } else if (!transfer.startReceiverPullAndPlay(roomId, cacheDir, cur, meta, targetPos, wantPlay, prefetch.takeReceiver(meta.blobId))) {
                            appliedBlobId = ""
                        }
                    }
                    (playRevChanged || seekChanged) && meta != null -> {
                        svc.exo.seekTo(targetPos); svc.exo.playWhenReady = wantPlay
                        if (wantPlay) svc.exo.play() else svc.exo.pause()
                    }
                    !wantPlay -> { if (svc.exo.playWhenReady) svc.exo.pause(); if (snap.paused) svc.exo.seekTo(targetPos) }
                    else -> {
                        if (clockCalibrated) LtClockDrift.driftTargetMs(snap, svc.exo.currentPosition.coerceAtLeast(0L), roomNowMs().first)?.let { svc.exo.seekTo(it) }
                        if (!svc.exo.playWhenReady) svc.exo.play()
                    }
                }
                if (meta != null && curItem != null && curItem.sourcePeer != localPeerId) extras.syncReceiverExtras(roomId, cacheDir, curItem.itemId, meta)
            }
        }
        scheduleDriftCheck(); emitUiState(); svc.publisher.publish()
    }

    /** Source side of a track switch: promote this peer's 70% preload of [cur] in place, else a cold fill. */
    private fun startSource(dir: File, cur: LtWireItem, playRev: Long) = prefetch.takeSource(cur.itemId)?.let { transfer.adoptPreloaded(it, dir, cur, privateTracks[cur.itemId], playRev) }
        ?: transfer.startSourcePreparation(roomId, dir, cur, privateTracks[cur.itemId], playRev, false, null)
    private fun expectedPositionSafe(snap: LtWireSnapshot): Long = roomNowMs().let { (now, cal) -> if (cal) LtClockDrift.expectedPositionMs(snap, now) else snap.positionMs.coerceAtLeast(0L) }
    private fun reportSourceReady(itemId: String, forPlayRev: Long, blob: LtBlobMeta) { if (isHost) sequencer?.onSourceReady(localPeerId, itemId, forPlayRev, blob, roomNowMs().first)?.let { broadcastAndApply(it, false) } else sendWire("source.ready", JSONObject().put("itemId", itemId).put("playRev", forPlayRev).put("blob", blob.toJson())) }
    private fun reportSourceFailed(itemId: String, forPlayRev: Long, reason: String) { if (isHost) sequencer?.onSourceFailed(localPeerId, itemId, forPlayRev, roomNowMs().first)?.let { broadcastAndApply(it, false) } else sendWire("source.failed", JSONObject().put("itemId", itemId).put("playRev", forPlayRev).put("reason", reason)) }
    private fun reportSourceExtras(itemId: String, forPlayRev: Long, artBlobId: String, lyricsBlobId: String) { if (isHost) sequencer?.onSourceExtras(localPeerId, itemId, forPlayRev, artBlobId, lyricsBlobId)?.let { broadcastAndApply(it, false) } else sendWire("source.extras", JSONObject().put("itemId", itemId).put("playRev", forPlayRev).put("artBlobId", artBlobId).put("lyricsBlobId", lyricsBlobId)) }
    private fun reportSourceReplaceBlob(itemId: String, forPlayRev: Long, oldBlobId: String, newBlob: LtBlobMeta) { if (isHost) sequencer?.onSourceReplaceBlob(localPeerId, itemId, forPlayRev, oldBlobId, newBlob, roomNowMs().first)?.let { broadcastAndApply(it, false) } else sendWire("source.replaceBlob", JSONObject().put("itemId", itemId).put("playRev", forPlayRev).put("oldBlobId", oldBlobId).put("newBlob", newBlob.toJson())) }
    private fun roomNowMs(): Pair<Long, Boolean> = if (active) LtBridgeClient.roomNowMs(roomId, isHost) else 0L to isHost
    private fun scheduleDriftCheck() = drift.schedule()
    private fun cancelDriftCheck() = drift.cancel()
    private fun checkPlaybackDrift() {
        if (!active || localMutedPause || !svc.isPlayerInitialized() || svc.exo.playbackState != Player.STATE_READY || !svc.exo.isPlaying) return
        val (now, cal) = roomNowMs()
        if (cal) LtClockDrift.driftTargetMs(appliedSnapshot, svc.exo.currentPosition.coerceAtLeast(0L), now)?.let { Log.i(TAG, "correcting room drift -> ${it}ms"); svc.exo.seekTo(it) }
    }
    private fun sendIntent(action: String, fields: JSONObject, reqId: String = ""): Boolean = sendWire("intent", fields.put("action", action), reqId)
    private fun sendWire(type: String, payload: JSONObject, reqId: String = ""): Boolean = if (active) LtBridgeClient.sendControl(roomId, type, payload, reqId) else false
}

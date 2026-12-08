package mygo_core.listen

import android.os.Handler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import mygo_core.CallResult
import mygo_core.QueueTrack
import mygo_core.runtime.NativeBridge
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Process-wide UI state hub for Listen Together status subscribers. */
internal object ListenUiHub {
    private val listeners = CopyOnWriteArrayList<(ListenUiState) -> Unit>()
    @Volatile private var last: ListenUiState = ListenUiState()

    fun current(): ListenUiState = last

    fun addListener(listener: (ListenUiState) -> Unit): () -> Unit {
        listeners.add(listener)
        listener(last)
        return { listeners.remove(listener) }
    }

    fun publish(state: ListenUiState) {
        last = state
        for (l in listeners) runCatching { l(state) }
    }
}

/** Tracks in-flight guest queue mutation intents awaiting host ack/nack with timeout & disconnect cleanup. */
internal class GuestPendingQueue(private val mainHandler: Handler) {
    companion object {
        private const val ACK_TIMEOUT_MS = 5_000L
    }

    private data class Entry(
        val pairs: List<Pair<String, QueueTrack>>,
        val deferred: CompletableDeferred<CallResult>,
        val timeoutTask: Runnable,
    )

    private val entries = LinkedHashMap<String, Entry>()

    fun send(
        connected: Boolean,
        pairs: List<Pair<String, QueueTrack>>,
        sendWithReqId: (reqId: String) -> Boolean,
    ): Deferred<CallResult> {
        if (!connected) return CompletableDeferred(CallResult(false, "disconnected", "Peer not connected", ""))
        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<CallResult>()
        val timeoutTask = Runnable {
            entries.remove(reqId)?.deferred?.complete(CallResult(false, "timeout", "Host did not acknowledge in time", ""))
        }
        entries[reqId] = Entry(pairs, deferred, timeoutTask)
        if (!sendWithReqId(reqId)) {
            entries.remove(reqId)
            return CompletableDeferred(CallResult(false, "disconnected", "Failed to send request to host", ""))
        }
        mainHandler.postDelayed(timeoutTask, ACK_TIMEOUT_MS)
        return deferred
    }

    fun onAck(reqId: String, payload: JSONObject, onAcceptedTrack: (String, QueueTrack) -> Unit) {
        val entry = entries.remove(reqId) ?: return
        mainHandler.removeCallbacks(entry.timeoutTask)
        val arr = payload.optJSONArray("acceptedIds") ?: JSONArray()
        val accepted = HashSet<String>(arr.length()).apply { for (i in 0 until arr.length()) add(arr.getString(i)) }
        for ((id, track) in entry.pairs) if (id in accepted) onAcceptedTrack(id, track)
        entry.deferred.complete(CallResult(true, "", "", payload.toString()))
    }

    fun onNack(reqId: String, code: String) {
        val entry = entries.remove(reqId) ?: return
        mainHandler.removeCallbacks(entry.timeoutTask)
        entry.deferred.complete(CallResult(false, code, code, ""))
    }

    fun failAll(code: String, message: String) {
        val snapshot = entries.values.toList()
        entries.clear()
        for (e in snapshot) {
            mainHandler.removeCallbacks(e.timeoutTask)
            e.deferred.complete(CallResult(false, code, message, ""))
        }
    }
}

/** Thin JSON wrapper over [NativeBridge.ltCall] for room control/clock/mailbox operations. */
internal object LtBridgeClient {
    fun getIdentity(identitySeedB64: String): String {
        val env = runCatching {
            JSONObject(NativeBridge.ltCall("get_identity", JSONObject().put("identitySeedB64", identitySeedB64).toString()))
        }.getOrNull() ?: return ""
        return if (env.optBoolean("ok")) env.optJSONObject("data")?.optString("peerId").orEmpty() else ""
    }

    fun createRoom(cacheDir: String, signalUrl: String): JSONObject =
        JSONObject(NativeBridge.ltCall("create_room", JSONObject().put("cacheDir", cacheDir).put("signalUrl", signalUrl).toString()))

    fun joinRoom(cacheDir: String, joinUrl: String, signalUrlOverride: String): JSONObject {
        val req = JSONObject().put("cacheDir", cacheDir).put("joinUrl", joinUrl)
            .apply { if (signalUrlOverride.isNotBlank()) put("signalUrl", signalUrlOverride) }
        return JSONObject(NativeBridge.ltCall("join_room", req.toString()))
    }

    fun joinFriendRoom(cacheDir: String, roomSlot: String, hostPeerId: String, signalUrl: String, identitySeedB64: String): JSONObject {
        val req = JSONObject().put("cacheDir", cacheDir).put("roomSlot", roomSlot).put("hostPeerId", hostPeerId)
            .put("identitySeedB64", identitySeedB64)
            .apply { if (signalUrl.isNotBlank()) put("signalUrl", signalUrl) }
        return JSONObject(NativeBridge.ltCall("join_friend_room", req.toString()))
    }

    fun sendFriendInvite(roomId: String, toPeerId: String, signalUrl: String, identitySeedB64: String): JSONObject =
        JSONObject(
            NativeBridge.ltCall(
                "send_friend_invite",
                JSONObject().put("roomId", roomId).put("toPeerId", toPeerId).put("identitySeedB64", identitySeedB64)
                    .apply { if (signalUrl.isNotBlank()) put("signalUrl", signalUrl) }
                    .toString(),
            ),
        )

    fun pollFriendInvites(myPeerId: String, signalUrl: String, afterSeq: Long, friendIds: List<String>): JSONObject =
        JSONObject(
            NativeBridge.ltCall(
                "poll_friend_invites",
                JSONObject().put("myPeerId", myPeerId).put("signalUrl", signalUrl)
                    .put("afterSeq", afterSeq).put("friendIds", JSONArray(friendIds)).toString(),
            ),
        )

    fun leaveRoom(roomId: String) {
        if (roomId.isNotEmpty()) {
            runCatching { NativeBridge.ltCall("leave_room", JSONObject().put("roomId", roomId).toString()) }
        }
    }

    fun sendControl(roomId: String, type: String, payload: JSONObject, reqId: String = ""): Boolean {
        if (roomId.isEmpty()) return false
        val env = runCatching {
            JSONObject(
                NativeBridge.ltCall(
                    "send_control",
                    JSONObject().put("roomId", roomId).put("type", type).put("reqId", reqId).put("payload", payload).toString(),
                ),
            )
        }.getOrNull() ?: return false
        return env.optBoolean("ok")
    }

    fun roomNowMs(roomId: String, isHost: Boolean): Pair<Long, Boolean> {
        if (roomId.isEmpty()) return 0L to isHost
        val env = runCatching {
            JSONObject(NativeBridge.ltCall("room_now_ms", JSONObject().put("roomId", roomId).toString()))
        }.getOrNull() ?: return 0L to isHost
        if (!env.optBoolean("ok")) return 0L to isHost
        val d = env.getJSONObject("data")
        return d.optLong("roomNowMs", 0L) to d.optBoolean("calibrated", isHost)
    }
}

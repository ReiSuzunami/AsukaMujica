package mygo_core.listen

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mygo_core.CallResult
import mygo_core.player.MyGoMediaSessionService
import mygo_core.runtime.BridgeCoordinator
import java.io.File

/**
 * Process-level facade for Phase 2 persistent identity, local friends table, and
 * foreground-only invite mailbox (zero roomSecret on wire; Keystore work strictly on IO).
 */
internal object ListenFriendsController {
    private val store: LtFriendsStore by lazy {
        LtFriendsStore(File(File(BridgeCoordinator.context.noBackupFilesDir, "lt"), "friends.json"))
    }

    suspend fun localPeerId(): String = withContext(Dispatchers.IO) {
        runCatching { LtIdentityStore.getOrResolvePeerId(BridgeCoordinator.context) }.getOrDefault("")
    }

    fun listFriendsJson(): String = runCatching { store.toJsonArrayString() }.getOrDefault("[]")

    suspend fun addFriend(peerId: String, nickname: String): CallResult = withContext(Dispatchers.IO) {
        val myId = runCatching { LtIdentityStore.getOrResolvePeerId(BridgeCoordinator.context) }.getOrDefault("")
        if (peerId.trim() == myId && myId.isNotEmpty()) {
            return@withContext CallResult(false, "invalid_peer_id", "Cannot add yourself as a friend", "")
        }
        store.addOrUpdate(peerId, nickname).fold(
            onSuccess = { CallResult(true, "", "", it.toJson().toString()) },
            onFailure = { CallResult(false, it.message ?: "invalid_peer_id", it.message ?: "Failed to add friend", "") },
        )
    }

    suspend fun removeFriend(peerId: String): CallResult = withContext(Dispatchers.IO) {
        val ok = store.remove(peerId)
        CallResult(ok, if (ok) "" else "not_found", if (ok) "" else "Friend not found", "")
    }

    suspend fun inviteFriend(peerId: String, signalUrl: String): CallResult = try {
        val svc = MyGoMediaSessionService.instance
        val roomId = svc?.takeIf { !it.destroyed }?.listen?.activeHostRoomId().orEmpty()
        if (roomId.isEmpty()) {
            CallResult(false, "host_only", "Create a Listen Together room before inviting friends", "")
        } else {
            val seedB64 = withContext(Dispatchers.IO) { LtIdentityStore.getOrCreateSeedBase64(BridgeCoordinator.context) }
            if (seedB64.isEmpty()) {
                CallResult(false, "internalError", "Persistent identity unavailable", "")
            } else {
                val env = withContext(Dispatchers.IO) {
                    LtBridgeClient.sendFriendInvite(roomId, peerId.trim(), signalUrl.trim(), seedB64)
                }
                if (env.optBoolean("ok")) CallResult(true, "", "", "")
                else CallResult(false, env.optString("code", "internalError"), BridgeCoordinator.sanitizeMessage(env.optString("error", "invite failed")), "")
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        CallResult(false, BridgeCoordinator.codeOf(t), BridgeCoordinator.describeSanitized(t), "")
    }

    suspend fun pollFriendInvites(signalUrl: String, afterSeq: Long): CallResult = try {
        val myId = localPeerId()
        val friendIds = withContext(Dispatchers.IO) { store.peerIds() }
        if (myId.isEmpty() || friendIds.isEmpty()) {
            CallResult(true, "", "", """{"seq":$afterSeq,"timedOut":true,"invites":[]}""")
        } else {
            val env = withContext(Dispatchers.IO) {
                LtBridgeClient.pollFriendInvites(myId, signalUrl.trim(), afterSeq, friendIds)
            }
            if (env.optBoolean("ok")) CallResult(true, "", "", env.optJSONObject("data")?.toString() ?: "{}")
            else CallResult(false, env.optString("code", "internalError"), BridgeCoordinator.sanitizeMessage(env.optString("error", "poll failed")), "")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        CallResult(false, BridgeCoordinator.codeOf(t), BridgeCoordinator.describeSanitized(t), "")
    }
}

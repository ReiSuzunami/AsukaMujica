package mygo_core.listen

import mygo_core.player.QueueStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One saved local Listen Together friend (accountless peerId + user-chosen nickname). */
data class LtFriend(
    val peerId: String,
    val nickname: String,
    val addedAtMs: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("peerId", peerId)
        .put("nickname", nickname)
        .put("addedAtMs", addedAtMs)

    companion object {
        private val PEER_ID_REGEX = Regex("^[A-Za-z0-9_-]{43}$")
        fun isValidPeerId(id: String): Boolean = PEER_ID_REGEX.matches(id)

        fun fromJson(o: JSONObject): LtFriend? {
            val id = o.optString("peerId").trim()
            if (!isValidPeerId(id)) return null
            val nick = o.optString("nickname").trim().take(40)
            return LtFriend(id, nick, o.optLong("addedAtMs", 0L))
        }
    }
}

/**
 * Pure-JVM atomic local friend table stored under [Context.getNoBackupFilesDir]/lt_friends.json.
 * Never touches cloud backup, never sends friend lists to any server.
 */
class LtFriendsStore(file: File) {
    companion object {
        const val MAX_FRIENDS = 64
    }

    private val store = QueueStore(file)
    private val lock = Any()

    fun list(): List<LtFriend> = synchronized(lock) { loadLocked() }

    fun addOrUpdate(peerIdRaw: String, nicknameRaw: String, nowMs: Long = System.currentTimeMillis()): Result<LtFriend> = synchronized(lock) {
        val peerId = peerIdRaw.trim()
        if (!LtFriend.isValidPeerId(peerId)) {
            return Result.failure(IllegalArgumentException("invalid_peer_id"))
        }
        val nick = nicknameRaw.trim().take(40).ifEmpty { peerId.take(8) }
        val current = loadLocked().toMutableList()
        val idx = current.indexOfFirst { it.peerId == peerId }
        val entry = if (idx >= 0) {
            current[idx].copy(nickname = nick).also { current[idx] = it }
        } else {
            if (current.size >= MAX_FRIENDS) {
                return Result.failure(IllegalStateException("friends_full"))
            }
            LtFriend(peerId, nick, nowMs).also { current.add(0, it) }
        }
        return runCatching {
            saveLocked(current)
            entry
        }
    }

    fun remove(peerIdRaw: String): Boolean = synchronized(lock) {
        val peerId = peerIdRaw.trim()
        val current = loadLocked().toMutableList()
        val removed = current.removeAll { it.peerId == peerId }
        if (removed) runCatching { saveLocked(current) }
        removed
    }

    fun contains(peerId: String): Boolean = synchronized(lock) {
        loadLocked().any { it.peerId == peerId }
    }

    fun peerIds(): List<String> = list().map { it.peerId }

    fun toJsonArrayString(): String = JSONArray().apply { list().forEach { put(it.toJson()) } }.toString()

    private fun loadLocked(): List<LtFriend> {
        val raw = store.read() ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val seen = HashSet<String>()
            buildList(arr.length().coerceAtMost(MAX_FRIENDS)) {
                for (i in 0 until arr.length()) {
                    if (size >= MAX_FRIENDS) break
                    val obj = arr.optJSONObject(i) ?: continue
                    val f = LtFriend.fromJson(obj) ?: continue
                    if (seen.add(f.peerId)) add(f)
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveLocked(list: List<LtFriend>) {
        val arr = JSONArray().apply { list.forEach { put(it.toJson()) } }
        store.writeAtomicStrict(arr.toString())
    }
}

package mygo_core

import mygo_core.listen.LtFriend
import mygo_core.listen.LtFriendsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LtFriendsStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun validPeer(suffix: Int): String = ("peer_" + suffix.toString().padStart(38, 'a')).take(43)

    @Test
    fun addUpdateRemoveAndPersistAtomically() {
        val file = File(tmp.root, "lt_friends.json")
        val store = LtFriendsStore(file)

        // Reject invalid peerId.
        assertTrue(store.addOrUpdate("too-short", "Bob").isFailure)
        assertTrue(store.addOrUpdate("../bad" + "a".repeat(37), "Bob").isFailure)

        val p1 = validPeer(1)
        val p2 = validPeer(2)
        val added = store.addOrUpdate(p1, "  Alice  ", nowMs = 1000L).getOrThrow()
        assertEquals("Alice", added.nickname)
        assertTrue(store.contains(p1))

        // Update nickname preserves single entry.
        store.addOrUpdate(p1, "Alice Updated", nowMs = 2000L).getOrThrow()
        store.addOrUpdate(p2, "", nowMs = 3000L).getOrThrow()
        assertEquals(2, store.list().size)

        // Re-open from disk verifies atomic persistence.
        val reopened = LtFriendsStore(file)
        assertEquals(2, reopened.list().size)
        assertEquals("Alice Updated", reopened.list().first { it.peerId == p1 }.nickname)
        assertEquals(p2.take(8), reopened.list().first { it.peerId == p2 }.nickname)

        assertTrue(reopened.remove(p1))
        assertFalse(reopened.contains(p1))
        assertEquals(1, LtFriendsStore(file).list().size)
    }

    @Test
    fun enforcesMaxFriendsCap() {
        val store = LtFriendsStore(File(tmp.root, "cap_friends.json"))
        for (i in 1..LtFriendsStore.MAX_FRIENDS) {
            assertTrue(store.addOrUpdate(validPeer(i), "F$i").isSuccess)
        }
        val overflow = store.addOrUpdate(validPeer(999), "Overflow")
        assertTrue(overflow.isFailure)
        assertEquals("friends_full", overflow.exceptionOrNull()?.message)
        assertTrue(LtFriend.isValidPeerId(validPeer(1)))
    }

    @Test
    fun loadDeduplicatesAndCapsCorruptedOrOversizedFile() {
        val file = File(tmp.root, "dedup_friends.json")
        val p1 = validPeer(1)
        val arr = org.json.JSONArray()
        arr.put(org.json.JSONObject().put("peerId", p1).put("nickname", "First").put("addedAtMs", 1L))
        arr.put(org.json.JSONObject().put("peerId", p1).put("nickname", "Dup").put("addedAtMs", 2L))
        for (i in 2..150) {
            arr.put(org.json.JSONObject().put("peerId", validPeer(i)).put("nickname", "F$i").put("addedAtMs", i.toLong()))
        }
        file.writeText(arr.toString())
        val loaded = LtFriendsStore(file).list()
        assertEquals(LtFriendsStore.MAX_FRIENDS, loaded.size)
        assertEquals("First", loaded.first { it.peerId == p1 }.nickname)
    }
}

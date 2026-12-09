package mygo_core

import kotlin.random.Random
import mygo_core.player.PlayQueue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayQueueTest {
    private var ids = 0
    private fun queue(seed: Int = 7) = PlayQueue(Random(seed)) { "id${ids++}" }
    private fun t(trackId: String, itemId: String = "") = QueueTrack(itemId = itemId, pluginId = "p", trackId = trackId, title = trackId)
    private fun tracks(vararg trackIds: String) = trackIds.map { t(it) }
    private fun PlayQueue.trackIds() = tracks.map { it.trackId }
    private fun PlayQueue.orderTrackIds() = playOrder.map { item(it)!!.trackId }

    @Test
    fun setAssignsUniqueItemIdsAndBumpsVersion() {
        val q = queue()
        val cur = q.set(listOf(t("a"), t("a"), t("b", itemId = "keep"), t("c", itemId = "keep")), 1)
        assertEquals(4, q.size)
        assertEquals(4, q.tracks.map { it.itemId }.toSet().size)
        assertEquals("keep", q.tracks[2].itemId)
        assertNotEquals("keep", q.tracks[3].itemId)
        assertEquals(q.tracks[1].itemId, cur)
        assertEquals(1L, q.version)
        assertEquals(q.tracks.map { it.itemId }, q.playOrder)
    }

    @Test
    fun playItemDistinguishesDuplicateTrackIds() {
        val q = queue()
        q.set(tracks("a", "b", "a"), 0)
        val second = q.tracks[2].itemId
        assertTrue(q.moveTo(second))
        assertEquals(2, q.currentIndex)
        assertEquals("a", q.current()!!.trackId)
        assertFalse(q.moveTo("nope"))
    }

    @Test
    fun repeatOffStopsAtEndAllWrapsOneRepeatsOnAuto() {
        val q = queue()
        q.set(tracks("a", "b", "c"), 2)
        assertNull(q.next(auto = true))
        assertNull(q.next(auto = false))
        assertFalse(q.hasNext())
        q.setRepeat("all")
        assertEquals(q.tracks[0].itemId, q.next(auto = true))
        assertTrue(q.hasNext())
        q.setRepeat("one")
        assertEquals(q.tracks[2].itemId, q.next(auto = true))
        // A user skip under repeat one moves on (wrapping).
        assertEquals(q.tracks[0].itemId, q.next(auto = false))
        assertFalse(q.setRepeat("bogus"))
        assertEquals("one", q.repeatMode)
    }

    @Test
    fun previousWrapsOnlyWithRepeat() {
        val q = queue()
        q.set(tracks("a", "b", "c"), 0)
        assertNull(q.previous())
        q.setRepeat("all")
        assertEquals(q.tracks[2].itemId, q.previous())
        q.moveTo(q.tracks[1].itemId)
        assertEquals(q.tracks[0].itemId, q.previous())
    }

    @Test
    fun shuffleStartsAtCurrentAndIsAPermutation() {
        val q = queue()
        q.set(tracks("a", "b", "c", "d", "e", "f"), 3)
        val cur = q.currentItemId
        val versionBefore = q.version
        q.setShuffle(true)
        assertEquals(cur, q.playOrder.first())
        assertEquals(q.tracks.map { it.itemId }.toSet(), q.playOrder.toSet())
        assertEquals(6, q.playOrder.size)
        assertEquals(cur, q.currentItemId) // never reloads / moves the current entry
        assertEquals(versionBefore, q.version) // the entries didn't change
        // skip walks playOrder
        assertEquals(q.playOrder[1], q.next(auto = false))
        q.setShuffle(false)
        assertEquals(q.tracks.map { it.itemId }, q.playOrder)
    }

    @Test
    fun enqueueNextGoesRightAfterCurrentInBothOrders() {
        val q = queue()
        q.set(tracks("a", "b", "c", "d"), 1)
        q.setShuffle(true)
        val v = q.version
        val added = q.enqueueNext(t("x"))
        assertEquals(listOf("a", "b", "x", "c", "d"), q.trackIds())
        assertEquals(q.orderPos(q.currentItemId) + 1, q.orderPos(added.itemId))
        assertEquals(added.itemId, q.next(auto = false))
        assertEquals(v + 1, q.version)
        assertTrue(added.itemId.isNotEmpty())
    }

    @Test
    fun enqueueNextOnEmptyQueueBecomesCurrent() {
        val q = queue()
        val added = q.enqueueNext(t("x"))
        assertEquals(added.itemId, q.currentItemId)
        assertEquals(listOf(added.itemId), q.playOrder)
    }

    @Test
    fun appendKeepsExistingQueueAndOrder() {
        val q = queue()
        q.set(tracks("a", "b"), 0)
        val added = q.append(tracks("c", "d"))
        assertEquals(listOf("a", "b", "c", "d"), q.trackIds())
        assertEquals(listOf("a", "b", "c", "d"), q.orderTrackIds())
        assertEquals(2, added.size)
        assertEquals(2L, q.version)
        q.setShuffle(true)
        q.append(tracks("e", "f", "g"))
        assertEquals(7, q.playOrder.size)
        assertEquals(q.currentItemId, q.playOrder.first())
    }

    @Test
    fun removeNonCurrentKeepsPlaybackPointer() {
        val q = queue()
        q.set(tracks("a", "b", "c"), 1)
        val cur = q.currentItemId
        val r = q.remove(q.tracks[2].itemId)!!
        assertFalse(r.removedCurrent)
        assertEquals(cur, r.newCurrentItemId)
        assertFalse(r.endOfQueue)
        assertEquals(listOf("a", "b"), q.trackIds())
        assertNull(q.remove("missing"))
    }

    @Test
    fun removeCurrentAdvancesOrStops() {
        val q = queue()
        q.set(tracks("a", "b", "c"), 1)
        val r = q.remove(q.currentItemId)!!
        assertTrue(r.removedCurrent)
        assertEquals("c", q.item(r.newCurrentItemId)!!.trackId)
        assertFalse(r.endOfQueue)
        // The last entry: repeat off stops on the one before it.
        val r2 = q.remove(q.currentItemId)!!
        assertEquals("a", q.item(r2.newCurrentItemId)!!.trackId)
        assertTrue(r2.endOfQueue)
        // The only entry left: an empty queue.
        val r3 = q.remove(q.currentItemId)!!
        assertEquals("", r3.newCurrentItemId)
        assertTrue(r3.endOfQueue)
        assertTrue(q.isEmpty())
    }

    @Test
    fun removeLastCurrentWithRepeatAllWraps() {
        val q = queue()
        q.set(tracks("a", "b", "c"), 2)
        q.setRepeat("all")
        val r = q.remove(q.currentItemId)!!
        assertEquals("a", q.item(r.newCurrentItemId)!!.trackId)
        assertFalse(r.endOfQueue)
    }

    @Test
    fun circuitBreakerStopsAfterMinOfSizeAndFive() {
        val q = queue()
        q.set(tracks("a", "b", "c"), 0)
        q.setRepeat("all")
        assertTrue(q.recordAutoFailure())
        assertTrue(q.recordAutoFailure())
        assertFalse(q.recordAutoFailure()) // 3 entries: each tried once
        q.resetErrors()
        assertTrue(q.recordAutoFailure())

        val big = queue()
        big.set((1..20).map { t("t$it") }, 0)
        big.setRepeat("all")
        var advances = 0
        while (big.recordAutoFailure()) {
            big.moveTo(big.nextAfterFailure()!!)
            advances++
        }
        assertEquals(4, advances) // the 5th consecutive failure stops it
        assertEquals(5, big.consecutiveErrors)

        val one = queue()
        one.set(tracks("a"), 0)
        one.setRepeat("one")
        assertFalse(one.recordAutoFailure()) // a single failing track never loops
    }

    @Test
    fun nextAfterFailureMovesOnEvenWithRepeatOne() {
        val q = queue()
        q.set(tracks("a", "b"), 0)
        q.setRepeat("one")
        assertEquals(q.tracks[1].itemId, q.nextAfterFailure())
        q.moveTo(q.tracks[1].itemId)
        assertEquals(q.tracks[0].itemId, q.nextAfterFailure())
        q.setRepeat("off")
        assertNull(q.nextAfterFailure())
    }

    @Test
    fun restoreRepairsInconsistentStateAndRejectsUnknownSchema() {
        val q = queue()
        q.set(tracks("a", "b"), 1)
        val json = q.toJson(0L)
        json.put("playOrder", org.json.JSONArray(listOf("bogus")))
        json.put("currentItemId", "gone")
        val r = PlayQueue()
        r.restore(json)
        assertEquals(r.tracks.map { it.itemId }, r.playOrder)
        assertEquals(r.tracks[0].itemId, r.currentItemId)

        val other = PlayQueue()
        assertNull(other.restore(JSONObject().put("schema", 99).put("tracks", org.json.JSONArray())))
        assertTrue(other.isEmpty())
    }

    @Test
    fun trackUrlRoundTripsAndLegacySnapshotsRestoreWithoutIt() {
        val q = queue()
        q.set(listOf(t("a").copy(url = "https://example.com/track/a"), t("b")), 0)
        val r = PlayQueue()
        r.restore(JSONObject(q.toJson(0L).toString()))
        assertEquals(listOf("https://example.com/track/a", ""), r.tracks.map { it.url })

        val legacy = q.toJson(0L)
        val arr = legacy.getJSONArray("tracks")
        for (i in 0 until arr.length()) arr.getJSONObject(i).remove("url")
        val old = PlayQueue()
        old.restore(legacy)
        assertEquals(listOf("a", "b"), old.tracks.map { it.trackId })
        assertEquals(listOf("", ""), old.tracks.map { it.url })
    }

    // ---- PlaybackRemote: play-order slices and positional follow ----

    private fun r(trackId: String, plugin: String = "p") = t(trackId).copy(remoteMode = true, pluginId = plugin)

    @Test
    fun remoteSliceFollowsThePlayOrderFromTheCurrentEntry() {
        val q = queue()
        q.set(listOf(t("l1"), r("r1"), r("r2"), r("o1", "other"), r("r3")), 1)
        val ids = q.tracks.map { it.itemId }
        assertEquals(listOf(ids[1], ids[2]), q.remoteSlice(ids[1]))
        assertEquals(listOf(ids[2]), q.remoteSlice(ids[2])) // never back to r1
        assertEquals(listOf(ids[4]), q.remoteSlice(ids[4]))
        assertEquals(emptyList<String>(), q.remoteSlice(ids[0])) // a local entry
        assertEquals(emptyList<String>(), q.remoteSlice("missing"))
        q.setRepeat("one")
        assertEquals(listOf(ids[1]), q.remoteSlice(ids[1]))
    }

    @Test
    fun remoteSliceUsesTheShuffledOrderNotTheDisplayOrder() {
        val q = queue(seed = 3)
        q.set((1..8).map { r("t$it") }, 0)
        q.setShuffle(true)
        val cur = q.currentItemId
        assertEquals(q.playOrder, q.remoteSlice(cur))
        assertNotEquals(q.tracks.map { it.itemId }, q.remoteSlice(cur))
        // From the middle of the play order: the rest of it, in that order.
        val mid = q.playOrder[3]
        assertEquals(q.playOrder.drop(3), q.remoteSlice(mid))
    }

    @Test
    fun remoteSliceChangesWithQueueEditsSoTheServiceRedispatches() {
        val q = queue()
        q.set(listOf(r("a"), r("b"), r("c")), 0)
        val before = q.remoteSlice(q.currentItemId)
        val added = q.enqueueNext(r("x"))
        val after = q.remoteSlice(q.currentItemId)
        assertNotEquals(before, after)
        assertEquals(added.itemId, after[1])
        q.remove(q.tracks.last().itemId)
        assertEquals(3, q.remoteSlice(q.currentItemId).size)
    }

    // ---- repeat one: an expired stream on replay ----

    @Test
    fun replayFailureResolvesTheSameEntryAfreshThenFeedsTheCircuitBreaker() {
        val one = queue()
        one.set(tracks("a"), 0)
        one.setRepeat("one")
        val cur = one.currentItemId
        // The replay of the prepared (expired) stream failed: a fresh stream() for it.
        assertEquals(cur, one.afterReplayFailure())
        assertEquals(1, one.consecutiveErrors)
        // The fresh load failed too (counted by recordAutoFailure): a single entry stops.
        assertFalse(one.recordAutoFailure())
        // A fresh load that plays resets it: the next expiry is recovered again.
        one.resetErrors()
        assertEquals(cur, one.afterReplayFailure())

        // repeat all over a single entry replays too: same recovery.
        val all = queue()
        all.set(tracks("a"), 0)
        all.setRepeat("all")
        assertEquals(all.currentItemId, all.afterReplayFailure())

        // Several entries: after the re-resolve, a second failure in a row moves on.
        val q = queue()
        q.set(tracks("a", "b", "c"), 0)
        q.setRepeat("one")
        assertEquals(q.tracks[0].itemId, q.afterReplayFailure())
        assertEquals(q.tracks[1].itemId, q.afterReplayFailure())
        assertNull(q.afterReplayFailure()) // 3 in a row on 3 entries: stop, never a stall loop
    }

    @Test
    fun insertAsCurrentPlacesTrackBeforeCurrentSoItPlaysNext() {
        val q = queue()
        q.set(tracks("a", "b", "c"), 1)
        val v = q.version
        val added = q.insertAsCurrent(t("k"))
        assertEquals(listOf("a", "k", "b", "c"), q.trackIds())
        assertEquals(added.itemId, q.currentItemId)
        assertEquals(listOf("a", "k", "b", "c"), q.orderTrackIds())
        assertEquals("b", q.item(q.next(auto = true)!!)!!.trackId)
        assertTrue(q.version > v)

        q.setShuffle(true)
        val cur = q.current()!!.trackId
        val inserted = q.insertAsCurrent(t("z"))
        assertEquals(inserted.itemId, q.currentItemId)
        assertEquals(cur, q.item(q.next(auto = false)!!)!!.trackId)

        val empty = queue()
        val only = empty.insertAsCurrent(t("solo"))
        assertEquals(only.itemId, empty.currentItemId)
        assertEquals(listOf(only.itemId), empty.playOrder)
    }
}

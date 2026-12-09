package mygo_core

import mygo_core.listen.LtPhase
import mygo_core.listen.LtQueueHandoff
import mygo_core.listen.LtSequencer
import mygo_core.listen.LtWireItem
import mygo_core.listen.LtWireSnapshot
import mygo_core.player.PlayQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class LtQueueHandoffTest {
    private fun t(id: String, remote: Boolean = false, plugin: String = "p", title: String = "Song $id", dur: Long = 200_000L) =
        QueueTrack(itemId = id, pluginId = plugin, trackId = "t_$id", title = title, artist = "Artist", durationMs = dur, remoteMode = remote)

    private fun ids(): () -> String { var n = 0; return { "r${n++}" } }

    private fun wire(id: String, title: String = "Song x", dur: Long = 200_000L) =
        LtWireItem(itemId = id, sourcePeer = "peer", title = title, artist = "Artist", album = "", durationMs = dur)

    @Test
    fun planSeedCarriesWholeQueueInOrderAndSkipsRemoteTracks() {
        val tracks = listOf(t("a"), t("b", remote = true), t("c"), t("d"))
        val seed = LtQueueHandoff.planSeed(tracks, listOf("d", "c", "b", "a"), "c", { !it.remoteMode }, ids())
        assertNotNull(seed)
        seed!!
        assertEquals(listOf("a", "c", "d"), seed.entries.map { it.track.itemId })
        assertEquals(listOf("r0", "r1", "r2"), seed.entries.map { it.roomItemId })
        // Play order is carried over (by room ids), minus the dropped remote track.
        assertEquals(listOf("r2", "r1", "r0"), seed.playOrder)
        assertEquals("r1", seed.currentRoomItemId)
        assertTrue(seed.currentIsOrigin)
        assertEquals("c", seed.current.track.itemId)
    }

    @Test
    fun planSeedFallsForwardWhenCurrentCannotBeCarried() {
        val tracks = listOf(t("a"), t("b"), t("c", remote = true), t("d"))
        val seed = LtQueueHandoff.planSeed(tracks, tracks.map { it.itemId }, "c", { !it.remoteMode }, ids())!!
        assertFalse(seed.currentIsOrigin)
        assertEquals("d", seed.current.track.itemId)
        // Nothing after it: wraps to the start.
        val wrap = LtQueueHandoff.planSeed(listOf(t("a"), t("z", remote = true)), listOf("a", "z"), "z", { !it.remoteMode }, ids())!!
        assertEquals("a", wrap.current.track.itemId)
        assertNull(LtQueueHandoff.planSeed(listOf(t("x", remote = true)), listOf("x"), "x", { !it.remoteMode }, ids()))
        assertNull(LtQueueHandoff.planSeed(emptyList(), emptyList(), "", { true }, ids()))
    }

    @Test
    fun planSeedWindowKeepsCurrentAndWhatFollowsWithinCap() {
        val tracks = (0 until 300).map { t("i$it") }
        val order = tracks.map { it.itemId }
        val mid = LtQueueHandoff.planSeed(tracks, order, "i50", { true }, ids())!!
        assertEquals(LtSequencer.MAX_QUEUE_SIZE, mid.entries.size)
        assertEquals("i50", mid.entries.first().track.itemId)
        assertEquals("i249", mid.entries.last().track.itemId)
        // Near the end the window shifts back so the room still gets a full queue.
        val late = LtQueueHandoff.planSeed(tracks, order, "i290", { true }, ids())!!
        assertEquals(LtSequencer.MAX_QUEUE_SIZE, late.entries.size)
        assertEquals("i100", late.entries.first().track.itemId)
        assertEquals("i290", late.current.track.itemId)
    }

    @Test
    fun seededQueueSurvivesSequencerAndNeverCarriesPrivateIds() {
        val tracks = listOf(t("a"), t("b"), t("c"))
        val seed = LtQueueHandoff.planSeed(tracks, listOf("a", "b", "c"), "b", { true }, ids())!!
        val items = seed.entries.map { LtWireItem.sanitize(it.track, it.roomItemId, "host") }
        val snap = LtSequencer().seedQueue(items, seed.playOrder, seed.currentRoomItemId, "off", false, 5_000L, true, 1L)
        assertEquals(listOf("r0", "r1", "r2"), snap.items.map { it.itemId })
        assertEquals("r1", snap.currentItemId)
        val json = snap.toJson(includeQueue = true).toString()
        assertFalse(json.contains("t_a") || json.contains("\"p\"") || json.contains("pluginId") || json.contains("trackId"))
    }

    @Test
    fun seedPlanRestartsNearEndPaused() {
        assertEquals(0L to true, LtQueueHandoff.seedPlan(200_000L, 198_500L, true))
        assertEquals(42_000L to false, LtQueueHandoff.seedPlan(200_000L, 42_000L, true))
        assertEquals(0L to true, LtQueueHandoff.seedPlan(0L, -5L, false))
    }

    @Test
    fun planExitKeepsLastTrackAndContinuesOnlyOnPlainLiveLeave() {
        val snap = LtWireSnapshot(phase = LtPhase.PLAYING, currentItemId = "r1", paused = false, positionMs = 1_000L, items = listOf(wire("r1")))
        val leave = LtQueueHandoff.planExit(snap, playerPosMs = 77_000L, continueAllowed = true, localMutedPause = false)
        assertEquals("r1", leave.meta!!.itemId)
        assertEquals(77_000L, leave.positionMs)
        assertTrue(leave.playing)
        val hostLeft = LtQueueHandoff.planExit(snap, 77_000L, continueAllowed = false, localMutedPause = false)
        assertEquals(77_000L, hostLeft.positionMs)
        assertFalse(hostLeft.playing)
        assertFalse(LtQueueHandoff.planExit(snap, 77_000L, true, localMutedPause = true).playing)
        assertFalse(LtQueueHandoff.planExit(snap.copy(paused = true), 77_000L, true, false).playing)
        val preparing = LtQueueHandoff.planExit(snap.copy(phase = LtPhase.PREPARING, positionMs = 12_000L), 0L, true, false)
        assertEquals(12_000L, preparing.positionMs)
        assertFalse(preparing.playing)
        // Leaving when paused near the end keeps the captured position instead of rewinding to 0.
        val nearEndPaused = LtQueueHandoff.planExit(snap.copy(paused = true), playerPosMs = 198_500L, continueAllowed = true, localMutedPause = false)
        assertEquals(198_500L, nearEndPaused.positionMs)
        assertFalse(nearEndPaused.playing)
        // If local player wasn't actually producing audio, exit stays paused.
        assertFalse(LtQueueHandoff.planExit(snap, 77_000L, true, false, localPlaying = false).playing)
        val ended = LtQueueHandoff.planExit(snap.copy(phase = LtPhase.ENDED, paused = true), 199_000L, true, false)
        assertEquals("r1", ended.meta!!.itemId)
        assertEquals(0L, ended.positionMs)
        assertFalse(ended.playing)
        assertNull(LtQueueHandoff.planExit(snap.copy(phase = LtPhase.EMPTY), 0L, true, false).meta)
        assertNull(LtQueueHandoff.planExit(LtWireSnapshot(), 0L, true, false).meta)
    }

    @Test
    fun findKeptMatchesOwnTrackByIdentityAndPeerTrackBySong() {
        val restored = listOf(t("a"), t("b"), t("c", title = "Shared Song"), t("d"))
        val own = t("room1").copy(pluginId = "p", trackId = "t_d")
        assertEquals(3, LtQueueHandoff.findKept(restored, "a", own, wire("room1")))
        // Not in the private queue: the caller inserts it.
        assertEquals(-1, LtQueueHandoff.findKept(restored, "a", t("room2").copy(trackId = "t_new"), wire("room2")))
        // Streamed from the other peer: only the same song already queued here.
        assertEquals(2, LtQueueHandoff.findKept(restored, "a", null, wire("rx", title = "shared song ", dur = 201_500L)))
        assertEquals(-1, LtQueueHandoff.findKept(restored, "a", null, wire("rx", title = "Shared Song", dur = 230_000L)))
        assertEquals(-1, LtQueueHandoff.findKept(restored, "a", null, wire("rx", title = "Unknown")))
        assertEquals(-1, LtQueueHandoff.findKept(restored, "a", null, null))
        // Exact preferredItemId (from room seeding) beats the pre-room current entry among duplicates.
        val dup = listOf(t("x1").copy(trackId = "t_same"), t("x2").copy(trackId = "t_same"))
        assertEquals(1, LtQueueHandoff.findKept(dup, "x2", t("r").copy(trackId = "t_same"), null))
        assertEquals(1, LtQueueHandoff.findKept(dup, "x1", t("r").copy(trackId = "t_same"), null, preferredItemId = "x2"))
        // A remote-mode private entry is never chosen.
        val remoteOnly = listOf(t("q", remote = true, title = "Shared Song"))
        assertEquals(-1, LtQueueHandoff.findKept(remoteOnly, "q", null, wire("rx", title = "Shared Song")))
    }

    @Test
    fun exitRestoresOwnQueueWithLastSharedTrackCurrent() {
        val pq = PlayQueue(Random(3)) { "n" + System.nanoTime() }
        pq.set(listOf(t("a"), t("b"), t("c")), 1)
        val own = t("room").copy(trackId = "t_guest")
        assertEquals(-1, LtQueueHandoff.findKept(pq.tracks, pq.currentItemId, own, wire("room")))
        val kept = pq.insertAsCurrent(own.copy(itemId = ""))
        assertEquals(listOf("t_a", "t_guest", "t_b", "t_c"), pq.tracks.map { it.trackId })
        assertEquals(kept.itemId, pq.currentItemId)
        assertEquals("t_b", pq.item(pq.next(auto = true)!!)!!.trackId)
    }
}

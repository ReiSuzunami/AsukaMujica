package mygo_core

import mygo_core.listen.LtBlobMeta
import mygo_core.listen.LtNextPreloader
import mygo_core.listen.LtPhase
import mygo_core.listen.LtPreloadPlan
import mygo_core.listen.LtSequencer
import mygo_core.listen.LtWireItem
import mygo_core.listen.LtWireSnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Listen Together next-track preload at 70% (LtPreloadPlan + LtNextPreloader). */
class LtNextPreloadTest {
    private class Fill(val itemId: String, val plugin: String)
    private class Pull(val meta: LtBlobMeta)

    private class Fx(override val localPeerId: String) : LtNextPreloader.Effects<Fill, Pull> {
        override var connected = true
        var now: Long? = 0L
        var settled = true
        var fillable = true
        var scheduled: Long? = null
        val fills = mutableListOf<Fill>()
        val killed = mutableListOf<Fill>()
        val announced = mutableListOf<Pair<String, LtBlobMeta>>()
        val announcedRevokes = mutableListOf<Pair<String, String>>()
        val pulls = mutableListOf<Pull>()
        val cancelled = mutableListOf<Pull>()
        override fun roomNowMs(): Long? = now
        override fun currentSettled(): Boolean = settled
        override fun schedule(delayMs: Long) { scheduled = delayMs }
        override fun cancelSchedule() { scheduled = null }
        override fun startFill(item: LtWireItem): Fill? = if (!fillable) null else Fill(item.itemId, "plugin.x").also { fills += it }
        override fun pluginOf(fill: Fill): String = fill.plugin
        override fun killFill(fill: Fill) { killed += fill }
        override fun announce(itemId: String, meta: LtBlobMeta) { announced += itemId to meta }
        override fun announceRevoke(itemId: String, blobId: String) { announcedRevokes += itemId to blobId }
        override fun startPull(meta: LtBlobMeta): Pull = Pull(meta).also { pulls += it }
        override fun cancelPull(pull: Pull) { cancelled += pull }
    }

    private fun item(id: String, peer: String, durMs: Long = 200_000L) =
        LtWireItem(itemId = id, sourcePeer = peer, title = "T $id", artist = "A", album = "", durationMs = durMs)

    private val curBlob = LtBlobMeta("b_cur", 4_000_000L, "audio/mpeg")
    private val nextBlob = LtBlobMeta("b_next", 5_000_000L, "audio/mpeg")

    /** Room PLAYING item "a" from room clock 1_000 (position 0); queue a(A) b(A) c(B). */
    private fun playingRoom(): Pair<LtSequencer, LtWireSnapshot> {
        val seq = LtSequencer()
        seq.commitAppend(listOf(item("a", "peerA"), item("b", "peerA"), item("c", "peerB")), false, 0L)
        val snap = seq.onSourceReady("peerA", "a", seq.playRev, curBlob, 1_000L)!!
        return seq to snap
    }

    private val at69 = 1_000L + 139_999L
    private val at70 = 1_000L + 140_000L

    @Test
    fun notBeforeSeventyPercentThenExactlyOneFill() {
        val (_, snap) = playingRoom()
        val fx = Fx("peerA").apply { now = at69 }
        val pre = LtNextPreloader(fx)
        pre.onSnapshot(snap)
        assertTrue(fx.fills.isEmpty())
        assertEquals(1L, fx.scheduled)
        fx.now = at70
        pre.evaluate(snap)
        assertEquals(listOf("b"), fx.fills.map { it.itemId })
        // Single-item cap: re-evaluating / re-applying never starts a second preload.
        repeat(5) { pre.evaluate(snap); pre.onSnapshot(snap) }
        assertEquals(1, fx.fills.size)
        assertTrue(fx.killed.isEmpty())
        pre.onFillReady(fx.fills[0], nextBlob)
        assertEquals(listOf("b" to nextBlob), fx.announced)
    }

    @Test
    fun notWhenPausedNotUncalibratedNotWhileCurrentStillFilling() {
        val (seq, _) = playingRoom()
        val paused = seq.commitPause(seq.playRev, false, 100_000L).snapshot!!
        val fx = Fx("peerA").apply { now = 500_000L }
        val pre = LtNextPreloader(fx)
        pre.onSnapshot(paused)
        assertTrue(fx.fills.isEmpty())
        assertNull(fx.scheduled)

        val (_, playing) = playingRoom()
        fx.now = null
        pre.onSnapshot(playing)
        assertEquals(LtNextPreloader.RETRY_MS, fx.scheduled)
        assertTrue(fx.fills.isEmpty())

        fx.now = at70; fx.settled = false
        pre.onSnapshot(playing)
        assertEquals(LtNextPreloader.RETRY_MS, fx.scheduled)
        assertTrue(fx.fills.isEmpty())
        fx.settled = true
        pre.evaluate(playing)
        assertEquals(1, fx.fills.size)
    }

    @Test
    fun repeatOneAndQueueEndHaveNothingToPreloadAndDropAHeldOne() {
        val (seq, snap) = playingRoom()
        val fx = Fx("peerA").apply { now = at70 }
        val pre = LtNextPreloader(fx)
        pre.onSnapshot(snap)
        assertEquals(1, fx.fills.size)
        val one = seq.commitSetRepeat("one", false).snapshot!!
        assertNull(LtPreloadPlan.nextItem(one))
        pre.onSnapshot(one)
        assertEquals(fx.fills, fx.killed)
        assertEquals(1, fx.fills.size)
        // Last item, repeat off: queue end.
        val end = LtWireSnapshot(phase = LtPhase.PLAYING, currentItemId = "c", paused = false, playOrder = listOf("a", "b", "c"),
            items = listOf(item("a", "peerA"), item("b", "peerA"), item("c", "peerA")), blob = curBlob)
        assertNull(LtPreloadPlan.nextItem(end))
    }

    @Test
    fun queueMutationsThatMoveTheNextItemRevokeThePreloadAtOnce() {
        val (seq, snap) = playingRoom()
        val fx = Fx("peerA").apply { now = at70 }
        val pre = LtNextPreloader(fx)
        pre.onSnapshot(snap)
        val first = fx.fills.single()

        // enqueueNext: a new next-up item -> old preload killed, new one (single slot) started.
        val enq = seq.commitEnqueueNext(item("x", "peerA"), false, at70).snapshot!!
        pre.onSnapshot(enq)
        assertEquals(listOf(first), fx.killed)
        assertEquals(listOf("b", "x"), fx.fills.map { it.itemId })
        assertEquals("x", pre.sourceItemId)

        // A queue edit that keeps the next item (removing another one) keeps the preload.
        val rmOther = seq.commitRemove("c", false, at70).snapshot!!
        pre.onSnapshot(rmOther)
        assertEquals(1, fx.killed.size)

        // remove the preloaded item itself.
        val rm = seq.commitRemove("x", false, at70).snapshot!!
        pre.onSnapshot(rm)
        assertEquals(2, fx.killed.size)
        assertEquals("b", pre.sourceItemId)

        // repeat change that moves next-up to nothing and back: dropped, then re-armed for the new next.
        pre.onSnapshot(seq.commitSetRepeat("one", false).snapshot!!)
        assertEquals(3, fx.killed.size)
        pre.onSnapshot(seq.commitSetRepeat("off", false).snapshot!!)
        assertEquals("b", pre.sourceItemId)

        // shuffle on (order rebuilt from the current item): the slot follows the snapshot's next item.
        val shuffled = seq.commitSetShuffle(true, false).snapshot!!
        pre.onSnapshot(shuffled)
        assertEquals(LtPreloadPlan.nextItem(shuffled)?.itemId, pre.sourceItemId)

        // clear: nothing survives.
        val cleared = seq.commitClear(false, at70).snapshot!!
        pre.onSnapshot(cleared)
        assertEquals("", pre.sourceItemId)
        assertEquals(fx.fills.size, fx.killed.size)
    }

    @Test
    fun sourcePromotionOnTrackEndKeepsTheFillAlive() {
        val (seq, snap) = playingRoom()
        val fx = Fx("peerA").apply { now = at70 }
        val pre = LtNextPreloader(fx)
        pre.onSnapshot(snap)
        val fill = fx.fills.single()
        pre.onFillReady(fill, nextBlob)

        val preparing = seq.onTrackEnded(seq.playRev, 201_000L)!!
        assertEquals(LtPhase.PREPARING, preparing.phase)
        assertEquals("b", preparing.currentItemId)
        // The just-current preloaded item is kept for promotion...
        pre.onSnapshot(preparing)
        assertTrue(fx.killed.isEmpty())
        // ...and handed over as-is (no re-resolve, no kill).
        assertSame(fill, pre.takeSource("b"))
        assertEquals("", pre.sourceItemId)
        val playing = seq.onSourceReady("peerA", "b", preparing.playRev, nextBlob, 201_100L)!!
        pre.onSnapshot(playing)
        assertTrue(fx.killed.isEmpty())
        assertEquals(nextBlob.blobId, playing.blob?.blobId)
    }

    @Test
    fun receiverPullsAnnouncedBlobAndPromotesItOnSwitchAndManualSkip() {
        // This peer is "peerB"; next item "b" belongs to the other peer "peerA".
        val (seq, snap) = playingRoom()
        val fx = Fx("peerB").apply { now = at70 }
        val pre = LtNextPreloader(fx)
        pre.onSnapshot(snap)
        assertTrue(fx.fills.isEmpty())
        // Announcements from the wrong peer or for a non-next item are ignored.
        pre.onAnnounce(snap, "peerB", "b", nextBlob)
        pre.onAnnounce(snap, "peerA", "c", nextBlob)
        pre.onAnnounce(snap, "", "b", nextBlob)
        assertTrue(fx.pulls.isEmpty())
        pre.onAnnounce(snap, "peerA", "b", nextBlob)
        assertEquals(listOf(nextBlob), fx.pulls.map { it.meta })
        pre.onAnnounce(snap, "peerA", "b", nextBlob)
        assertEquals(1, fx.pulls.size)

        // Manual skip-next to the same item: PREPARING keeps it, PLAYING with its blob promotes it.
        val preparing = seq.commitSkipNext(seq.playRev, false, 150_000L).snapshot!!
        pre.onSnapshot(preparing)
        assertTrue(fx.cancelled.isEmpty())
        val playing = seq.onSourceReady("peerA", "b", preparing.playRev, nextBlob, 150_200L)!!
        assertSame(fx.pulls.single(), pre.takeReceiver(playing.blob!!.blobId))
        pre.onSnapshot(playing)
        assertTrue(fx.cancelled.isEmpty())
        assertEquals("", pre.receiverBlobId)
    }

    @Test
    fun receiverDropsPullWhenTheSourceSwitchesToAColdBlob() {
        val (seq, snap) = playingRoom()
        val fx = Fx("peerB").apply { now = at70 }
        val pre = LtNextPreloader(fx)
        pre.onSnapshot(snap)
        pre.onAnnounce(snap, "peerA", "b", nextBlob)
        val preparing = seq.onTrackEnded(seq.playRev, 201_000L)!!
        pre.onSnapshot(preparing)
        val cold = LtBlobMeta("b_cold", 1L, "audio/mpeg")
        val playing = seq.onSourceReady("peerA", "b", preparing.playRev, cold, 201_500L)!!
        assertNull(pre.takeReceiver(cold.blobId))
        pre.onSnapshot(playing)
        assertEquals(fx.pulls, fx.cancelled)
    }

    @Test
    fun preloadErrorsOnlyDropThePreloadNeverTheCurrentTrack() {
        val (seq, snap) = playingRoom()
        val before = seq.snapshot()
        val fx = Fx("peerA").apply { now = at70 }
        val pre = LtNextPreloader(fx)
        pre.onSnapshot(snap)
        val fill = fx.fills.single()
        pre.onFillFailed(fill) // 403 / fill error
        assertEquals(listOf(fill), fx.killed)
        assertTrue(fx.announced.isEmpty())
        // Not retried while the same item stays next-up.
        repeat(3) { pre.evaluate(snap) }
        assertEquals(1, fx.fills.size)
        // The room (current track, playRev, phase, blob) is untouched.
        assertEquals(before, seq.snapshot())

        // An item that cannot be preloaded (missing private track / remote mode) is skipped quietly.
        val fx2 = Fx("peerA").apply { now = at70; fillable = false }
        val pre2 = LtNextPreloader(fx2)
        pre2.onSnapshot(snap); pre2.evaluate(snap)
        assertEquals("", pre2.sourceItemId)

        // Receiver pull aborted (gone/transport): dropped silently.
        val fx3 = Fx("peerB").apply { now = at70 }
        val pre3 = LtNextPreloader(fx3)
        pre3.onSnapshot(snap); pre3.onAnnounce(snap, "peerA", "b", nextBlob)
        assertNotNull(pre3.receiverPull(nextBlob.blobId))
        pre3.onReceiverAborted(nextBlob.blobId)
        assertEquals("", pre3.receiverBlobId)
        assertEquals(before, seq.snapshot())
    }

    @Test
    fun pluginRevocationDisconnectAndExitCancelEverything() {
        val (_, snap) = playingRoom()
        val fx = Fx("peerA").apply { now = at70 }
        val pre = LtNextPreloader(fx)
        pre.onSnapshot(snap)
        pre.onPluginRevoked("other.plugin")
        assertTrue(fx.killed.isEmpty())
        pre.onPluginRevoked("plugin.x")
        assertEquals(1, fx.killed.size)
        pre.evaluate(snap) // revoked item stays skipped
        assertEquals(1, fx.fills.size)

        val fx2 = Fx("peerA").apply { now = at70 }
        val pre2 = LtNextPreloader(fx2)
        pre2.onSnapshot(snap)
        pre2.onFillReady(fx2.fills.single(), nextBlob)
        pre2.resend()
        assertEquals(2, fx2.announced.size)
        pre2.cancelAll()
        assertEquals(fx2.fills, fx2.killed)
        assertNull(fx2.scheduled)
    }

    @Test
    fun announcePayloadCarriesOnlyRoomIdsAndBlobDescriptor() {
        val meta = LtBlobMeta("b_next", 123L, "audio/mpeg", artBlobId = "a_1", lyricsBlobId = "l_1")
        val payload = LtPreloadPlan.announcePayload("r_item", meta)
        assertEquals(setOf("itemId", "blob"), payload.keys().asSequence().toSet())
        assertEquals(setOf("blobId", "length", "mime"), payload.getJSONObject("blob").keys().asSequence().toSet())
        val parsed = LtPreloadPlan.parseAnnounce(JSONObject(payload.toString()))!!
        assertEquals("r_item", parsed.first)
        assertEquals(LtBlobMeta("b_next", 123L, "audio/mpeg"), parsed.second)
        assertNull(LtPreloadPlan.parseAnnounce(JSONObject().put("itemId", "r").put("blob", JSONObject().put("blobId", "../etc").put("length", 1))))
        assertNull(LtPreloadPlan.parseAnnounce(JSONObject().put("itemId", "r").put("blob", JSONObject().put("blobId", "b_1").put("length", 200L shl 20))))
    }

    @Test
    fun pluginRevokeNotifiesPeerAndDropsReceiverPreload() {
        val (_, snap) = playingRoom()
        val fxA = Fx("peerA").apply { now = at70 }
        val preA = LtNextPreloader(fxA)
        preA.onSnapshot(snap)
        preA.onFillReady(fxA.fills.single(), nextBlob)
        preA.onPluginRevoked("plugin.x")
        assertEquals(listOf("b" to nextBlob.blobId), fxA.announcedRevokes)

        val fxB = Fx("peerB").apply { now = at70 }
        val preB = LtNextPreloader(fxB)
        preB.onSnapshot(snap)
        preB.onAnnounce(snap, "peerA", "b", nextBlob)
        assertEquals(nextBlob.blobId, preB.receiverBlobId)
        preB.onRemoteRevoke(snap, "peerA", "b", nextBlob.blobId)
        assertEquals("", preB.receiverBlobId)
        assertEquals(fxB.pulls, fxB.cancelled)
    }
}

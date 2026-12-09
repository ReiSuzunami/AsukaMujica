package mygo_core

import mygo_core.listen.LtBlobMeta
import mygo_core.listen.LtClockDrift
import mygo_core.listen.LtGuestPolicy
import mygo_core.listen.LtIntentDispatch
import mygo_core.listen.LtPhase
import mygo_core.listen.LtSequencer
import mygo_core.listen.LtWireItem
import mygo_core.listen.LtWireSnapshot
import mygo_core.player.PlayQueue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class LtRoomStateTest {

    private fun item(id: String, peer: String = "peerA", durMs: Long = 200_000L) = LtWireItem(
        itemId = id,
        sourcePeer = peer,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        durationMs = durMs,
    )

    @Test
    fun batchAppendDedupsAgainstQueueAndWithinBatchAndEnforcesCap() {
        val seq = LtSequencer()
        // Pre-seed 1 item.
        val r1 = seq.commitAppend(listOf(item("i1")), fromGuest = false, roomNowMs = 100L)
        assertEquals(listOf("i1"), r1.acceptedIds)
        assertEquals(LtPhase.PREPARING, r1.snapshot!!.phase)
        assertFalse(r1.snapshot!!.paused)

        // Batch containing existing "i1", duplicate "i2", and fresh "i3".
        val r2 = seq.commitAppend(listOf(item("i1"), item("i2"), item("i2"), item("i3")), fromGuest = true, roomNowMs = 200L)
        assertTrue(r2.ok)
        assertEquals(listOf("i2", "i3"), r2.acceptedIds)
        assertEquals(0, r2.truncated)
        assertEquals(3, seq.pq.size)

        // Fill up to MAX_QUEUE_SIZE (200) and verify exact truncation count.
        val bulk = (1..210).map { item("b_$it") }
        val r3 = seq.commitAppend(bulk, fromGuest = true, roomNowMs = 300L)
        assertEquals(197, r3.acceptedIds.size)
        assertEquals(13, r3.truncated)
        assertEquals(LtSequencer.MAX_QUEUE_SIZE, seq.pq.size)

        // Full queue append returns 0 accepted and never triggers auto-play.
        val prevRev = seq.rev
        val r4 = seq.commitAppend(listOf(item("overflow")), fromGuest = true, roomNowMs = 400L)
        assertTrue(r4.acceptedIds.isEmpty())
        assertEquals(1, r4.truncated)
        assertEquals(prevRev, seq.rev)
    }

    @Test
    fun endedAutoPlayPinsFirstAcceptedItemEvenWithShuffleTrue() {
        val pq = PlayQueue(random = Random(42))
        val seq = LtSequencer(pq)
        seq.commitAppend(listOf(item("e1")), fromGuest = false, roomNowMs = 10L)
        seq.commitSetShuffle(true, fromGuest = false)
        seq.onSourceReady("peerA", "e1", seq.playRev, LtBlobMeta("b1", 1000, "audio/mpeg"), roomNowMs = 20L)
        // Natural track end reaches ENDED (repeatMode == off).
        val ended = seq.onTrackEnded(seq.playRev, roomNowMs = 30L)
        assertNotNull(ended)
        assertEquals(LtPhase.ENDED, ended!!.phase)
        assertTrue(ended.paused)

        // Appending [a1, a2, a3, a4] in ENDED with shuffle=true must select a1 and pin it before a2..a4.
        val res = seq.commitAppend(listOf(item("a1"), item("a2"), item("a3"), item("a4")), fromGuest = false, roomNowMs = 40L)
        val snap = res.snapshot!!
        assertEquals(LtPhase.PREPARING, snap.phase)
        assertFalse(snap.paused)
        assertEquals("a1", snap.currentItemId)
        val posA1 = snap.playOrder.indexOf("a1")
        for (other in listOf("a2", "a3", "a4")) {
            assertTrue("expected a1 ($posA1) before $other (${snap.playOrder.indexOf(other)})", posA1 < snap.playOrder.indexOf(other))
        }
    }

    @Test
    fun manuallyPausedRoomDoesNotAutoResumeOnAppend() {
        val seq = LtSequencer()
        seq.commitAppend(listOf(item("t1")), fromGuest = false, roomNowMs = 10L)
        seq.onSourceReady("peerA", "t1", seq.playRev, LtBlobMeta("b1", 1000, "audio/mpeg"), roomNowMs = 20L)
        seq.commitPause(seq.playRev, fromGuest = false, roomNowMs = 30L)
        assertTrue(seq.paused)
        assertEquals(LtPhase.PLAYING, seq.phase)

        val res = seq.commitAppend(listOf(item("t2")), fromGuest = true, roomNowMs = 40L)
        assertTrue(res.snapshot!!.paused)
        assertEquals("t1", res.snapshot!!.currentItemId)
    }

    @Test
    fun preparingHandoffPreservesPauseAndReadOnlyStillAllowsSourceReports() {
        val seq = LtSequencer()
        seq.commitAppend(listOf(item("g1", peer = "guestPeer")), fromGuest = true, roomNowMs = 10L)
        // Host switches room to read_only and pauses during preparing.
        seq.commitSetGuestPolicy(LtGuestPolicy.READ_ONLY, fromGuest = false)
        seq.commitPause(seq.playRev, fromGuest = false, roomNowMs = 15L)

        // Guest active controls are rejected with read_only.
        val blocked = seq.commitPlay(seq.playRev, fromGuest = true, roomNowMs = 16L)
        assertFalse(blocked.ok)
        assertEquals(LtGuestPolicy.READ_ONLY, blocked.errorCode)

        // Wrong peer cannot report source.ready.
        assertNull(seq.onSourceReady("peerA", "g1", seq.playRev, LtBlobMeta("b_fake", 10, "audio/mpeg"), 20L))

        // Bound guest sourcePeer CAN still report source.ready under read_only, and pause is preserved.
        val ready = seq.onSourceReady("guestPeer", "g1", seq.playRev, LtBlobMeta("b_real", 5000, "audio/mpeg"), 25L)
        assertNotNull(ready)
        assertEquals(LtPhase.PLAYING, ready!!.phase)
        assertTrue("pause during preparing must be preserved on ready", ready.paused)
    }

    @Test
    fun repeatOnePreservesBlobIdAndConcurrentTrackEndIsConsumedOnce() {
        val seq = LtSequencer()
        seq.commitAppend(listOf(item("t1"), item("t2")), fromGuest = false, roomNowMs = 10L)
        seq.commitSetRepeat(PlayQueue.REPEAT_ONE, fromGuest = false)
        seq.onSourceReady("peerA", "t1", seq.playRev, LtBlobMeta("b1", 1000, "audio/mpeg"), roomNowMs = 20L)
        val firstPlayRev = seq.playRev

        val restarted = seq.onTrackEnded(firstPlayRev, roomNowMs = 100L)
        assertNotNull(restarted)
        assertEquals("b1", restarted!!.blob!!.blobId)
        assertTrue(restarted.playRev > firstPlayRev)
        assertEquals(0L, restarted.positionMs)

        // Duplicate trackEnded from the other peer with stale playRev is ignored.
        assertNull(seq.onTrackEnded(firstPlayRev, roomNowMs = 105L))
    }

    @Test
    fun replaceBlob403PreservesProjectedPositionAndBumpsPlayRev() {
        val seq = LtSequencer()
        seq.commitAppend(listOf(item("t1", durMs = 180_000L)), fromGuest = false, roomNowMs = 1000L)
        seq.onSourceReady("peerA", "t1", seq.playRev, LtBlobMeta("b_old", 1000, "audio/mpeg"), roomNowMs = 1000L)
        val oldPlayRev = seq.playRev

        val replaced = seq.onSourceReplaceBlob(
            senderPeer = "peerA",
            itemId = "t1",
            forPlayRev = oldPlayRev,
            oldBlobId = "b_old",
            newBlob = LtBlobMeta("b_new", 2000, "audio/mp4"),
            roomNowMs = 46_000L,
        )
        assertNotNull(replaced)
        assertEquals("b_new", replaced!!.blob!!.blobId)
        assertTrue(replaced.playRev > oldPlayRev)
        assertEquals(45_000L, replaced.positionMs)
    }

    @Test
    fun driftCheckTriggersOnlyAbove2000MsWhilePlaying() {
        val snap = LtWireSnapshot(
            rev = 5,
            playRev = 3,
            phase = LtPhase.PLAYING,
            currentItemId = "t1",
            paused = false,
            positionMs = 10_000L,
            positionAtMonoMs = 1000L,
            items = listOf(item("t1", durMs = 200_000L)),
        )
        // At roomNowMs=6000, expected is 15000ms.
        assertNull(LtClockDrift.driftTargetMs(snap, localPositionMs = 13_500L, roomNowMs = 6000L))
        assertEquals(15_000L, LtClockDrift.driftTargetMs(snap, localPositionMs = 12_000L, roomNowMs = 6000L))
        // When paused, never drift-correct.
        assertNull(LtClockDrift.driftTargetMs(snap.copy(paused = true), localPositionMs = 0L, roomNowMs = 6000L))
    }

    @Test
    fun wireSnapshotTransportOnlyOmitsQueueAndRestoresFromPrevious() {
        val full = LtWireSnapshot(
            rev = 2,
            playRev = 2,
            phase = LtPhase.PLAYING,
            currentItemId = "t1",
            paused = false,
            positionMs = 1000L,
            positionAtMonoMs = 5000L,
            playOrder = listOf("t1", "t2"),
            blob = LtBlobMeta("b1", 1234, "audio/mpeg"),
            items = listOf(item("t1"), item("t2")),
        )
        val transportJson = full.copy(rev = 3, paused = true, positionMs = 4200L).toJson(includeQueue = false)
        assertFalse(transportJson.has("items"))
        assertFalse(transportJson.has("playOrder"))

        val merged = LtWireSnapshot.fromJson(transportJson, previous = full)
        assertEquals(3L, merged.rev)
        assertTrue(merged.paused)
        assertEquals(4200L, merged.positionMs)
        assertEquals(2, merged.items.size)
        assertEquals(listOf("t1", "t2"), merged.playOrder)
    }

    @Test
    fun concurrentSkipWithStalePlayRevIsIgnoredAndExplicitSeekBumpsSeekSeq() {
        val seq = LtSequencer()
        seq.commitAppend(listOf(item("t1"), item("t2"), item("t3")), fromGuest = false, roomNowMs = 10L)
        seq.onSourceReady("peerA", "t1", seq.playRev, LtBlobMeta("b1", 1000, "audio/mpeg"), roomNowMs = 20L)
        val firstPlayRev = seq.playRev
        val firstSeekSeq = seq.seekSeq

        // Explicit small seek (+500ms) bumps seekSeq so receivers execute it regardless of 2s drift threshold.
        val seekRes = seq.commitSeek(firstPlayRev, 500L, fromGuest = false, roomNowMs = 30L)
        assertTrue(seekRes.snapshot!!.seekSeq > firstSeekSeq)

        // Two peers press skipNext against firstPlayRev -> only the first advances to t2.
        val s1 = seq.commitSkipNext(expectedPlayRev = firstPlayRev, fromGuest = false, roomNowMs = 40L)
        assertEquals("t2", s1.snapshot!!.currentItemId)
        val s2 = seq.commitSkipNext(expectedPlayRev = firstPlayRev, fromGuest = true, roomNowMs = 45L)
        assertEquals("t2", s2.snapshot!!.currentItemId)
    }

    @Test
    fun blobMetaRejectsPathTraversalAndPrematureGuestTrackEndedIsIgnored() {
        val bad = org.json.JSONObject().put("blobId", "../../files/mygo_queue_state.json").put("length", 10).put("mime", "audio/mpeg")
        assertNull(LtBlobMeta.fromJson(bad))
        val good = org.json.JSONObject().put("blobId", "b_valid_123").put("length", 10).put("mime", "audio/mpeg")
        assertEquals("b_valid_123", LtBlobMeta.fromJson(good)?.blobId)

        val seq = LtSequencer()
        seq.commitAppend(listOf(item("t1", durMs = 180_000L), item("t2")), fromGuest = false, roomNowMs = 1000L)
        seq.onSourceReady("peerA", "t1", seq.playRev, LtBlobMeta("b1", 1000, "audio/mpeg"), roomNowMs = 1000L)
        // Premature guest trackEnded at t=5s of a 180s track must be rejected.
        assertNull(seq.onTrackEnded(seq.playRev, roomNowMs = 6000L, fromGuest = true))
        // Near end (t=178s of 180s) is accepted.
        assertNotNull(seq.onTrackEnded(seq.playRev, roomNowMs = 179_000L, fromGuest = true))
    }

    @Test
    fun sourceExtrasUpdatesArtworkAndLyricsWithoutBumpingPlayRev() {
        val seq = LtSequencer()
        seq.commitAppend(listOf(item("t1", peer = "peerA")), fromGuest = false, roomNowMs = 10L)
        seq.onSourceReady("peerA", "t1", seq.playRev, LtBlobMeta("b_audio", 1000, "audio/mpeg"), roomNowMs = 20L)
        val playRevBefore = seq.playRev
        val revBefore = seq.rev

        // Wrong peer and traversal blobId are rejected.
        assertNull(seq.onSourceExtras("peerB", "t1", playRevBefore, "a_123", "l_456"))
        assertNull(seq.onSourceExtras("peerA", "t1", playRevBefore, "../bad", ""))

        // Valid extras update blob meta, bump rev, and preserve playRev.
        val snap = seq.onSourceExtras("peerA", "t1", playRevBefore, "a_123", "l_456")
        assertNotNull(snap)
        assertEquals(playRevBefore, snap!!.playRev)
        assertTrue(snap.rev > revBefore)
        assertEquals("a_123", snap.blob!!.artBlobId)
        assertEquals("l_456", snap.blob!!.lyricsBlobId)
    }

    @Test
    fun readOnlyGuestTrackEndedAndMissingPlayRevIntentsAreRejected() {
        val seq = LtSequencer()
        seq.commitAppend(listOf(item("t1", durMs = 0L), item("t2")), fromGuest = false, roomNowMs = 1000L)
        seq.onSourceReady("peerA", "t1", seq.playRev, LtBlobMeta("b1", 1000, "audio/mpeg"), roomNowMs = 1000L)

        // Unknown-duration track played < 2000ms rejects premature guest trackEnded.
        assertNull(seq.onTrackEnded(seq.playRev, roomNowMs = 1500L, fromGuest = true))

        // Under READ_ONLY, guest trackEnded is ALWAYS rejected even after track finishes.
        seq.commitSetGuestPolicy(LtGuestPolicy.READ_ONLY, fromGuest = false)
        assertNull(seq.onTrackEnded(seq.playRev, roomNowMs = 10_000L, fromGuest = true))

        // Back to FULL, transport intents without explicit expectedPlayRev are rejected.
        seq.commitSetGuestPolicy(LtGuestPolicy.FULL, fromGuest = false)
        val missingPause = LtIntentDispatch.applyGuestIntent(seq, "guest", JSONObject().put("action", "pause"), 5000L)
        assertNotNull(missingPause)
        assertFalse(missingPause!!.ok)
        assertEquals("missing_play_rev", missingPause.errorCode)

        val missingSeek = LtIntentDispatch.applyGuestIntent(seq, "guest", JSONObject().put("action", "seek").put("positionMs", 1000L), 5000L)
        assertNotNull(missingSeek)
        assertFalse(missingSeek!!.ok)
        assertEquals("missing_play_rev", missingSeek.errorCode)

        val validPause = LtIntentDispatch.applyGuestIntent(seq, "guest", JSONObject().put("action", "pause").put("expectedPlayRev", seq.playRev), 5000L)
        assertNotNull(validPause)
        assertTrue(validPause!!.ok)
    }

    @Test
    fun seedInitialKeepsPlayingPositionMidSong() {
        val seq = LtSequencer()
        val snap = seq.seedInitial(item("seed"), positionMs = 83_000L, paused = false, nowMonoMs = 1_000L)
        assertEquals(listOf("seed"), snap.items.map { it.itemId })
        assertEquals("seed", snap.currentItemId)
        assertEquals(1L, snap.rev)
        assertEquals(1L, snap.playRev)
        assertEquals(LtPhase.PREPARING, snap.phase)
        assertEquals(83_000L, snap.positionMs)
        assertFalse(snap.paused)
        assertEquals(1_000L, snap.positionAtMonoMs)
        assertNull(snap.blob)
        assertEquals("seed", seq.pq.currentItemId)
        assertEquals(1, seq.pq.size)
    }

    @Test
    fun seedInitialPausedAtZeroClampsNegativePosition() {
        val seq = LtSequencer()
        val snap = seq.seedInitial(item("seed"), positionMs = -50L, paused = true, nowMonoMs = 7L)
        assertEquals(0L, snap.positionMs)
        assertTrue(snap.paused)
        assertEquals(LtPhase.PREPARING, snap.phase)
    }

    @Test
    fun seedInitialSourceReadyPreservesPositionAndPausedState() {
        val blob = LtBlobMeta("b_seed", 1_000L, "audio/mpeg")
        val playing = LtSequencer()
        val s1 = playing.seedInitial(item("seed", peer = "host"), positionMs = 42_000L, paused = false, nowMonoMs = 100L)
        val ready = playing.onSourceReady("host", "seed", s1.playRev, blob, roomNowMs = 900L)
        assertNotNull(ready)
        assertEquals(LtPhase.PLAYING, ready!!.phase)
        assertEquals(42_000L, ready.positionMs)
        assertFalse(ready.paused)
        assertEquals(900L, ready.positionAtMonoMs)

        val paused = LtSequencer()
        val s2 = paused.seedInitial(item("seed", peer = "host"), positionMs = 0L, paused = true, nowMonoMs = 100L)
        val ready2 = paused.onSourceReady("host", "seed", s2.playRev, blob, roomNowMs = 900L)
        assertNotNull(ready2)
        assertEquals(0L, ready2!!.positionMs)
        assertTrue(ready2.paused)
        // A later append must not hijack the seeded current item.
        val app = paused.commitAppend(listOf(item("next")), fromGuest = true, roomNowMs = 1_000L)
        assertEquals("seed", app.snapshot!!.currentItemId)
    }

    @Test
    fun seedQueueCarriesWholeQueueOrderModeAndPosition() {
        val seq = LtSequencer()
        val items = listOf(item("a", "host"), item("b", "host"), item("c", "host"), item("d", "host"))
        val snap = seq.seedQueue(items, listOf("c", "a", "d", "b"), "a", "all", true, 61_000L, false, 50L)
        assertEquals(listOf("a", "b", "c", "d"), snap.items.map { it.itemId })
        assertEquals(listOf("c", "a", "d", "b"), snap.playOrder)
        assertEquals("a", snap.currentItemId)
        assertEquals("all", snap.repeatMode)
        assertTrue(snap.shuffle)
        assertEquals(LtPhase.PREPARING, snap.phase)
        assertEquals(61_000L, snap.positionMs)
        assertFalse(snap.paused)
        assertEquals(1L, snap.playRev)
        // Guests mirror the same queue and continue in the host's play order.
        assertEquals("d", seq.pq.next(auto = true))
        val ready = seq.onSourceReady("host", "a", snap.playRev, LtBlobMeta("b_a", 1_000L, "audio/mpeg"), 900L)!!
        assertEquals(61_000L, ready.positionMs)
        assertEquals(LtPhase.PLAYING, ready.phase)
    }

    @Test
    fun seedQueueDedupsCapsAndFallsBackWhenCurrentMissing() {
        val seq = LtSequencer()
        val bulk = (1..230).map { item("s$it", "host") } + item("s1", "host")
        val snap = seq.seedQueue(bulk, bulk.map { it.itemId }, "s5", "off", false, 10_000L, false, 1L)
        assertEquals(LtSequencer.MAX_QUEUE_SIZE, snap.items.size)
        assertEquals(LtSequencer.MAX_QUEUE_SIZE, snap.items.map { it.itemId }.toSet().size)
        assertEquals("s5", snap.currentItemId)

        val missing = LtSequencer().seedQueue(listOf(item("x", "host")), listOf("x"), "gone", "off", false, 9_000L, false, 1L)
        assertEquals("x", missing.currentItemId)
        assertEquals(0L, missing.positionMs)
        assertTrue(missing.paused)

        val empty = LtSequencer().seedQueue(emptyList(), emptyList(), "", "off", false, 9_000L, false, 1L)
        assertEquals(LtPhase.EMPTY, empty.phase)
        assertTrue(empty.paused)
        assertTrue(empty.items.isEmpty())
    }

    @Test
    fun shortCodesResolveBeforeJoiningWhileFullLinksGoStraightIn() {
        assertTrue(mygo_core.listen.LtBridgeClient.isShortCode("ABC-DEF"))
        assertTrue(mygo_core.listen.LtBridgeClient.isShortCode("abc def"))
        assertFalse(mygo_core.listen.LtBridgeClient.isShortCode("mygo-music://jam/join?r=x&p=y"))
        assertFalse(mygo_core.listen.LtBridgeClient.isShortCode("https://jam.example.com/join"))
        assertFalse(mygo_core.listen.LtBridgeClient.isShortCode("   "))
    }

    @Test
    fun pausedPreparingSeedAllowsSeekBeforePlayWhileUnpausedPreparingIgnoresSeek() {
        val seq = LtSequencer()
        val seeded = seq.seedInitial(item("a", "host"), positionMs = 10_000L, paused = true, nowMonoMs = 100L)
        assertEquals(LtPhase.PREPARING, seeded.phase)
        val seeked = seq.commitSeek(seeded.playRev, targetPosMs = 45_000L, fromGuest = false, roomNowMs = 200L)
        assertTrue(seeked.ok)
        assertEquals(45_000L, seeked.snapshot!!.positionMs)
        assertEquals(1L, seeked.snapshot!!.seekSeq)
        // Playing then preserves the seeked position once source becomes ready.
        val resumed = seq.commitPlay(seeded.playRev, fromGuest = false, roomNowMs = 250L).snapshot!!
        assertFalse(resumed.paused)
        // Unpaused PREPARING still ignores seek.
        val ignored = seq.commitSeek(resumed.playRev, targetPosMs = 90_000L, fromGuest = false, roomNowMs = 260L).snapshot!!
        assertEquals(45_000L, ignored.positionMs)
        val ready = seq.onSourceReady("host", "a", resumed.playRev, LtBlobMeta("b_a", 1_000L, "audio/mpeg"), 300L)!!
        assertEquals(45_000L, ready.positionMs)
    }
}

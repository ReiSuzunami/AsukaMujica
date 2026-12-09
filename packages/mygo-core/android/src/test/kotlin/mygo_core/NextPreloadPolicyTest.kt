package mygo_core

import mygo_core.player.NextPreloadPolicy
import mygo_core.player.NextPreloadPolicy.Step
import mygo_core.player.PlayQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The shared 70% next-track preload policy (normal playback + Listen Together). */
class NextPreloadPolicyTest {
    private fun track(id: String) = QueueTrack(
        itemId = id, pluginId = "p", trackId = "t_$id", title = id, artist = "a", album = "",
        artworkUrl = "", durationMs = 200_000L, remoteMode = false, url = "",
    )

    @Test
    fun armsExactlyAtSeventyPercentAndOnlyWhilePlaying() {
        assertEquals(140_000L, NextPreloadPolicy.thresholdMs(200_000L))
        assertEquals(1L, NextPreloadPolicy.msUntilArmed(200_000L, 139_999L, playing = true))
        assertEquals(0L, NextPreloadPolicy.msUntilArmed(200_000L, 140_000L, playing = true))
        assertEquals(0L, NextPreloadPolicy.msUntilArmed(200_000L, 199_000L, playing = true))
        assertEquals(140_000L, NextPreloadPolicy.msUntilArmed(200_000L, -5L, playing = true))
        assertNull(NextPreloadPolicy.msUntilArmed(200_000L, 150_000L, playing = false))
        assertNull(NextPreloadPolicy.msUntilArmed(0L, 150_000L, playing = true))
        assertNull(NextPreloadPolicy.msUntilArmed(-1L, 0L, playing = true))
    }

    @Test
    fun nextItemMatchesAutoAdvanceExceptRepeatOne() {
        val rnd = Random(7)
        repeat(60) { round ->
            val pq = PlayQueue(random = Random(round))
            val n = 1 + rnd.nextInt(8)
            pq.set((0 until n).map { track("i$it") }, rnd.nextInt(n))
            pq.setShuffle(rnd.nextBoolean())
            for (mode in listOf(PlayQueue.REPEAT_OFF, PlayQueue.REPEAT_ALL, PlayQueue.REPEAT_ONE)) {
                pq.setRepeat(mode)
                for (cur in pq.playOrder) {
                    pq.moveTo(cur)
                    val predicted = NextPreloadPolicy.nextItemId(pq.playOrder, pq.currentItemId, pq.repeatMode)
                    val actual = pq.next(auto = true)
                    if (mode == PlayQueue.REPEAT_ONE || actual == cur) assertNull(predicted) else assertEquals(actual, predicted)
                }
            }
        }
        assertNull(NextPreloadPolicy.nextItemId(emptyList(), "", PlayQueue.REPEAT_ALL))
        assertNull(NextPreloadPolicy.nextItemId(listOf("a"), "a", PlayQueue.REPEAT_ALL))
        assertNull(NextPreloadPolicy.nextItemId(listOf("a", "b"), "zz", PlayQueue.REPEAT_OFF))
    }

    @Test
    fun decideWaitsThenStartsAndNeverDoubleStarts() {
        val before = NextPreloadPolicy.decide(true, true, 200_000L, 100_000L, "b", heldItemId = "")
        assertEquals(NextPreloadPolicy.Decision(false, Step.Wait(40_000L)), before)
        val at = NextPreloadPolicy.decide(true, true, 200_000L, 140_000L, "b", heldItemId = "")
        assertEquals(NextPreloadPolicy.Decision(false, Step.Start("b")), at)
        // Already preloading/preloaded the same next item: one preload only.
        val again = NextPreloadPolicy.decide(true, true, 200_000L, 160_000L, "b", heldItemId = "b")
        assertEquals(NextPreloadPolicy.Decision(false, Step.Idle), again)
    }

    @Test
    fun decideKeepsWhilePausedAndDropsWhenNextChangesOrDisabled() {
        // Paused: nothing armed, the held preload stays (next item unchanged).
        assertEquals(NextPreloadPolicy.Decision(false, Step.Idle), NextPreloadPolicy.decide(true, false, 200_000L, 150_000L, "b", "b"))
        // Next-up changed (enqueueNext / remove / shuffle): drop and start the new one at once (past 70%).
        assertEquals(NextPreloadPolicy.Decision(true, Step.Start("c")), NextPreloadPolicy.decide(true, true, 200_000L, 150_000L, "c", "b"))
        // ...or wait for 70% when the switch happened before it.
        assertEquals(NextPreloadPolicy.Decision(true, Step.Wait(40_000L)), NextPreloadPolicy.decide(true, true, 200_000L, 100_000L, "c", "b"))
        // Repeat-one / queue end: no next item -> drop.
        assertEquals(NextPreloadPolicy.Decision(true, Step.Idle), NextPreloadPolicy.decide(true, true, 200_000L, 150_000L, null, "b"))
        // Disabled (crossfade on, room, remote): drop and stay idle.
        assertEquals(NextPreloadPolicy.Decision(true, Step.Idle), NextPreloadPolicy.decide(false, true, 200_000L, 150_000L, "b", "b"))
        assertEquals(NextPreloadPolicy.Decision(false, Step.Idle), NextPreloadPolicy.decide(false, true, 200_000L, 150_000L, "b", ""))
        // Unknown duration: never armed.
        assertEquals(NextPreloadPolicy.Decision(false, Step.Idle), NextPreloadPolicy.decide(true, true, 0L, 150_000L, "b", ""))
    }

    /** Normal playback: the warmer's state loop over real queue mutations (NextTrackWarmer.evaluate). */
    @Test
    fun normalPlaybackWarmFollowsQueueMutationsAndRepeatModes() {
        val pq = PlayQueue(random = Random(1))
        pq.set(listOf(track("a"), track("b"), track("c")), 0)
        var held = ""
        var started = mutableListOf<String>()
        var dropped = 0
        fun tick(pos: Long, playing: Boolean = true, crossfadeOn: Boolean = false) {
            val d = NextPreloadPolicy.decide(
                enabled = !crossfadeOn, playing = playing, durationMs = 200_000L, positionMs = pos,
                nextItemId = NextPreloadPolicy.nextItemId(pq.playOrder, pq.currentItemId, pq.repeatMode), heldItemId = held,
            )
            if (d.dropHeld) { held = ""; dropped++ }
            (d.step as? Step.Start)?.let { held = it.itemId; started += it.itemId }
        }
        tick(10_000L); tick(139_000L)
        assertTrue(started.isEmpty())
        tick(140_000L); tick(150_000L); tick(190_000L)
        assertEquals(listOf("b"), started)
        // enqueueNext moves the next-up item: the old warm is dropped, the new one starts.
        val inserted = pq.enqueueNext(track("x"))
        tick(191_000L)
        assertEquals(1, dropped)
        assertEquals(listOf("b", inserted.itemId), started)
        // Removing the warmed next item drops it again.
        pq.remove(inserted.itemId)
        tick(192_000L)
        assertEquals(2, dropped)
        assertEquals("b", held)
        // Repeat-one: no next track, nothing warmed.
        pq.setRepeat(PlayQueue.REPEAT_ONE)
        tick(193_000L)
        assertEquals("", held)
        pq.setRepeat(PlayQueue.REPEAT_OFF)
        // Crossfade on owns preloading: the warm is never started alongside its standby deck.
        tick(194_000L, crossfadeOn = true)
        assertEquals("", held)
        // Paused: no new warm.
        tick(195_000L, playing = false)
        assertEquals("", held)
        // Last item with repeat off: queue end, nothing to warm.
        pq.moveTo("c")
        tick(195_000L)
        assertEquals("", held)
        pq.setRepeat(PlayQueue.REPEAT_ALL)
        tick(195_000L)
        assertEquals(pq.playOrder.first(), held)
        assertFalse(started.isEmpty())
    }
}

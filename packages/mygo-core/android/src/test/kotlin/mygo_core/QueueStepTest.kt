package mygo_core

import kotlin.random.Random
import mygo_core.player.PlayQueue
import mygo_core.player.PlayQueue.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** [PlayQueue.step]: the decision behind MyGoPlayer.stepQueue (MiniPlayer swipes). */
class QueueStepTest {
    private var ids = 0
    private fun queue(seed: Int = 7) = PlayQueue(Random(seed)) { "id${ids++}" }
    private fun tracks(vararg trackIds: String) =
        trackIds.map { QueueTrack(pluginId = "p", trackId = it, title = it) }
    private fun PlayQueue.idOf(index: Int) = tracks[index].itemId

    @Test
    fun explicitItemIdHitLoadsThatExactEntry() {
        val q = queue()
        q.set(tracks("a", "b", "a"), 0)
        val dup = q.idOf(2)
        assertEquals(Step.Load(dup), q.step(0, dup, currentSettled = true))
        // The delta is ignored when an itemId is given.
        assertEquals(Step.Load(dup), q.step(-1, dup, currentSettled = true))
        // Deciding never moves the queue by itself.
        assertEquals(q.idOf(0), q.currentItemId)
    }

    @Test
    fun explicitItemIdMissIsNotQueued() {
        val q = queue()
        q.set(tracks("a", "b"), 0)
        assertEquals(Step.NotQueued, q.step(1, "nope", currentSettled = true))
        assertEquals(Step.NotQueued, queue().step(0, "nope", currentSettled = false))
    }

    @Test
    fun explicitCurrentEntryStaysWhenSettledAndLoadsWhenNot() {
        val q = queue()
        q.set(tracks("a", "b"), 1)
        val cur = q.idOf(1)
        assertEquals(Step.Stay(cur), q.step(0, cur, currentSettled = true))
        // Cold start (nothing loaded or loading) or after a failed load: load it.
        assertEquals(Step.Load(cur), q.step(0, cur, currentSettled = false))
    }

    @Test
    fun positiveDeltaStepsToNextAndStopsAtEndWithRepeatOff() {
        val q = queue()
        q.set(tracks("a", "b", "c"), 0)
        assertEquals(Step.Load(q.idOf(1)), q.step(1, "", currentSettled = true))
        // Only the sign counts.
        assertEquals(Step.Load(q.idOf(1)), q.step(5, "", currentSettled = false))
        q.moveTo(q.idOf(2))
        assertEquals(Step.Boundary, q.step(1, "", currentSettled = true))
    }

    @Test
    fun negativeDeltaStepsToPreviousAndStopsAtStartWithRepeatOff() {
        val q = queue()
        q.set(tracks("a", "b", "c"), 2)
        assertEquals(Step.Load(q.idOf(1)), q.step(-1, "", currentSettled = true))
        assertEquals(Step.Load(q.idOf(1)), q.step(-3, "", currentSettled = true))
        q.moveTo(q.idOf(0))
        assertEquals(Step.Boundary, q.step(-1, "", currentSettled = true))
    }

    @Test
    fun zeroDeltaWithoutItemIdIsBoundary() {
        val q = queue()
        q.set(tracks("a", "b", "c"), 1)
        assertEquals(Step.Boundary, q.step(0, "", currentSettled = true))
    }

    @Test
    fun repeatAllWrapsBothWays() {
        val q = queue()
        q.set(tracks("a", "b", "c"), 2)
        q.setRepeat(PlayQueue.REPEAT_ALL)
        assertEquals(Step.Load(q.idOf(0)), q.step(1, "", currentSettled = true))
        q.moveTo(q.idOf(0))
        assertEquals(Step.Load(q.idOf(2)), q.step(-1, "", currentSettled = true))
    }

    @Test
    fun shuffleStepsFollowPlayOrderNotDisplayOrder() {
        val q = queue(seed = 3)
        q.set(tracks("a", "b", "c", "d", "e", "f"), 0)
        q.setShuffle(true)
        val order = q.playOrder
        assertEquals(q.idOf(0), order.first())
        assertNotEquals("the seed must give a non-identity order", q.tracks.map { it.itemId }, order)
        assertEquals(Step.Load(order[1]), q.step(1, "", currentSettled = true))
        q.moveTo(order[3])
        assertEquals(Step.Load(order[4]), q.step(1, "", currentSettled = true))
        assertEquals(Step.Load(order[2]), q.step(-1, "", currentSettled = true))
        // The order's start: repeat off is a boundary, repeat all wraps to the order's last.
        q.moveTo(order[0])
        assertEquals(Step.Boundary, q.step(-1, "", currentSettled = true))
        q.setRepeat(PlayQueue.REPEAT_ALL)
        assertEquals(Step.Load(order.last()), q.step(-1, "", currentSettled = true))
    }

    @Test
    fun multiItemRepeatOneMovesOnAndWraps() {
        val q = queue()
        q.set(tracks("a", "b", "c"), 2)
        q.setRepeat(PlayQueue.REPEAT_ONE)
        // A user step never replays the current entry under repeat one: it moves on, wrapping.
        assertEquals(Step.Load(q.idOf(0)), q.step(1, "", currentSettled = true))
        q.moveTo(q.idOf(0))
        assertEquals(Step.Load(q.idOf(2)), q.step(-1, "", currentSettled = true))
        assertEquals(Step.Load(q.idOf(1)), q.step(1, "", currentSettled = true))
    }

    @Test
    fun singleItemQueueIsBoundaryInEveryRepeatMode() {
        for (mode in listOf(PlayQueue.REPEAT_OFF, PlayQueue.REPEAT_ALL, PlayQueue.REPEAT_ONE)) {
            val q = queue()
            q.set(tracks("solo"), 0)
            q.setRepeat(mode)
            assertEquals(mode, Step.Boundary, q.step(1, "", currentSettled = true))
            assertEquals(mode, Step.Boundary, q.step(-1, "", currentSettled = false))
            // Selecting the only entry explicitly still works.
            assertEquals(mode, Step.Stay(q.idOf(0)), q.step(0, q.idOf(0), currentSettled = true))
        }
    }

    @Test
    fun emptyQueueIsBoundary() {
        val q = queue()
        assertEquals(Step.Boundary, q.step(1, "", currentSettled = false))
        assertEquals(Step.Boundary, q.step(-1, "", currentSettled = false))
    }
}

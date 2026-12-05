package mygo_core

import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import mygo_core.player.AudioCache
import mygo_core.player.DebouncedWriter
import mygo_core.player.LoadContext
import mygo_core.player.MyGoMediaSessionService
import mygo_core.player.PlayQueue
import mygo_core.player.QueueStore
import mygo_core.player.ResumptionGate
import mygo_core.player.audioCacheKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The queue's persistence, writer, load context, resumption gate, remote follow and audio cache key. */
class PlaybackQueueSupportTest {
    private var ids = 0
    private fun queue(seed: Int = 7) = PlayQueue(Random(seed)) { "id${ids++}" }
    private fun t(trackId: String, itemId: String = "") = QueueTrack(itemId = itemId, pluginId = "p", trackId = trackId, title = trackId)
    private fun tracks(vararg trackIds: String) = trackIds.map { t(it) }

    @Test
    fun persistenceRoundTripsThroughTheStore() {
        val q = queue()
        q.quality = "lossless"
        q.set(tracks("a", "b", "a", "c"), 2)
        q.setRepeat("all")
        q.setShuffle(true)
        q.enqueueNext(t("x").copy(remoteMode = true, durationMs = 123L, artworkUrl = "https://i/{size}"))
        val dir = Files.createTempDirectory("mygo-q").toFile()
        val store = QueueStore(File(dir, MyGoMediaSessionService.STATE_FILE))
        store.write(q.toJson(45_000L).toString())
        assertFalse(File(dir, "${MyGoMediaSessionService.STATE_FILE}.tmp").exists())

        val r = PlayQueue(Random(1))
        val pos = r.restore(JSONObject(store.read()!!))
        assertEquals(45_000L, pos)
        assertEquals(q.tracks, r.tracks)
        assertEquals(q.playOrder, r.playOrder)
        assertEquals(q.currentItemId, r.currentItemId)
        assertEquals(q.version, r.version)
        assertEquals("all", r.repeatMode)
        assertTrue(r.shuffle)
        assertEquals("lossless", r.quality)
        dir.deleteRecursively()
    }

    @Test
    fun storeOverwritesAtomicallyAndReadsNullWhenMissing() {
        val dir = Files.createTempDirectory("mygo-q").toFile()
        val store = QueueStore(File(dir, "state.json"))
        assertNull(store.read())
        store.write("""{"a":1}""")
        store.write("""{"a":2}""")
        assertEquals("""{"a":2}""", store.read())
        dir.deleteRecursively()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun debouncedWriterCoalescesAndLetsMutationsJumpTheQueue() {
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        val written = ArrayList<String>()
        val w = DebouncedWriter(scope, { written += it }, now = { dispatcher.scheduler.currentTime })
        w.submit("pos1", 500)
        w.submit("pos2", 500)
        scope.advanceTimeBy(499)
        scope.runCurrent()
        assertTrue(written.isEmpty())
        scope.advanceTimeBy(2)
        scope.runCurrent()
        assertEquals(listOf("pos2"), written)

        w.submit("pos3", 500)
        w.submit("queue", 0) // a queue mutation: written at once, carrying the newest state
        scope.runCurrent()
        assertEquals(listOf("pos2", "queue"), written)
        scope.advanceUntilIdle()
        assertEquals(listOf("pos2", "queue"), written)
    }

    @Test
    fun aSubmissionDuringAWriteIsAlwaysWrittenAfterIt() {
        val dir = Files.createTempDirectory("mygo-q").toFile()
        val store = QueueStore(File(dir, "state.json"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val oldWriting = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val order = java.util.Collections.synchronizedList(ArrayList<String>())
        val w = DebouncedWriter(scope, { json ->
            if (json == "old") {
                oldWriting.countDown()
                assertTrue(releaseOld.await(5, TimeUnit.SECONDS))
            }
            store.write(json)
            order += json
        })
        try {
            w.submit("old", 0)
            assertTrue(oldWriting.await(5, TimeUnit.SECONDS))
            // "new" is committed while "old" is still being written (the writer is busy).
            w.submit("new", 0)
            releaseOld.countDown()
            val deadline = System.currentTimeMillis() + 5_000
            while (store.read() != "new" && System.currentTimeMillis() < deadline) Thread.sleep(5)
            assertEquals("new", store.read())
            assertEquals(listOf("old", "new"), order.toList())
            // An explicit flush with nothing pending changes nothing.
            w.flush()
            assertEquals("new", store.read())
        } finally {
            releaseOld.countDown()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun manyConcurrentCommitsAlwaysEndWithTheNewest() {
        repeat(20) { round ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val last = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val w = DebouncedWriter(scope, { json -> Thread.sleep(1); last.set(json) })
            val threads = (0 until 4).map { t ->
                Thread { for (i in 0 until 25) w.submit("t$t-$i", if (i % 3 == 0) 5L else 0L) }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join() }
            w.submit("final-$round", 0)
            val deadline = System.currentTimeMillis() + 5_000
            while (last.get() != "final-$round" && System.currentTimeMillis() < deadline) Thread.sleep(2)
            assertEquals("final-$round", last.get())
            w.flush()
            assertEquals("final-$round", last.get())
            scope.cancel()
        }
    }

    @Test
    fun loadContextCacheKeyAndStaleness() {
        val ctx = LoadContext("p", "t", "i", "high", sessionGen = 3, loadGen = 9)
        assertEquals(audioCacheKey("p", "t", "high", 3), ctx.cacheKey)
        assertTrue(ctx.cacheKey.startsWith(AudioCache.pluginPrefix("p")))
        assertTrue(ctx.isCurrent(9, 3))
        assertFalse(ctx.isCurrent(10, 3))
        assertFalse(ctx.isCurrent(9, 4))
    }

    @Test
    fun remoteFollowMapsDuplicateTrackIdsByPosition() {
        // The same trackId queued twice: the device moving a -> b -> a lands on the second entry.
        val trackIds = listOf("a", "b", "a", "c")
        assertEquals(1, MyGoMediaSessionService.remoteFollow(trackIds, 0, "b"))
        assertEquals(2, MyGoMediaSessionService.remoteFollow(trackIds, 1, "a"))
        assertEquals(3, MyGoMediaSessionService.remoteFollow(trackIds, 2, "c"))
        // Back to an earlier one (the device's own previous): found from the start.
        assertEquals(0, MyGoMediaSessionService.remoteFollow(trackIds, 3, "a"))
        assertEquals(-1, MyGoMediaSessionService.remoteFollow(trackIds, 0, "zzz"))
        assertEquals(-1, MyGoMediaSessionService.remoteFollow(trackIds, 0, ""))
    }

    @Test
    fun remoteAdvanceFollowsAdjacentDuplicatesByWrapAndIgnoresSeek() {
        val trackIds = listOf("a", "a", "b")
        // Mid-track progress: stays on index 0.
        assertEquals(-1, mygo_core.player.remoteAdvanceIndex(trackIds, 0, "a", "a", 50_000L, 51_000L, 180_000L, false))
        // End-of-track wrap from near duration back to start: advances A1 -> A2!
        assertEquals(1, mygo_core.player.remoteAdvanceIndex(trackIds, 0, "a", "a", 176_000L, 1_000L, 180_000L, false))
        // User explicitly seeked back to 0: MUST NOT falsely advance!
        assertEquals(-1, mygo_core.player.remoteAdvanceIndex(trackIds, 0, "a", "a", 176_000L, 1_000L, 180_000L, true))
        // Different trackId advances normally.
        assertEquals(2, mygo_core.player.remoteAdvanceIndex(trackIds, 1, "a", "b", 10_000L, 0L, 180_000L, false))
    }

    // ---- playback resumption vs a user pause ----

    @Test
    fun pauseDuringResumptionSwallowsOnlyMedia3sNextPlay() {
        val g = ResumptionGate()
        g.begin()
        g.onPause()
        val e1 = g.finish()
        assertTrue(e1 > 0L)
        assertFalse(g.allowSessionPlay()) // Media3's play() after the resumption: kept paused
        assertTrue(g.allowSessionPlay()) // the user's next play goes through

        g.begin()
        assertEquals(0L, g.finish()) // no pause: nothing swallowed
        assertTrue(g.allowSessionPlay())

        g.begin()
        g.onPause()
        g.onUserPlay() // the user played again before it resolved: play wins
        assertEquals(0L, g.finish())
        assertTrue(g.allowSessionPlay())

        g.begin()
        g.onPause()
        val e2 = g.finish()
        assertTrue(e2 > 0L)
        g.expire(e2) // Media3 never sent its play(): nothing lingers
        assertTrue(g.allowSessionPlay())

        g.onPause() // no resumption pending: an ordinary pause
        assertEquals(0L, g.finish())
    }

    @Test
    fun pauseDuringOverlappingResumptionsSwallowsAllPostFuturePlays() {
        val g = ResumptionGate()
        g.begin()
        g.begin() // two overlapping onPlaybackResumption calls sharing one loadJob
        g.onPause()
        val e1 = g.finish()
        val e2 = g.finish()
        assertTrue(e1 > 0L && e2 > e1)
        // Earlier future's expiry timer MUST NOT clear the later future's swallow!
        g.expire(e1)
        assertFalse(g.allowSessionPlay()) // Media3 play() for future #1
        assertFalse(g.allowSessionPlay()) // Media3 play() for future #2
        assertTrue(g.allowSessionPlay()) // subsequent explicit user play goes through
    }

    @Test
    fun repeatModesMapToMedia3() {
        for (m in listOf("off", "all", "one")) {
            assertEquals(m, MyGoMediaSessionService.repeatFromPlayer(MyGoMediaSessionService.repeatToPlayer(m)))
        }
        assertEquals("unavailable", MyGoMediaSessionService.playerErrorCode(2004))
        assertEquals("internalError", MyGoMediaSessionService.playerErrorCode(4001))
    }

    // ---- the persistent audio cache key ----

    @Test
    fun audioCacheKeyCarriesNoRawTrackIdOrPluginId() {
        val trackId = "https://cdn.example.com/a.mp3?token=SECRET-TOKEN-123"
        val key = audioCacheKey("netease-plugin", trackId, "lossless", 4)
        assertFalse(key, key.contains("SECRET-TOKEN-123"))
        assertFalse(key, key.contains("token"))
        assertFalse(key, key.contains("cdn.example.com"))
        assertFalse(key, key.contains("netease-plugin"))
        assertFalse(key, key.contains("lossless"))
        assertTrue(key.startsWith(AudioCache.pluginPrefix("netease-plugin")))
        assertTrue(Regex("[0-9a-f]{32}\\|[0-9a-f]{64}").matches(key))
        // Deterministic: the same tuple is the same entry.
        assertEquals(key, audioCacheKey("netease-plugin", trackId, "lossless", 4))
    }

    @Test
    fun audioCacheKeysOfDifferentTuplesNeverCollide() {
        val tuples = listOf(
            listOf("p", "t", "high", "1"),
            listOf("p", "t", "high", "2"),
            listOf("p", "t", "low", "1"),
            listOf("p", "u", "high", "1"),
            listOf("q", "t", "high", "1"),
            // Ambiguous without length prefixes: "a|b" + "c" vs "a" + "b|c".
            listOf("a|b", "c", "q", "1"),
            listOf("a", "b|c", "q", "1"),
            listOf("p", "t|high", "", "1"),
            listOf("p", "t", "|high", "1"),
            listOf("p", "1:t", "high", "1"),
            listOf("p", "", "1:thigh", "1"),
        )
        val keys = tuples.map { (p, t, q, g) -> audioCacheKey(p, t, q, g.toLong()) }
        assertEquals(keys.size, keys.toSet().size)
        // Every plugin's keys share its prefix, and no other plugin's.
        assertTrue(keys[0].startsWith(AudioCache.pluginPrefix("p")))
        assertFalse(keys[4].startsWith(AudioCache.pluginPrefix("p")))
        assertFalse(AudioCache.pluginPrefix("p") == AudioCache.pluginPrefix("q"))
    }
}

package mygo_core.ui

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bucketed decode sides, the two-tier artwork cache, and the track-skip grace crossfade's decisions. */
class ArtworkTieredCacheTest {
    private val mib = 1024L * 1024L

    @Test
    fun decodeSidesRoundUpToBuckets() {
        val expected = mapOf(
            -5 to 128, 0 to 128, 1 to 128, 128 to 128, 129 to 256, 168 to 256, 256 to 256, 300 to 384,
            384 to 384, 385 to 512, 504 to 512, 600 to 768, 918 to 1024, 1024 to 1024, 4000 to 1024,
        )
        for ((frame, side) in expected) assertEquals("frame=$frame", side, ArtworkFrameSpec.decodeSidePx(frame))
        assertTrue(ArtworkFrameSpec.DECODE_BUCKETS_PX.all { it <= ArtworkBitmaps.FRAME_MAX_DIM_PX })
    }

    @Test
    fun tierBytesAreBoundedByTheHeap() {
        val big = 512 * mib
        assertEquals(16 * mib, ArtworkTieredCache.thumbMaxBytes(big))
        assertEquals(20 * mib, ArtworkTieredCache.heroMaxBytes(big))
        // A small heap: a share of it, never under the floors.
        assertEquals(128 * mib / 16, ArtworkTieredCache.thumbMaxBytes(128 * mib))
        assertEquals(128 * mib / 12, ArtworkTieredCache.heroMaxBytes(128 * mib))
        assertEquals(4 * mib, ArtworkTieredCache.thumbMaxBytes(16 * mib))
        assertEquals(8 * mib, ArtworkTieredCache.heroMaxBytes(16 * mib))
    }

    private fun key(side: Int, path: String = "/a", mtime: Long = 1L, variant: Int = 0) = ArtworkBitmaps.Key(path, mtime, side, variant)

    @Test
    fun heroesAndThumbnailsLiveInTheirOwnTiers() {
        val cache = ArtworkTieredCache<String>(Long.MAX_VALUE, Long.MAX_VALUE) { 1L }
        for (i in 0 until ArtworkTieredCache.HERO_CAPACITY + 3) cache.store(key(1024, "/hero$i"), "hero$i")
        for (i in 0 until 50) cache.store(key(256, "/thumb$i"), "thumb$i")
        // Heroes evict only heroes; every thumbnail stays.
        assertEquals(ArtworkTieredCache.HERO_CAPACITY, cache.heroSize())
        assertEquals(50, cache.thumbSize())
        assertNull(cache.lookup(key(1024, "/hero0")))
        assertEquals("hero6", cache.lookup(key(1024, "/hero6")))
        for (i in 0 until ArtworkTieredCache.THUMB_CAPACITY + 10) cache.store(key(128, "/t$i"), "t$i")
        assertEquals(ArtworkTieredCache.THUMB_CAPACITY, cache.thumbSize())
        assertEquals(ArtworkTieredCache.HERO_CAPACITY, cache.heroSize())
        // 512 is the last thumbnail side (covers 144dp cards at 3.5x); 768+ live in hero tier.
        cache.store(key(512, "/edge"), "edge")
        assertEquals(ArtworkTieredCache.HERO_CAPACITY, cache.heroSize())
        assertEquals("edge", cache.lookup(key(512, "/edge")))
        cache.store(key(768, "/big"), "big")
        assertEquals(ArtworkTieredCache.HERO_CAPACITY, cache.heroSize())
        assertEquals("big", cache.lookup(key(768, "/big")))
    }

    @Test
    fun trimForUiHiddenAndClearAllReleaseCachedEntries() {
        val cache = ArtworkTieredCache<String>(100L, 100L) { 10L }
        for (i in 0 until 8) cache.store(key(256, "/t$i"), "t$i")
        for (i in 0 until 4) cache.store(key(1024, "/h$i"), "h$i")
        assertEquals(8, cache.thumbSize())
        assertEquals(4, cache.heroSize())

        // UI_HIDDEN keeps the latest hero (no flash on foreground return) and shrinks thumbs to <= 25% weight.
        cache.trimForUiHidden()
        assertEquals(1, cache.heroSize())
        assertEquals("h3", cache.lookup(key(1024, "/h3")))
        assertTrue(cache.thumbWeightBytes() <= 25L)

        // BACKGROUND / onLowMemory clears both tiers completely.
        cache.clearAll()
        assertEquals(0, cache.heroSize())
        assertEquals(0, cache.thumbSize())
        assertEquals(0L, cache.thumbWeightBytes())
        assertEquals(0L, cache.heroWeightBytes())
    }

    @Test
    fun memoryTrimLevelClassificationMatchesAndroid14PlusContract() {
        assertEquals(MemoryTrimCoordinator.Action.NONE, MemoryTrimCoordinator.classifyTrimLevel(5))
        assertEquals(MemoryTrimCoordinator.Action.NONE, MemoryTrimCoordinator.classifyTrimLevel(15))
        assertEquals(MemoryTrimCoordinator.Action.UI_HIDDEN, MemoryTrimCoordinator.classifyTrimLevel(20))
        assertEquals(MemoryTrimCoordinator.Action.BACKGROUND, MemoryTrimCoordinator.classifyTrimLevel(40))
        assertEquals(MemoryTrimCoordinator.Action.BACKGROUND, MemoryTrimCoordinator.classifyTrimLevel(80))
    }

    @Test
    fun aLargerDecodeOfTheSameFileServesASmallerRequest() {
        val cache = ArtworkTieredCache<String>(Long.MAX_VALUE, Long.MAX_VALUE) { 1L }
        cache.store(key(1024), "1024")
        cache.store(key(512), "512")
        cache.store(key(128), "128")
        assertEquals("128", cache.lookup(key(128)))
        // The smallest decode at least as large.
        assertEquals("512", cache.lookup(key(256)))
        assertEquals("512", cache.lookup(key(384)))
        assertEquals("1024", cache.lookup(key(768)))
        // Never a smaller one, never another mtime (an in-place rewrite), path or variant.
        val other = ArtworkTieredCache<String>(Long.MAX_VALUE, Long.MAX_VALUE) { 1L }
        other.store(key(256), "256")
        assertNull(other.lookup(key(512)))
        other.store(key(1024, mtime = 2L), "new mtime")
        assertNull(other.lookup(key(512)))
        other.store(key(1024, path = "/b"), "b")
        assertNull(other.lookup(key(512)))
        other.store(key(1024, variant = 1), "variant")
        assertNull(other.lookup(key(512)))
    }

    @Test
    fun tieredLoadsStillRevalidateEveryTime() {
        val base = Files.createTempDirectory("artwork-tiers").toFile()
        val saved = ThemePalette.artworkRoots
        try {
            val root = File(base, "cache/artwork-cache").apply { mkdirs() }
            val cover = File(root, "p/gen_1/cover").apply { parentFile!!.mkdirs(); writeText("A") }
            assertTrue(cover.setLastModified(1_700_000_000_000L))
            ThemePalette.artworkRoots = { listOf(root) }
            val cache = ArtworkTieredCache<String>(Long.MAX_VALUE, Long.MAX_VALUE) { 1L }
            var decodes = 0
            fun load(side: Int) = ArtworkBitmaps.loadValidated(cover.path, side, 0, cache) { f, k -> decodes++; "${f.readText()}@${k.sidePx}" }
            assertEquals("A@1024", load(1024)!!.value)
            // The hero serves the thumbnail straight from the cache.
            val thumb = load(256)!!
            assertTrue(thumb.cached)
            assertEquals("A@1024", thumb.value)
            assertEquals(1, decodes)
            // Purged: nothing is served, whatever either tier holds.
            assertTrue(cover.delete())
            assertNull(load(256))
            assertNull(load(1024))
            assertEquals(1, decodes)
            // Another account's cover at the same path: a fresh decode.
            cover.writeText("B")
            assertTrue(cover.setLastModified(1_700_000_100_000L))
            assertFalse(load(256)!!.cached)
            assertEquals(2, decodes)
        } finally {
            ThemePalette.artworkRoots = saved
            base.deleteRecursively()
        }
    }

    @Test
    fun skipGraceCrossfadesOrClears() {
        assertEquals(150L, ArtworkSwap.GRACE_CLEAR_MS)
        assertEquals(180L, ArtworkFrameSpec.FADE_IN_MS)
        // A new path keeps the shown cover only while attached.
        assertTrue(ArtworkSwap.holdDuringGrace(attached = true, hasCover = true))
        assertFalse(ArtworkSwap.holdDuringGrace(attached = false, hasCover = true))
        assertFalse(ArtworkSwap.holdDuringGrace(attached = true, hasCover = false))
        // Detached mid-grace: the previous track's held cover is dropped (no flash on re-attach); else kept.
        assertFalse(ArtworkSwap.keepOnDetach(inGrace = true))
        assertTrue(ArtworkSwap.keepOnDetach(inGrace = false))
        fun arrival(ok: Boolean = true, same: Boolean = false, grace: Boolean = false, cover: Boolean = false, cached: Boolean = false, anim: Boolean = true) =
            ArtworkSwap.arrival(ok, same, grace, cover, cached, anim)
        // Within the grace: cover to cover, decoded or cached; instant when it can't animate.
        assertEquals(ArtworkSwap.Arrival.CROSSFADE, arrival(grace = true, cover = true))
        assertEquals(ArtworkSwap.Arrival.CROSSFADE, arrival(grace = true, cover = true, cached = true))
        assertEquals(ArtworkSwap.Arrival.APPEAR, arrival(grace = true, cover = true, anim = false))
        // A failed or purged load clears at once, held cover included.
        assertEquals(ArtworkSwap.Arrival.CLEAR, arrival(ok = false, grace = true, cover = true))
        assertEquals(ArtworkSwap.Arrival.CLEAR, arrival(ok = false, cover = true))
        // The same bitmap again: nothing moves.
        assertEquals(ArtworkSwap.Arrival.KEEP, arrival(same = true, grace = true, cover = true))
        // After the grace expired (fallback shown): a decode fades in over it, a cache hit appears.
        assertEquals(ArtworkSwap.Arrival.FADE_IN, arrival())
        assertEquals(ArtworkSwap.Arrival.APPEAR, arrival(cached = true))
        // A resize / re-attach of the same path swaps without a fade.
        assertEquals(ArtworkSwap.Arrival.APPEAR, arrival(cover = true))
        // A crossfade interrupting one: the more visible cover stays underneath.
        assertTrue(ArtworkSwap.outgoingIsCurrent(0.7f, hasOutgoing = true))
        assertFalse(ArtworkSwap.outgoingIsCurrent(0.2f, hasOutgoing = true))
        assertTrue(ArtworkSwap.outgoingIsCurrent(0.2f, hasOutgoing = false))
    }
}

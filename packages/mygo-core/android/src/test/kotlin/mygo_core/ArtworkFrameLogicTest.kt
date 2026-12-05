package mygo_core

import java.nio.file.Files
import mygo_core.ui.AlbumColorMath
import mygo_core.ui.ArtworkBitmaps
import mygo_core.ui.ArtworkFrameSpec
import mygo_core.ui.BoundedLru
import mygo_core.ui.ThemePalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkFrameLogicTest {
    @Test
    fun artworkCacheIsOnlyReadAfterRevalidation() {
        val base = Files.createTempDirectory("artwork-purge").toFile()
        val saved = ThemePalette.artworkRoots
        try {
            val root = java.io.File(base, "cache/artwork-cache").apply { mkdirs() }
            val cover = java.io.File(root, "p/gen_1/cover").apply { parentFile!!.mkdirs(); writeText("cover A") }
            assertTrue(cover.setLastModified(1_700_000_000_000L))
            ThemePalette.artworkRoots = { listOf(root) }
            val cache = BoundedLru<ArtworkBitmaps.Key, String>(8, Long.MAX_VALUE) { 1L }
            var decodes = 0
            fun load(path: String = cover.path, side: Int = 64) =
                ArtworkBitmaps.loadValidated(path, side, 0, cache) { f, k -> decodes++; "${f.readText()}@${k.lastModified}#$decodes" }

            val first = load()!!
            assertFalse(first.cached)
            assertEquals(1, decodes)
            val again = load()!!
            assertTrue(again.cached)
            assertTrue(first.value === again.value)
            // Keyed by the validated canonical file and its mtime, never the raw path string.
            assertTrue(load(java.io.File(root, "p/gen_1/../gen_1/cover").path)!!.cached)
            // Another side is another entry.
            assertFalse(load(side = 128)!!.cached)
            assertEquals(2, decodes)

            // A purge (sign-out, removal, clean reset) deletes the file: its cached bitmaps are never served again.
            assertEquals(2, cache.size())
            assertTrue(cover.delete())
            assertNull(load())
            assertNull(load(side = 128))
            assertEquals(2, decodes)

            // The same path written again (another account's cover) is decoded afresh, never the purged one.
            cover.writeText("cover B")
            assertTrue(cover.setLastModified(1_700_000_100_000L))
            val fresh = load()!!
            assertFalse(fresh.cached)
            assertTrue(fresh.value.startsWith("cover B"))
            // An in-place rewrite (a new mtime) is a new entry too.
            assertTrue(cover.setLastModified(1_700_000_200_000L))
            assertFalse(load()!!.cached)
            // A decode failure caches nothing.
            val before = cache.size()
            assertNull(ArtworkBitmaps.loadValidated(cover.path, 32, 0, cache) { _, _ -> null })
            assertEquals(before, cache.size())
        } finally {
            ThemePalette.artworkRoots = saved
            base.deleteRecursively()
        }
    }

    @Test
    fun artworkLoadingRejectsPathsOutsideTheRoots() {
        val base = Files.createTempDirectory("artwork-roots").toFile()
        val saved = ThemePalette.artworkRoots
        try {
            val root = java.io.File(base, "cache/artwork-cache").apply { mkdirs() }
            val outside = java.io.File(base, "secret.png").apply { writeText("x") }
            val sibling = java.io.File(base, "cache/artwork-cache-evil/cover").apply { parentFile!!.mkdirs(); writeText("x") }
            ThemePalette.artworkRoots = { listOf(root) }
            val cache = BoundedLru<ArtworkBitmaps.Key, ArtworkBitmaps.Entry>(8, Long.MAX_VALUE) { 1L }
            for (path in listOf("", "   ", outside.path, sibling.path, java.io.File(root, "../../secret.png").path,
                root.path, "relative/cover", "/proc/self/environ", "a\u0000b")) {
                assertNull(path, ArtworkBitmaps.load(path, 64, 0, cache, 256))
            }
            // A valid path whose bytes don't decode (the JVM's stub decoder): nothing cached, no throw.
            val inside = java.io.File(root, "p/gen_1/cover").apply { parentFile!!.mkdirs(); writeText("not an image") }
            assertNull(ArtworkBitmaps.load(inside.path, 64, 0, cache, 256))
            assertEquals(0, cache.size())
        } finally {
            ThemePalette.artworkRoots = saved
            base.deleteRecursively()
        }
    }

    @Test
    fun boundedLruEvictsByCountAndWeightWithoutDroppingTheNewest() {
        val lru = BoundedLru<String, Long>(3, 100L) { it }
        lru.put("a", 10)
        lru.put("b", 10)
        lru.put("c", 10)
        assertEquals(10L, lru.get("a")) // a is now most recent
        lru.put("d", 10)
        assertNull(lru.get("b")) // least recently used goes first
        assertEquals(3, lru.size())
        assertEquals(30L, lru.totalWeight())
        // Weight: a 90-weight entry pushes out the oldest until the total fits.
        lru.put("e", 90)
        assertEquals(100L, lru.totalWeight())
        assertEquals(2, lru.size())
        // Re-putting a key replaces its weight.
        lru.put("e", 5)
        assertEquals(15L, lru.totalWeight())
        // A single entry over the bound is still kept (it is what's on screen).
        lru.put("huge", 500)
        assertEquals(500L, lru.get("huge"))
        assertEquals(1, lru.size())
    }

    @Test
    fun cropSampleSizeKeepsTheCropSharpAndBounded() {
        // Already small: no subsampling.
        assertEquals(1, ArtworkBitmaps.cropSampleSize(500, 500, 504, 1024))
        // 3000² for a 504px frame: 4 keeps 750 ≥ 504 (8 would give 375).
        assertEquals(4, ArtworkBitmaps.cropSampleSize(3000, 3000, 504, 1024))
        // For the backdrop's 64px square with a 256px cap.
        assertEquals(8, ArtworkBitmaps.cropSampleSize(1000, 1000, 64, 256))
        // Elongated: the cap on the larger axis wins.
        val s = ArtworkBitmaps.cropSampleSize(20_000, 600, 504, 1024)
        assertTrue((20_000L + s - 1) / s <= 1024)
        for ((w, h) in listOf(4097 to 4095, 1 to 1, 100_000 to 1, Int.MAX_VALUE to Int.MAX_VALUE)) {
            val k = ArtworkBitmaps.cropSampleSize(w, h, 1024, 1024)
            assertTrue("$w x $h", maxOf((w.toLong() + k - 1) / k, (h.toLong() + k - 1) / k) <= 1024)
            assertTrue("$w x $h", ThemePalette.isWithinPixelBudget(w, h, k, ArtworkBitmaps.MAX_INTERMEDIATE_PIXELS))
        }
        assertEquals(0, ArtworkBitmaps.cropSampleSize(0, 10, 64, 256))
        assertEquals(0, ArtworkBitmaps.cropSampleSize(10, 10, 0, 256))
        assertTrue(intArrayOf(50, 0, 100).contentEquals(ArtworkBitmaps.centerSquare(200, 100)))
        assertTrue(intArrayOf(0, 50, 100).contentEquals(ArtworkBitmaps.centerSquare(100, 200)))
    }

    // ---- M1.7: artwork frame --------------------------------------------------------------------------------

    @Test
    fun artworkFrameSpringIsCriticallyDampedAndClamped() {
        assertEquals(0f, ArtworkFrameSpec.springDamped(0f), 0f)
        assertEquals(1f, ArtworkFrameSpec.springDamped(1f), 0f)
        assertEquals(0f, ArtworkFrameSpec.springDamped(-0.5f), 0f)
        assertEquals(1f, ArtworkFrameSpec.springDamped(1.5f), 0f)
        assertEquals(0f, ArtworkFrameSpec.springDamped(Float.NaN), 0f)
        // 1 − e^(−3.45)·(1 + 3.45) at the midpoint.
        val k = 6.9 * 0.5
        assertEquals((1.0 - Math.exp(-k) * (1.0 + k)).toFloat(), ArtworkFrameSpec.springDamped(0.5f), 1e-6f)
        assertEquals(0.8587f, ArtworkFrameSpec.springDamped(0.5f), 1e-3f)
        // Monotonic, never overshooting, and nearly settled just before the end.
        var prev = 0f
        for (i in 1..1000) {
            val v = ArtworkFrameSpec.springDamped(i / 1000f)
            assertTrue(v >= prev)
            assertTrue(v <= 1f)
            prev = v
        }
        assertTrue(ArtworkFrameSpec.springDamped(0.999f) > 0.99f)
    }

    @Test
    fun artworkFrameVisualScaleDefaultsAndClamps() {
        assertEquals(1f, ArtworkFrameSpec.visualScale(1.0), 0f)
        assertEquals(1f, ArtworkFrameSpec.visualScale(0.0), 0f)
        assertEquals(1f, ArtworkFrameSpec.visualScale(-2.0), 0f)
        assertEquals(1f, ArtworkFrameSpec.visualScale(Double.NaN), 0f)
        assertEquals(48f / 306f, ArtworkFrameSpec.visualScale(48.0 / 306.0), 1e-6f)
        assertEquals(ArtworkFrameSpec.MIN_VISUAL_SCALE, ArtworkFrameSpec.visualScale(0.001), 0f)
        assertEquals(10f, ArtworkFrameSpec.visualScale(50.0), 0f)
        assertEquals(10f, ArtworkFrameSpec.visualScale(Double.POSITIVE_INFINITY), 0f)
    }

    @Test
    fun artworkFrameCornerMorphKeepsScreenRadiusLinearWithoutOvershoot() {
        // 306dp → 48dp cover: on-screen radius 28 → 12 while the scale goes 1 → 48/306.
        val fromS = 1f
        val toS = 48f / 306f
        for (p in floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
            val drawn = ArtworkFrameSpec.interpolatedCornerDp(28f, 12f, fromS, toS, p)
            val curScale = fromS + (toS - fromS) * p
            val screen = drawn * curScale
            assertEquals("p=$p", 28f + (12f - 28f) * p, screen, 0.01f)
            assertTrue("p=$p", screen <= 28f + 1e-4f)
        }
        // Densely: the on-screen radius never leaves [12, 28] and only falls.
        var prev = Float.MAX_VALUE
        for (i in 0..1000) {
            val p = i / 1000f
            val screen = ArtworkFrameSpec.interpolatedCornerDp(28f, 12f, fromS, toS, p) * (fromS + (toS - fromS) * p)
            assertTrue(screen in 12f - 1e-3f..28f + 1e-3f)
            assertTrue(screen <= prev + 1e-4f)
            prev = screen
        }
        // Settled: the layout radius is the visual one undone by the scale.
        assertEquals(12f / toS, ArtworkFrameSpec.interpolatedCornerDp(12f, 12f, toS, toS, 1f), 1e-3f)
        assertEquals(24f, ArtworkFrameSpec.interpolatedCornerDp(24f, 24f, 1f, 1f, 1f), 0f)
        // Progress clamps; NaN is the start.
        assertEquals(28f, ArtworkFrameSpec.interpolatedCornerDp(28f, 12f, 1f, toS, Float.NaN), 0f)
        assertEquals(28f, ArtworkFrameSpec.interpolatedCornerDp(28f, 12f, 1f, toS, -1f), 0f)
        assertEquals(12f / toS, ArtworkFrameSpec.interpolatedCornerDp(28f, 12f, 1f, toS, 2f), 1e-3f)
        // A degenerate scale stays bounded.
        assertEquals(ArtworkFrameSpec.MAX_SIZE_DP / 2f, ArtworkFrameSpec.interpolatedCornerDp(500f, 500f, 0f, 0f, 1f), 0f)
    }

    @Test
    fun animatorDurationScaleNormalizes() {
        assertEquals(1f, ThemePalette.normalizeDurationScale(1f), 0f)
        assertEquals(0f, ThemePalette.normalizeDurationScale(0f), 0f)
        assertEquals(0.5f, ThemePalette.normalizeDurationScale(0.5f), 0f)
        assertEquals(2f, ThemePalette.normalizeDurationScale(2f), 0f)
        assertEquals(10f, ThemePalette.normalizeDurationScale(20f), 0f)
        assertEquals(1f, ThemePalette.normalizeDurationScale(-1f), 0f)
        assertEquals(1f, ThemePalette.normalizeDurationScale(Float.NaN), 0f)
        assertEquals(1f, ThemePalette.normalizeDurationScale(Float.POSITIVE_INFINITY), 0f)
    }

    @Test
    fun artworkFrameMotionDurationIsInstantByDefaultAndCapped() {
        assertEquals(0L, ArtworkFrameSpec.motionDurationMs(0.0))
        assertEquals(0L, ArtworkFrameSpec.motionDurationMs(-340.0))
        assertEquals(0L, ArtworkFrameSpec.motionDurationMs(Double.NaN))
        assertEquals(340L, ArtworkFrameSpec.motionDurationMs(340.0))
        assertEquals(2000L, ArtworkFrameSpec.motionDurationMs(2000.0))
        assertEquals(2000L, ArtworkFrameSpec.motionDurationMs(10_000.0))
        assertEquals(2000L, ArtworkFrameSpec.motionDurationMs(Double.POSITIVE_INFINITY))
    }

    @Test
    fun artworkFramePaletteIsDeterministicAndCoversAllEight() {
        // Standard FNV-1a 32 vectors (ASCII: one UTF-16 unit per byte).
        assertEquals(0x811C9DC5.toInt(), ArtworkFrameSpec.fnv1a(""))
        assertEquals(0xE40C292C.toInt(), ArtworkFrameSpec.fnv1a("a"))
        assertEquals(0xBF9CF968.toInt(), ArtworkFrameSpec.fnv1a("foobar"))
        assertEquals(ArtworkFrameSpec.paletteIndex("album:42"), ArtworkFrameSpec.paletteIndex("album:42"))
        val seen = HashSet<Int>()
        for (i in 0 until 400) {
            val idx = ArtworkFrameSpec.paletteIndex("track-$i")
            assertTrue(idx in 0..7)
            seen += idx
        }
        assertEquals(8, seen.size)
        assertEquals(8, ArtworkFrameSpec.PALETTE_NAMES.size)
    }

    @Test
    fun artworkFrameFallbackPalettesAreTastefulAndLegible() {
        for (i in 0 until 8) {
            val light = ArtworkFrameSpec.fallbackColors(i, dark = false)
            val dark = ArtworkFrameSpec.fallbackColors(i, dark = true)
            assertEquals(5, light.size)
            for ((mode, colors) in listOf("light" to light, "dark" to dark)) {
                val glyph = colors[4]
                for (bg in colors.copyOfRange(0, 4)) {
                    val ratio = AlbumColorMath.contrastRatio(glyph, bg)
                    assertTrue("palette $i $mode glyph ${"%.2f".format(ratio)}", ratio >= 3.0)
                    // Low-to-mid saturation, never neon.
                    assertTrue(AlbumColorMath.toLch(bg).c <= 0.09)
                }
            }
            // Light renditions are airy, dark ones deep.
            assertTrue(AlbumColorMath.toLch(light[0]).l > 0.85)
            assertTrue(AlbumColorMath.toLch(dark[0]).l < 0.35)
            // Each palette keeps its own hue family.
            if (i > 0) assertNotEquals(ArtworkFrameSpec.fallbackColors(i - 1, false)[1], light[1])
        }
        // Out-of-range indexes wrap instead of throwing.
        assertTrue(ArtworkFrameSpec.fallbackColors(9, true).contentEquals(ArtworkFrameSpec.fallbackColors(1, true)))
        assertTrue(ArtworkFrameSpec.fallbackColors(-1, true).contentEquals(ArtworkFrameSpec.fallbackColors(7, true)))
    }

    @Test
    fun artworkFrameSizesGlowAndMonogram() {
        assertEquals(168f, ArtworkFrameSpec.sizeDp(0.0))
        assertEquals(168f, ArtworkFrameSpec.sizeDp(Double.NaN))
        assertEquals(56f, ArtworkFrameSpec.sizeDp(56.0))
        assertEquals(1024f, ArtworkFrameSpec.sizeDp(1e9))
        assertEquals(24f, ArtworkFrameSpec.cornerDp(-1.0))
        assertEquals(0f, ArtworkFrameSpec.cornerDp(0.0))
        assertEquals(12f, ArtworkFrameSpec.cornerDp(12.0))
        assertEquals(50f, ArtworkFrameSpec.cornerPx(72f, 100, 120))
        assertEquals(72f, ArtworkFrameSpec.cornerPx(72f, 504, 504))
        // Bucketed upward (nearby sizes share a decode), within 128..1024.
        assertEquals(512, ArtworkFrameSpec.decodeSidePx(504))
        assertEquals(1024, ArtworkFrameSpec.decodeSidePx(4000))
        assertEquals(128, ArtworkFrameSpec.decodeSidePx(0))
        assertEquals(0f, ArtworkFrameSpec.elevationDp(36, showGlow = false))
        assertEquals(18f, ArtworkFrameSpec.elevationDp(28, showGlow = true))
        assertEquals(18f, ArtworkFrameSpec.elevationDp(36, showGlow = true))
        assertEquals(10f, ArtworkFrameSpec.elevationDp(27, showGlow = true))
        assertEquals(10f, ArtworkFrameSpec.elevationDp(24, showGlow = true))
        assertEquals(0x22FFFFFF, ArtworkFrameSpec.hairline(dark = true))
        assertEquals(0x14000000, ArtworkFrameSpec.hairline(dark = false))
        assertEquals("", ArtworkFrameSpec.monogram("   "))
        assertEquals("A", ArtworkFrameSpec.monogram(" A "))
        assertEquals("春日", ArtworkFrameSpec.monogram("春日影"))
        assertEquals("\uD83C\uDFB5", ArtworkFrameSpec.monogram("\uD83C\uDFB5")) // a surrogate pair is one code point
        assertEquals("\uD83C\uDFB5x", ArtworkFrameSpec.monogram("\uD83C\uDFB5xyz"))
        assertTrue(ArtworkFrameSpec.isCjk("春".codePointAt(0)))
        assertTrue(ArtworkFrameSpec.isCjk("あ".codePointAt(0)))
        assertTrue(ArtworkFrameSpec.isCjk("한".codePointAt(0)))
        assertFalse(ArtworkFrameSpec.isCjk('A'.code))
        assertEquals(0.38f, ArtworkFrameSpec.monogramScale("A"))
        assertEquals(0.30f, ArtworkFrameSpec.monogramScale("AB"))
        assertEquals(0.38f, ArtworkFrameSpec.monogramScale("\uD83C\uDFB5"))
    }
}

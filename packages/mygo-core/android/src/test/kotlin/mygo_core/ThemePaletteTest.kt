package mygo_core

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import mygo_core.ui.AlbumColorMath
import mygo_core.ui.ColorHex
import mygo_core.ui.HapticBridge
import mygo_core.ui.LyricsController
import mygo_core.ui.PaletteCache
import mygo_core.ui.ThemePalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemePaletteTest {
    private val extremes = linkedMapOf(
        "brightYellow" to 0xFFFFEB3B.toInt(),
        "pureWhite" to 0xFFFFFFFF.toInt(),
        "pureBlack" to 0xFF000000.toInt(),
        "neonCyan" to 0xFF00FFFF.toInt(),
        "deepCrimson" to 0xFF8B0A1A.toInt(),
        "monochromeGray" to 0xFF808080.toInt(),
        "vividViolet" to 0xFF7C3AED.toInt(),
        "neonGreen" to 0xFF39FF14.toInt(),
        "pureBlue" to 0xFF0000FF.toInt(),
    )

    private fun solid(argb: Int, n: Int = 64 * 64) = IntArray(n) { argb }

    /** Every WCAG 2.1 invariant the palette promises, on the ints and on the emitted strings. */
    private fun assertInvariants(name: String, roles: AlbumColorMath.Roles) {
        fun check(label: String, fg: Int, bgs: List<Int>, min: Double) {
            for (bg in bgs) {
                val ratio = AlbumColorMath.contrastRatio(fg, bg)
                assertTrue(
                    "$name: $label ${ColorHex.rgb(fg)} on ${ColorHex.rgb(bg)} = ${"%.2f".format(ratio)} < $min",
                    ratio >= min,
                )
            }
        }
        val text = roles.textSurfaces
        check("onSurface", roles.onSurface, text, AlbumColorMath.TEXT_STRONG)
        check("onSurface(min)", roles.onSurface, text, AlbumColorMath.TEXT_MIN)
        check("onSurfaceVariant", roles.onSurfaceVariant, text, AlbumColorMath.TEXT_MIN)
        check("onPrimary", roles.onPrimary, listOf(roles.primary), AlbumColorMath.TEXT_MIN)
        check("onPrimaryContainer", roles.onPrimaryContainer, listOf(roles.primaryContainer), AlbumColorMath.TEXT_MIN)
        check("primary", roles.primary, listOf(roles.bgBottom) + roles.scrimComposites, AlbumColorMath.NON_TEXT_MIN)

        // The strings the UI receives say the same colors.
        val p = roles.toAlbumPalette()
        assertEquals(roles.onSurface, ColorHex.parse(p.onSurface))
        assertEquals(roles.bgTop, ColorHex.parse(p.bgTop))
        assertEquals(roles.scrim, ColorHex.parse(p.scrim))
        assertTrue("$name scrim is #rrggbbaa at 80%: ${p.scrim}", p.scrim.length == 9 && p.scrim.endsWith("cc"))
        for (s in listOf(p.bgTop, p.bgBottom, p.surfaceContainer, p.primary, p.onPrimary, p.primaryContainer,
            p.onPrimaryContainer, p.onSurface, p.onSurfaceVariant, p.trackInactive)) {
            assertTrue("$name: $s", Regex("^#[0-9a-f]{6}$").matches(s))
        }
    }

    @Test
    fun contrastInvariantsHoldForExtremeArtworkInBothModes() {
        for ((name, color) in extremes) {
            for (dark in listOf(true, false)) {
                val roles = AlbumColorMath.fromPixels(solid(color), dark)
                assertTrue(roles.hasColor)
                assertInvariants("$name/${if (dark) "dark" else "light"}", roles)
            }
        }
    }

    @Test
    fun contrastInvariantsHoldAcrossTheHueWheel() {
        for (h in 0 until 360 step 15) {
            for (c in listOf(0.05, 0.12, 0.25)) {
                for (l in listOf(0.3, 0.6, 0.9)) {
                    val seed = AlbumColorMath.Seed(l, c, h.toDouble(), monochrome = false)
                    for (dark in listOf(true, false)) assertInvariants("h=$h c=$c l=$l dark=$dark", AlbumColorMath.synthesize(seed, dark))
                }
            }
        }
    }

    @Test
    fun modesHaveTheirTonalBackgrounds() {
        val violet = AlbumColorMath.fromPixels(solid(0xFF7C3AED.toInt()), dark = true)
        val top = AlbumColorMath.toLch(violet.bgTop)
        val bottom = AlbumColorMath.toLch(violet.bgBottom)
        assertTrue("dark bgTop L ${top.l}", top.l in 0.27..0.31)
        assertTrue("dark bgBottom L ${bottom.l}", bottom.l in 0.12..0.17)
        val light = AlbumColorMath.fromPixels(solid(0xFF7C3AED.toInt()), dark = false)
        assertTrue(AlbumColorMath.toLch(light.bgTop).l in 0.86..0.90)
        assertTrue(AlbumColorMath.toLch(light.bgBottom).l in 0.94..0.98)
        // The tonal backgrounds keep the artwork's hue family.
        assertTrue(AlbumColorMath.hueDistance(top.h, AlbumColorMath.toLch(0xFF7C3AED.toInt()).h) < 20.0)
    }

    @Test
    fun ambientWashHasDepthAndATastefulDarkAccent() {
        for (h in 0 until 360 step 15) {
            val seed = AlbumColorMath.Seed(0.62, 0.2, h.toDouble(), monochrome = false)
            val dark = AlbumColorMath.synthesize(seed, dark = true)
            val light = AlbumColorMath.synthesize(seed, dark = false)
            val dTop = AlbumColorMath.toLch(dark.bgTop)
            val dBottom = AlbumColorMath.toLch(dark.bgBottom)
            val lTop = AlbumColorMath.toLch(light.bgTop)
            val lBottom = AlbumColorMath.toLch(light.bgBottom)
            // A real top → bottom gradient in both modes, not a flat field.
            assertTrue("h=$h dark ΔL ${dTop.l - dBottom.l}", dTop.l - dBottom.l >= 0.12)
            assertTrue("h=$h light ΔL ${lBottom.l - lTop.l}", lBottom.l - lTop.l >= 0.06)
            // The light wash reads as the album's color, never gray (and never loud).
            assertTrue("h=$h light bgTop C ${lTop.c}", lTop.c in 0.035..0.075)
            // Dark mode's wash is a touch richer (un-muddied: chroma up to 0.105), still far from loud.
            assertTrue("h=$h dark bgTop C ${dTop.c}", dTop.c in 0.04..0.11)
            // Dark mode's primary stays tasteful (no bubblegum), light mode's rich.
            assertTrue("h=$h dark primary C ${AlbumColorMath.toLch(dark.primary).c}", AlbumColorMath.toLch(dark.primary).c <= 0.125)
            assertTrue("h=$h light primary C ${AlbumColorMath.toLch(light.primary).c}", AlbumColorMath.toLch(light.primary).c <= 0.165)
        }
        // The pink that used to turn bubblegum (#dc94ab-like) in dark mode.
        val pink = AlbumColorMath.fromPixels(solid(0xFFFF4F9A.toInt()), dark = true)
        assertTrue(AlbumColorMath.toLch(pink.primary).c <= 0.125)
        assertInvariants("pink/dark", pink)
    }

    @Test
    fun earlyDynamicColorsOnlyBeforeTheFirstThemeChange() {
        assertTrue(ThemePalette.shouldApplyEarlyDynamicColors(themeVersion = 0, dynamicColorAvailable = true))
        assertFalse(ThemePalette.shouldApplyEarlyDynamicColors(themeVersion = 0, dynamicColorAvailable = false))
        assertFalse(ThemePalette.shouldApplyEarlyDynamicColors(themeVersion = 1, dynamicColorAvailable = true))
        assertFalse(ThemePalette.shouldApplyEarlyDynamicColors(themeVersion = 7, dynamicColorAvailable = false))
        // Headless (no Asuka host): no themed Context, never a throw.
        assertNull(ThemePalette.themedContext())
    }

    @Test
    fun seedPrefersTheExpressiveColorOverNeutrals() {
        // 70% white, 25% near-black, 5% crimson: crimson still seeds the palette.
        val pixels = IntArray(1000) { i ->
            when {
                i < 700 -> 0xFFFAFAFA.toInt()
                i < 950 -> 0xFF0A0A0A.toInt()
                else -> 0xFFC8102E.toInt()
            }
        }
        val seed = AlbumColorMath.extractSeed(pixels)!!
        assertFalse(seed.monochrome)
        assertTrue(AlbumColorMath.hueDistance(seed.h, AlbumColorMath.toLch(0xFFC8102E.toInt()).h) < 10.0)

        val gray = AlbumColorMath.extractSeed(solid(0xFF808080.toInt()))!!
        assertTrue(gray.monochrome)
        assertTrue(gray.c <= 0.02)

        assertNull(AlbumColorMath.extractSeed(IntArray(16) { 0x00FF0000 }))
        assertNull(AlbumColorMath.extractSeed(IntArray(0)))
    }

    @Test
    fun neutralFallbackHasNoColorAndKeepsContrast() {
        for (dark in listOf(true, false)) {
            val n = AlbumColorMath.neutral(dark)
            assertFalse(n.hasColor)
            assertInvariants("neutral dark=$dark", n)
            assertTrue(AlbumColorMath.toLch(n.bgTop).c < 0.01)
        }
        // Transparent artwork: the neutral fallback too.
        assertFalse(AlbumColorMath.fromPixels(IntArray(64) { 0 }, dark = true).hasColor)
    }

    @Test
    fun extractAlbumPaletteFallsBackForBadPaths() = runBlocking {
        val dir = Files.createTempDirectory("palette").toFile()
        val saved = ThemePalette.artworkRoots
        ThemePalette.artworkRoots = { listOf(dir) }
        try {
            assertFalse(ThemePalette.extractAlbumPalette("", true).hasColor)
            assertFalse(ThemePalette.extractAlbumPalette("   ", false).hasColor)
            assertFalse(ThemePalette.extractAlbumPalette("/definitely/not/here.jpg", true).hasColor)
            assertFalse(ThemePalette.extractAlbumPalette(dir.path, true).hasColor)
            val empty = java.io.File(dir, "empty.jpg").apply { createNewFile() }
            assertFalse(ThemePalette.extractAlbumPalette(empty.path, true).hasColor)
            // Not an image (and on the JVM nothing decodes): neutral, never a throw.
            val junk = java.io.File(dir, "junk.jpg").apply { writeText("not an image") }
            assertNotNull(ThemePalette.validArtwork(junk.path, listOf(dir)))
            val p = ThemePalette.extractAlbumPalette(junk.path, false)
            assertFalse(p.hasColor)
            assertEquals(AlbumColorMath.neutral(false).toAlbumPalette(), p)
        } finally {
            ThemePalette.artworkRoots = saved
            dir.deleteRecursively()
        }
    }

    @Test
    fun artworkMustBeCanonicallyInsideAnAllowedRoot() {
        val base = Files.createTempDirectory("palette-roots").toFile()
        try {
            val root = java.io.File(base, "cache/artwork-cache").apply { mkdirs() }
            val inside = java.io.File(root, "p/gen_1/cover").apply { parentFile!!.mkdirs(); writeText("x") }
            val outside = java.io.File(base, "secret.png").apply { writeText("x") }
            val sibling = java.io.File(base, "cache/artwork-cache-evil/cover").apply { parentFile!!.mkdirs(); writeText("x") }
            val roots = listOf(root)

            assertEquals(inside.canonicalFile, ThemePalette.validArtwork(inside.path, roots))
            assertNull(ThemePalette.validArtwork(outside.path, roots))
            // A prefix that isn't a directory boundary, `..` out, the root itself: all rejected.
            assertNull(ThemePalette.validArtwork(sibling.path, roots))
            assertNull(ThemePalette.validArtwork(java.io.File(root, "../../secret.png").path, roots))
            assertNull(ThemePalette.validArtwork(root.path, roots))
            assertNull(ThemePalette.validArtwork(inside.path, emptyList()))
            // A symlink inside the root that points out of it.
            val link = java.io.File(root, "link.png")
            try {
                Files.createSymbolicLink(link.toPath(), outside.toPath())
                assertNull(ThemePalette.validArtwork(link.path, roots))
            } catch (_: UnsupportedOperationException) {
            } catch (_: java.io.IOException) {
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun offlineCoversAreArtworkRootsButOfflineLyricsAreNot() {
        val base = Files.createTempDirectory("palette-offline").toFile()
        val savedCache = mygo_core.runtime.BridgeCoordinator.testCacheDir
        val savedFiles = mygo_core.runtime.BridgeCoordinator.testFilesDir
        try {
            mygo_core.runtime.BridgeCoordinator.testCacheDir = java.io.File(base, "cache")
            mygo_core.runtime.BridgeCoordinator.testFilesDir = java.io.File(base, "files")
            val artDir = mygo_core.runtime.TrackDownloader.offlineArtworkDir().apply { mkdirs() }
            val lyricsDir = mygo_core.runtime.TrackDownloader.offlineLyricsDir().apply { mkdirs() }
            val roots = mygo_core.runtime.BridgeCoordinator.artworkRoots()
            assertTrue(roots.any { it.canonicalFile == artDir.canonicalFile })
            assertFalse(roots.any { it.canonicalFile == lyricsDir.canonicalFile })
            assertFalse(roots.any { it.canonicalFile == lyricsDir.parentFile!!.canonicalFile })

            val cover = java.io.File(artDir, "0f8fad5b-d9cb-469f-a165-70867728950e.art").apply { writeText("x") }
            val lyrics = java.io.File(lyricsDir, "0f8fad5b-d9cb-469f-a165-70867728950e.lyrics.json")
                .apply { writeText("{\"lines\":[]}") }
            assertEquals(cover.canonicalFile, ThemePalette.validArtwork(cover.path, roots))
            assertNull(ThemePalette.validArtwork(lyrics.path, roots))
            // Not even through `..` from the artwork directory.
            assertNull(ThemePalette.validArtwork(java.io.File(artDir, "../lyrics/${lyrics.name}").path, roots))
        } finally {
            mygo_core.runtime.BridgeCoordinator.testCacheDir = savedCache
            mygo_core.runtime.BridgeCoordinator.testFilesDir = savedFiles
            base.deleteRecursively()
        }
    }

    @Test
    fun sampleSizeShrinksTheLargerAxis() {
        assertEquals(1, ThemePalette.computeSampleSize(100, 100, 128))
        assertEquals(1, ThemePalette.computeSampleSize(128, 40, 128))
        assertEquals(2, ThemePalette.computeSampleSize(129, 10, 128))
        assertEquals(4, ThemePalette.computeSampleSize(500, 500, 128))
        assertEquals(8, ThemePalette.computeSampleSize(1000, 1000, 128))
        // Elongated: the larger axis decides (the old loop stopped on the smaller one).
        assertEquals(128, ThemePalette.computeSampleSize(10_000, 40, 128))
        assertEquals(128, ThemePalette.computeSampleSize(40, 10_000, 128))
        assertEquals(1 shl 24, ThemePalette.computeSampleSize(Int.MAX_VALUE, 1, 128))
        assertEquals(0, ThemePalette.computeSampleSize(0, 100, 128))
        assertEquals(0, ThemePalette.computeSampleSize(100, -1, 128))
        for ((w, h) in listOf(10_000 to 40, 40 to 10_000, 3000 to 3000, 4097 to 4095, 1 to 1, Int.MAX_VALUE to Int.MAX_VALUE)) {
            val s = ThemePalette.computeSampleSize(w, h, ThemePalette.SAMPLE_MAX_DIM_PX)
            val dw = (w.toLong() + s - 1) / s
            val dh = (h.toLong() + s - 1) / s
            assertTrue("$w x $h at $s", maxOf(dw, dh) <= ThemePalette.SAMPLE_MAX_DIM_PX)
            assertTrue("$w x $h at $s", ThemePalette.isWithinPixelBudget(w, h, s, ThemePalette.MAX_DECODED_PIXELS))
        }
    }

    @Test
    fun pixelBudgetUsesLongArithmetic() {
        assertTrue(ThemePalette.isWithinPixelBudget(256, 256, 1, 65_536L))
        assertFalse(ThemePalette.isWithinPixelBudget(257, 256, 1, 65_536L))
        assertTrue(ThemePalette.isWithinPixelBudget(512, 512, 2, 65_536L))
        // 10000×40 without subsampling is 400k pixels; and Int overflow never passes.
        assertFalse(ThemePalette.isWithinPixelBudget(10_000, 40, 1, 65_536L))
        assertFalse(ThemePalette.isWithinPixelBudget(Int.MAX_VALUE, Int.MAX_VALUE, 1, 65_536L))
        assertFalse(ThemePalette.isWithinPixelBudget(0, 10, 1, 65_536L))
        assertFalse(ThemePalette.isWithinPixelBudget(10, 10, 0, 65_536L))
    }

    @Test
    fun lyricRowsStayLegibleOnEveryPaletteSurface() {
        val palettes = ArrayList<Pair<String, AlbumColorMath.Roles>>()
        for (dark in listOf(true, false)) {
            palettes += "neutral dark=$dark" to AlbumColorMath.neutral(dark)
            for ((name, argb) in extremes) palettes += "$name dark=$dark" to AlbumColorMath.fromPixels(solid(argb), dark)
            for (h in 0 until 360 step 15) {
                palettes += "hue$h dark=$dark" to AlbumColorMath.synthesize(AlbumColorMath.Seed(0.62, 0.2, h.toDouble(), false), dark)
            }
        }
        // Depth of field (Apple Music style, by design): the lines you read
        // meet WCAG text contrast (the active line 7:1, unsynced 4.5:1); the
        // receding lines are deliberately softer, with floors so they never
        // wash out (or drift lower unnoticed).
        val floors = linkedMapOf(
            "active" to (LyricsController.ALPHA_ACTIVE to AlbumColorMath.TEXT_STRONG),
            "unsynced" to (LyricsController.ALPHA_UNSYNCED to AlbumColorMath.TEXT_MIN),
            "spotifyUpcoming1" to (LyricsController.SPOTIFY_ALPHA_UPCOMING_1 to 2.75),
            "spotifyUpcoming2" to (LyricsController.SPOTIFY_ALPHA_UPCOMING_2 to 2.75),
            "spotifyUpcoming3" to (LyricsController.SPOTIFY_ALPHA_UPCOMING_3 to 2.75),
            "spotifyPast1" to (LyricsController.SPOTIFY_ALPHA_PAST_1 to 1.95),
            "spotifyPast2" to (LyricsController.SPOTIFY_ALPHA_PAST_2 to 1.95),
            "spotifyPast3" to (LyricsController.SPOTIFY_ALPHA_PAST_3 to 1.95),
            "spotifyCreditInactive" to (LyricsController.SPOTIFY_ALPHA_CREDIT_INACTIVE to 1.95),
            "appleUpcoming1" to (LyricsController.APPLE_ALPHA_UPCOMING_1 to 2.75),
            "appleUpcoming2" to (LyricsController.APPLE_ALPHA_UPCOMING_2 to 2.75),
            "appleUpcoming3" to (LyricsController.APPLE_ALPHA_UPCOMING_3 to 2.75),
            // 0.34 past lines read 1.99:1 at the single worst case (the light scrim over pure
            // black, #bebebe): the receded tier's floor is 1.95.
            "applePast1" to (LyricsController.APPLE_ALPHA_PAST_1 to 1.95),
            "applePast2" to (LyricsController.APPLE_ALPHA_PAST_2 to 1.95),
            "applePast3" to (LyricsController.APPLE_ALPHA_PAST_3 to 1.95),
            "appleCreditInactive" to (LyricsController.APPLE_ALPHA_CREDIT_INACTIVE to 1.95),
            // An active credit line is compact metadata, still clearly above the receded tiers.
            "creditActive" to (LyricsController.ALPHA_CREDIT_ACTIVE to 3.0),
        )
        for ((name, roles) in palettes) {
            // Lyrics sit on the Now Playing backdrop (bgTop → bgBottom) or its scrim.
            val lyricSurfaces = listOf(roles.bgTop, roles.bgBottom) + roles.scrimComposites
            for ((tier, spec) in floors) {
                val (alpha, min) = spec
                for (bg in lyricSurfaces) {
                    val shown = AlbumColorMath.compositeOver(roles.onSurface, alpha.toDouble(), bg)
                    val ratio = AlbumColorMath.contrastRatio(shown, bg)
                    assertTrue(
                        "$name: $tier lyric (${ColorHex.rgb(roles.onSurface)} at $alpha) on ${ColorHex.rgb(bg)} = " +
                            "${"%.2f".format(ratio)} < $min",
                        ratio >= min,
                    )
                }
            }
        }
        // The hierarchy stays unmistakable: active > each tier, tiers never louder
        // with distance, upcoming clearly above past at the same tier (credits no
        // louder than the faintest past tier).
        val styles = listOf(
            Triple(
                floatArrayOf(LyricsController.SPOTIFY_ALPHA_UPCOMING_1, LyricsController.SPOTIFY_ALPHA_UPCOMING_2, LyricsController.SPOTIFY_ALPHA_UPCOMING_3),
                floatArrayOf(LyricsController.SPOTIFY_ALPHA_PAST_1, LyricsController.SPOTIFY_ALPHA_PAST_2, LyricsController.SPOTIFY_ALPHA_PAST_3),
                LyricsController.SPOTIFY_ALPHA_CREDIT_INACTIVE,
            ),
            Triple(
                floatArrayOf(LyricsController.APPLE_ALPHA_UPCOMING_1, LyricsController.APPLE_ALPHA_UPCOMING_2, LyricsController.APPLE_ALPHA_UPCOMING_3),
                floatArrayOf(LyricsController.APPLE_ALPHA_PAST_1, LyricsController.APPLE_ALPHA_PAST_2, LyricsController.APPLE_ALPHA_PAST_3),
                LyricsController.APPLE_ALPHA_CREDIT_INACTIVE,
            ),
        )
        for ((upcoming, past, credit) in styles) {
            assertTrue(LyricsController.ALPHA_ACTIVE > upcoming[0])
            for (t in 0 until 3) {
                assertTrue(upcoming[t] - past[t] >= 0.15f - 1e-6f)
                if (t > 0) {
                    assertTrue(upcoming[t] <= upcoming[t - 1])
                    assertTrue(past[t] <= past[t - 1])
                }
            }
            assertTrue(credit <= past.min())
        }
    }

    @Test
    fun paletteCacheEvictsLeastRecentlyUsed() {
        val cache = PaletteCache(2)
        val a = PaletteCache.Key("/a", 1, true)
        val b = PaletteCache.Key("/b", 1, true)
        val c = PaletteCache.Key("/c", 1, true)
        cache.put(a, AlbumPalette(bgTop = "#000001"))
        cache.put(b, AlbumPalette(bgTop = "#000002"))
        assertNotNull(cache.get(a)) // a is now most recent
        cache.put(c, AlbumPalette(bgTop = "#000003"))
        assertNull(cache.get(b))
        assertNotNull(cache.get(a))
        assertNotNull(cache.get(c))
        assertEquals(2, cache.size())
        // Dark and light, or a newer mtime, are separate entries.
        assertNull(cache.get(PaletteCache.Key("/a", 1, false)))
        assertNull(cache.get(PaletteCache.Key("/a", 2, true)))
    }

    @Test
    fun hexRoundTrips() {
        assertEquals("#7c3aed", ColorHex.rgb(0xFF7C3AED.toInt()))
        assertEquals("#000000", ColorHex.rgb(0xFF000000.toInt()))
        assertEquals("#7c3aedcc", ColorHex.rgba(0xCC7C3AED.toInt()))
        assertEquals(0xFF7C3AED.toInt(), ColorHex.parse("#7c3aed"))
        assertEquals(0xFF7C3AED.toInt(), ColorHex.parse("7C3AED"))
        assertEquals(0xCC7C3AED.toInt(), ColorHex.parse("#7c3aedcc"))
        assertEquals(0xFFFFAA00.toInt(), ColorHex.parse("#fa0"))
        assertNull(ColorHex.parse(""))
        assertNull(ColorHex.parse(null))
        assertNull(ColorHex.parse("#12345"))
        assertNull(ColorHex.parse("#zzzzzz"))
    }

    @Test
    fun hapticConstantsAreApiTiered() {
        data class Row(val kind: String, val expected: Map<Int, Int>)
        val rows = listOf(
            Row("confirm", mapOf(24 to 1, 29 to 1, 30 to 16, 33 to 16, 34 to 16, 36 to 16)),
            Row("reject", mapOf(24 to 0, 29 to 0, 30 to 17, 33 to 17, 34 to 17, 36 to 17)),
            Row("thresholdActivate", mapOf(24 to 6, 29 to 6, 30 to 6, 33 to 6, 34 to 23, 36 to 23)),
            Row("thresholdDeactivate", mapOf(24 to 4, 29 to 4, 30 to 4, 33 to 4, 34 to 24, 36 to 24)),
            Row("tick", mapOf(24 to 4, 29 to 4, 30 to 4, 33 to 4, 34 to 26, 36 to 26)),
            Row("frequentTick", mapOf(24 to 4, 29 to 4, 30 to 4, 33 to 4, 34 to 27, 36 to 27)),
        )
        for (row in rows) {
            for ((sdk, constant) in row.expected) {
                assertEquals("${row.kind} on API $sdk", constant, HapticBridge.resolveHapticConstant(row.kind, sdk))
            }
        }
        for (sdk in listOf(24, 29, 30, 33, 34, 36)) {
            assertEquals(-1, HapticBridge.resolveHapticConstant("buzz", sdk))
            assertEquals(-1, HapticBridge.resolveHapticConstant("", sdk))
        }
        // A null view is a no-op, never a crash.
        HapticBridge.trigger(null, "confirm")
    }
}

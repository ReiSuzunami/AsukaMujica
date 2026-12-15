package mygo_core

import mygo_core.ui.AlbumColorMath
import mygo_core.ui.LyricsSelection
import mygo_core.ui.LyricsShareLayout as L
import mygo_core.ui.LyricsShareQr as Q
import mygo_core.ui.LyricsShareQrMarks as Marks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsShareLayoutTest {
    @Test
    fun cardIsFourByFiveAtAFixedDensity() {
        assertEquals(4f / 5f, L.WIDTH.toFloat() / L.HEIGHT, 1e-6f)
        assertEquals(360f, L.WIDTH / L.DENSITY, 1e-6f)
        assertTrue(L.blockBottom(true) - L.blockTop > 560f)
        assertTrue("lines stand further apart than a line and its translation", L.MAIN_MIN_PX * L.LINE_GAP_RATIO > 2.5f * L.translationGap(L.MAIN_MIN_PX))
        assertTrue(L.blockBottom(false) > L.blockBottom(true))
    }

    @Test
    fun wordmarkWordsShareTopAndBaselineCenteredOnTheIcon() {
        val asukaCap = L.WORDMARK_PX * L.MINCHO_CAP
        assertEquals("the words' capitals are one height", asukaCap, L.WORDMARK_MUJICA_PX * L.BLACKLETTER_CAP, 0.01f)
        val iconMiddle = L.HEIGHT - L.PAD - L.ICON / 2f
        assertEquals(iconMiddle, L.wordmarkBaseline() - asukaCap / 2f, 0.01f)
        assertTrue("the icon stays smaller than the cover and the code", L.ICON < L.COVER / 2f)
    }

    @Test
    fun sizeStepsShrinkToTheFloor() {
        val steps = L.sizeSteps()
        assertEquals(L.MAIN_MAX_PX, steps.first(), 0f)
        assertEquals(L.MAIN_MIN_PX, steps.last(), 0f)
        for (i in 1 until steps.size) assertTrue(steps[i] < steps[i - 1])
    }

    @Test
    fun fitSizeTakesTheLargestThatFits() {
        // A block twice its size tall: fits 120 at 60 or below.
        val size = L.fitSize(120f) { it * 2f }
        assertTrue(size * 2f <= 120f)
        assertTrue(L.sizeSteps().filter { it > size }.all { it * 2f > 120f })
        assertEquals(L.MAIN_MAX_PX, L.fitSize(10_000f) { it }, 0f)
        assertEquals("too long at any size: the floor", L.MAIN_MIN_PX, L.fitSize(10f) { 1000f }, 0f)
    }

    @Test
    fun cardGrowsWithItsLyricsInsteadOfCuttingThem() {
        assertEquals(0f, L.stackHeight(emptyList(), 10f), 0f)
        assertEquals(320f, L.stackHeight(listOf(100f, 100f, 100f), 10f), 0f)
        for (qr in listOf(true, false)) {
            val room = L.blockBottom(qr) - L.blockTop
            assertEquals(L.HEIGHT, L.cardHeight(0f, qr))
            assertEquals(L.HEIGHT, L.cardHeight(room, qr))
            for (block in listOf(room + 0.4f, room + 1f, 2000f, 9000f)) {
                val h = L.cardHeight(block, qr)
                val grown = L.blockBottom(qr, h) - L.blockTop
                assertTrue("the whole block fits, with no slack", grown >= block - 0.01f && grown < block + 1f)
            }
        }
    }

    @Test
    fun paletteTextFallsBackWhenItWouldNotRead() {
        val top = 0xFF2B2930.toInt()
        val bottom = 0xFF141218.toInt()
        val light = 0xFFE6E0E9.toInt()
        assertEquals(light, L.readableOn(light, top, bottom, 7.0))
        // Light mode's dark onSurface over a dark card (no palette): white instead.
        assertEquals(L.WHITE, L.readableOn(0xFF1D1B20.toInt(), top, bottom, 7.0))
        // Over a pale card: black.
        assertEquals(L.BLACK, L.readableOn(0xFFEEEEEE.toInt(), 0xFFFFF8F0.toInt(), 0xFFF0E8E0.toInt(), 4.5))
    }

    @Test
    fun staleKeepsTheNewestCardsOnly() {
        val names = listOf("card-1700000000001-1.png", "card-1700000000003-3.png", "card-1700000000002-2.png", "card-1700000000004-4.png", "other.png")
        assertEquals(listOf("card-1700000000001-1.png"), L.stale(names, 3))
        assertTrue(L.stale(names.take(2), 3).isEmpty())
    }

    @Test
    fun translationGapScalesWithinBoundsAndQuieterKeepsTheHue() {
        assertEquals(16f, L.translationGap(L.MAIN_MAX_PX), 0f)
        assertEquals(10f, L.translationGap(44f), 0f)
        assertTrue(L.TRANSLATION_WEIGHT in 500..700 && L.TRANSLATION_RATIO < 0.8f)
        assertEquals(0xC2FFFFFF.toInt(), L.quieter(0xFFFFFFFF.toInt()))
        assertEquals(0xC2111111.toInt(), L.quieter(0xFF111111.toInt()))
    }

    @Test
    fun qrCodeFitsItsSquareWithLargeModules() {
        assertTrue(L.qrValid(25, 625))
        assertFalse(L.qrValid(25, 624))
        assertFalse(L.qrValid(0, 0))
        // Never bigger than the cover; usual titles (29..33 a side) keep >= 6px modules, long ones (41) 5px.
        for (size in 21..177 step 4) assertTrue("size=$size", Q.side(size) <= L.COVER)
        for ((size, min) in listOf(21 to 7, 29 to 7, 33 to 6, 37 to 5, 41 to 5)) {
            assertTrue("size=$size px=${Q.modulePx(size)}", Q.modulePx(size) >= min)
        }
        // Too dense to scan (a very long title and artist): the card goes without a code.
        assertTrue(L.qrValid(49, 49 * 49))
        assertFalse(L.qrValid(53, 53 * 53))
        // Usual codes read as the cover's counterpart: within 10px of its size.
        for (size in listOf(29, 33)) assertTrue("size=$size", L.COVER - Q.side(size) <= 10f)
        assertEquals("the card's header and footer match", L.HEIGHT.toFloat(), L.blockTop + L.blockBottom(true), 0.01f)
        assertTrue(L.inFinder(0, 0, 25) && L.inFinder(6, 24, 25) && L.inFinder(24, 6, 25))
        assertFalse(L.inFinder(7, 7, 25) || L.inFinder(24, 24, 25) || L.inFinder(12, 12, 25))
        assertEquals(22, Marks.alignment(29))
        assertNull(Marks.alignment(21))
        assertTrue(Marks.inPattern(22, 22, 29) && Marks.inPattern(20, 24, 29) && !Marks.inPattern(19, 22, 29))
    }

    @Test
    fun qrGradientSweepsTheAlbumHueAndHoldsContrast() {
        val palettes = listOf(
            0xFFC9DAE6.toInt() to 0xFFE6EEF6.toInt(), // pale blue
            0xFFDCCFEA.toInt() to 0xFFF2EAF8.toInt(), // pale lavender
            0xFF2B3B47.toInt() to 0xFF101A22.toInt(), // deep blue
            0xFF4A3A5E.toInt() to 0xFF1E1528.toInt(), // deep plum
            0xFF5A1E1E.toInt() to 0xFF2A0E0E.toInt(), // deep red
        )
        for ((top, bottom) in palettes) {
            val dark = AlbumColorMath.relativeLuminance(bottom) < 0.2
            val seed = AlbumColorMath.Seed(0.6, 0.12, AlbumColorMath.toLch(top).h, monochrome = false)
            val st = Q.style(seed, dark, listOf(top, bottom))
            assertEquals(Q.SWEEP.size, st.stops.size)
            for ((k, stop) in st.stops.withIndex()) {
                for (g in listOf(top, bottom)) {
                    assertTrue("top=${Integer.toHexString(top)}", AlbumColorMath.contrastRatio(stop, g) >= Q.CONTRAST)
                    // Light card: darker ink; dark card: lighter ink (an inverted code).
                    assertEquals(dark, AlbumColorMath.relativeLuminance(stop) > AlbumColorMath.relativeLuminance(g))
                }
                // Each stop keeps its swept hue around the album's (not a fixed palette).
                val lch = AlbumColorMath.toLch(stop)
                if (lch.c > 0.04) assertTrue(AlbumColorMath.hueDistance(lch.h, (seed.h + Q.SWEEP[k] + 360) % 360) < 20.0)
            }
        }
        // A different album gives a different gradient.
        val blue = Q.style(AlbumColorMath.Seed(0.6, 0.12, 250.0, false), false, listOf(0xFFF0F0F0.toInt()))
        val red = Q.style(AlbumColorMath.Seed(0.6, 0.12, 25.0, false), false, listOf(0xFFF0F0F0.toInt()))
        assertTrue(blue.stops.toList() != red.stops.toList())
        // A gray album stays near-neutral.
        for (stop in Q.style(AlbumColorMath.Seed(0.5, 0.01, 0.0, true), false, listOf(0xFFF0F0F0.toInt())).stops) {
            assertTrue(AlbumColorMath.toLch(stop).c < 0.04)
        }
        // Grounds come from the card's own pixels under the code: its darkest and lightest.
        val px = intArrayOf(0xFF101010.toInt(), 0xFF545454.toInt(), 0xFF303030.toInt(), 0xFF202020.toInt())
        assertEquals(listOf(0xFF101010.toInt(), 0xFF545454.toInt()), Q.extremes(px, 2, 0, 0, 2, 2, step = 1))
    }

    @Test
    fun selectionIdsAndSelectableLines() {
        assertEquals(setOf("0-100", "3-900"), LyricsSelection.parseIds("0-100\n\n 3-900 \n"))
        assertTrue(LyricsSelection.parseIds("").isEmpty())
        assertTrue(LyricsSelection.selectable("你好"))
        assertFalse(LyricsSelection.selectable("  "))
        assertFalse(LyricsSelection.selectable(""))
    }

    @Test
    fun neighborRowsShareAWashOnlyWherePickedTextsMeet() {
        val a = LyricsSelection.parts("a", true)
        val b = LyricsSelection.parts("b", false)
        assertTrue(LyricsSelection.joined(a, b, setOf("a#tr", "b")))
        assertFalse("a's translation stands between", LyricsSelection.joined(a, b, setOf("a", "b")))
        assertFalse(LyricsSelection.joined(a, b, setOf("a", "a#tr")))
        assertTrue(LyricsSelection.joined(b, a, setOf("a", "b")))
        assertFalse("a blank row between", LyricsSelection.joined(a, emptyList(), setOf("a", "a#tr")))
    }

    @Test
    fun aClickTogglesALineWithItsTranslation() {
        assertEquals(listOf("a", "a#tr"), LyricsSelection.pairToggles("a", true, emptySet()))
        assertEquals("the missing one only", listOf("a#tr"), LyricsSelection.pairToggles("a", true, setOf("a", "b")))
        assertEquals("both picked: both go", listOf("a", "a#tr"), LyricsSelection.pairToggles("a", true, setOf("a", "a#tr")))
        assertEquals(listOf("a"), LyricsSelection.pairToggles("a", false, setOf("a")))
    }
}

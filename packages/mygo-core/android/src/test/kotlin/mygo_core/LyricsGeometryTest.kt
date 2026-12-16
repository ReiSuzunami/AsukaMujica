package mygo_core

import mygo_core.ui.LyricsController
import mygo_core.ui.LyricsGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsGeometryTest {
    @Test
    fun withoutAFocusItIsThePortraitPage() {
        val g = LyricsGeometry.of(0f, 1f)
        assertEquals(LyricsGeometry.PORTRAIT, g)
        for (h in intArrayOf(300, 900, 2000)) {
            assertEquals(LyricsController.focusOffset(h), g.focusOffset(h))
            assertEquals(LyricsController.leadingSpace(h, 0), g.leadingSpace(h, 0))
            assertEquals(LyricsController.trailingSpace(h, 0), g.trailingSpace(h, 0))
            assertEquals(LyricsController.fadingEdgePx(216, h), g.fadingEdgePx(216, h))
        }
    }

    @Test
    fun onAStageTheFirstAndLastRowsReachTheFocus() {
        val g = LyricsGeometry.of(0.46f, 1.1f)
        for (h in intArrayOf(315, 412, 800)) {
            val row = 46 // one short line
            assertTrue("h=$h", g.leadingSpace(h, 0) + row / 2 >= g.focusOffset(h) - h / 100 - 1)
            assertTrue("h=$h", h - g.trailingSpace(h, 0) - row / 2 <= g.focusOffset(h))
        }
    }

    @Test
    fun aWrappedLineAndItsTranslationStayClearOfTheStagesFades() {
        val g = LyricsGeometry.of(0.46f, 1.1f)
        val fade = g.fadingEdgePx(44, 320)
        assertEquals(44, fade)
        val row = 138
        assertTrue(g.focusOffset(320) - row / 2 >= fade)
        assertTrue(g.focusOffset(320) + row / 2 <= 320 - fade)
    }

    @Test
    fun theLargerOfTheStagesAndTheSystemsTextScaleWins() {
        val g = LyricsGeometry.of(0.46f, 1.35f)
        assertEquals(1.35f, g.textBoost(1f), 0.001f)
        assertEquals(1.35f, 1.3f * g.textBoost(1.3f), 0.001f)
        assertEquals(1f, g.textBoost(1.5f), 0.001f)
        // Portrait follows a small system font down.
        assertEquals(1f, LyricsGeometry.PORTRAIT.textBoost(0.85f), 0.001f)
    }
}

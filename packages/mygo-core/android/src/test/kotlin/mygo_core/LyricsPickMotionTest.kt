package mygo_core

import mygo_core.ui.LyricRowWash
import mygo_core.ui.LyricRowWash.Span
import mygo_core.ui.LyricsPickTransition
import mygo_core.ui.LyricsSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Picking lyric lines moves without a flash: opacity, the frame and the rows' places all run straight to their targets. */
class LyricsPickMotionTest {
    private val geometry = LyricRowWash.Geometry(
        lineTop = 12f, lineBottom = 52f, translationTop = 68f, translationBottom = 98f, height = 110f, pad = 8f, radius = 12f,
    )

    @Test fun `what shows of a text never dips or flares between its two opacities`() {
        val u = LyricsSelection.UNPICKED_ALPHA
        // row from/to, text from/to: starting, picking, unpicking, leaving (a far row, then the active one).
        for ((r0, r1, p0, p1) in listOf(
            listOf(0.58f, 1f, 1f, 1f), listOf(0.58f, 1f, 1f, u), listOf(1f, 1f, u, 1f), listOf(1f, 1f, 1f, u),
            listOf(1f, 0.36f, 1f, 1f), listOf(1f, 0.36f, u, 1f), listOf(1f, 1f, u, 1f),
        )) {
            val start = r0 * p0
            val end = r1 * p1
            for (i in 0..20) {
                val f = i / 20f
                val shown = (r0 + (r1 - r0) * f) * LyricsSelection.partAlpha(r0, r1, p0, p1, f)
                assertEquals("$r0 $r1 $p0 $p1 at $f", start + (end - start) * f, shown, 0.001f)
            }
        }
    }

    @Test fun `the frame covers the picked texts and runs past the edge it shares with a picked neighbor`() {
        assertEquals(Pair(4f, 60f), LyricRowWash.openEdges(Span(line = true, translation = false, above = false, below = false), geometry))
        assertEquals(Pair(60f, 106f), LyricRowWash.openEdges(Span(line = false, translation = true, above = false, below = false), geometry))
        assertEquals(Pair(-12f, 122f), LyricRowWash.openEdges(Span(line = true, translation = true, above = true, below = true), geometry))
    }

    @Test fun `the frame opens from and closes to its middle, or the one edge it shares`() {
        val (top, bottom) = LyricRowWash.closedEdges(Span(line = true, translation = false, above = false, below = false), geometry)
        assertEquals(32f, top, 0f)
        assertEquals(32f, bottom, 0f)
        // Out of sight beyond the row's edge, where its neighbor's frame ends.
        assertTrue(LyricRowWash.closedEdges(Span(line = true, translation = false, above = true, below = false), geometry).second <= 0f)
        assertTrue(LyricRowWash.closedEdges(Span(line = false, translation = true, above = false, below = true), geometry).first >= 110f)
    }

    @Test fun `a row that just came into view moves with its nearest neighbor`() {
        assertEquals(5f, LyricsPickTransition.nearest(listOf(null, 5f, 9f, null), 0)!!, 0f)
        assertEquals(9f, LyricsPickTransition.nearest(listOf(null, 5f, 9f, null), 3)!!, 0f)
        assertNull(LyricsPickTransition.nearest(listOf(null, null), 1))
    }
}

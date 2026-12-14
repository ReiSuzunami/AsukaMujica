package mygo_core

import mygo_core.ui.LyricsController
import mygo_core.ui.LyricsSeekBaseline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsSeekBaselineTest {
    @Test
    fun anchoredFocusStaysPutWhenTheViewGrows() {
        // Controls fade out under the lyrics: 1400px -> 2000px, anchored at 1400px.
        val short = LyricsController.focusOffset(LyricsController.focusBoxHeight(1400, 1400))
        val tall = LyricsController.focusOffset(LyricsController.focusBoxHeight(2000, 1400))
        assertEquals(short, tall)
        assertEquals(LyricsController.leadingSpace(1400, 0), LyricsController.leadingSpace(LyricsController.focusBoxHeight(2000, 1400), 0))
        // No anchor, or one at least as tall as the view: the view's own height, as before.
        assertEquals(2000, LyricsController.focusBoxHeight(2000, 0))
        assertEquals(2000, LyricsController.focusBoxHeight(2000, 2400))
        assertEquals(LyricsController.trailingSpace(2000, 0), LyricsController.trailingSpace(2000, 0, 2000))
    }

    @Test
    fun anchoredTrailingSpaceStillLetsTheLastRowReachTheFocus() {
        for ((h, anchor) in listOf(2000 to 1400, 1400 to 1400, 900 to 600)) {
            val box = LyricsController.focusBoxHeight(h, anchor)
            val trail = LyricsController.trailingSpace(h, 0, box)
            val lastBottom = h - trail
            val rowH = 120
            // Scrolled to the end, the last row's center reaches the (anchored) focus.
            assertTrue("h=$h", LyricsController.focusDelta(lastBottom - rowH, lastBottom, 0, box) >= 0)
        }
    }

    @Test
    fun baselinePicksTheRowUnderTheFocusElseTheNearest() {
        val positions = intArrayOf(3, 4, 5)
        val tops = intArrayOf(0, 100, 260)
        val bottoms = intArrayOf(100, 260, 400)
        assertEquals(4, LyricsController.indexAtFocus(positions, tops, bottoms, 180))
        assertEquals(5, LyricsController.indexAtFocus(positions, tops, bottoms, 260))
        // In a gap (an interlude lane) or past the rows: the nearest center.
        assertEquals(5, LyricsController.indexAtFocus(intArrayOf(3, 5), intArrayOf(0, 300), intArrayOf(100, 400), 260))
        assertEquals(3, LyricsController.indexAtFocus(intArrayOf(5, 3), intArrayOf(300, 0), intArrayOf(400, 100), 120))
        // Rows being removed (NO_POSITION) never count; no rows at all: -1.
        assertEquals(5, LyricsController.indexAtFocus(intArrayOf(-1, 5), intArrayOf(100, 300), intArrayOf(260, 400), 180))
        assertEquals(-1, LyricsController.indexAtFocus(IntArray(0), IntArray(0), IntArray(0), 100))
    }

    @Test
    fun baselineTimestampIsMinutesAndSeconds() {
        assertEquals("0:00", LyricsController.formatTimestamp(0))
        assertEquals("0:08", LyricsController.formatTimestamp(8_999))
        assertEquals("2:00", LyricsController.formatTimestamp(120_000))
        assertEquals("1:02:03", LyricsController.formatTimestamp(3_723_000))
        assertEquals("0:00", LyricsController.formatTimestamp(-5))
    }

    @Test
    fun hairlineRunsOnlyInTheRoomPastTheText() {
        // LTR, 1080 wide: text ends at 600, pill starts at 840 -> 612..828 (12px gaps).
        assertEquals(612f to 828f, LyricsSeekBaseline.segment(600f, 840f, 1080f, 63f, 12f, 63f, rtl = false))
        // No text measured: from the start inset.
        assertEquals(63f to 828f, LyricsSeekBaseline.segment(null, 840f, 1080f, 63f, 12f, 63f, rtl = false))
        // Text running up to the pill: no line at all rather than one through the glyphs.
        assertNull(LyricsSeekBaseline.segment(800f, 840f, 1080f, 63f, 12f, 63f, rtl = false))
        // RTL mirrors it: the pill on the left, the text ending at its left edge.
        assertEquals(252f to 468f, LyricsSeekBaseline.segment(480f, 240f, 1080f, 63f, 12f, 63f, rtl = true))
        assertEquals(252f to 1017f, LyricsSeekBaseline.segment(null, 240f, 1080f, 63f, 12f, 63f, rtl = true))
    }
}

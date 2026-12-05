package mygo_core

import mygo_core.ui.LyricsController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsStyleAndLayoutTest {
    private fun json(vararg lines: Pair<Long, String>): String = JSONArray().apply {
        lines.forEachIndexed { i, (ms, text) -> put(JSONObject().put("id", "l$i").put("startMs", ms).put("text", text).put("translation", "")) }
    }.toString()

    private fun controller(vararg lines: Pair<Long, String>) = LyricsController().apply { setLinesJson(json(*lines)) }

    // ---- M1.7: lyrics depth of field ---------------------------------------------------------------------

    @Test
    fun lyricsStyleNormalizes() {
        assertEquals(LyricsController.Style.SPOTIFY, LyricsController.normalizeStyle(""))
        assertEquals(LyricsController.Style.SPOTIFY, LyricsController.normalizeStyle("spotify"))
        assertEquals(LyricsController.Style.APPLE, LyricsController.normalizeStyle("apple"))
        assertEquals(LyricsController.Style.APPLE, LyricsController.normalizeStyle("APPLE"))
        assertEquals(LyricsController.Style.SPOTIFY, LyricsController.normalizeStyle("karaoke"))
    }

    @Test
    fun lyricsSpotifyStyleIsCrispAndCompact() {
        for (d in -1..6) for (active in listOf(false, true)) for (b in listOf(false, true)) {
            assertEquals(0f, LyricsController.blurRadiusDp(LyricsController.Style.SPOTIFY, d, active, b, false, false))
        }
        val c = controller(*Array(8) { (it * 1_000L + 1_000L) to "l$it" })
        // Four size steps by tier: 28 / 21.8 / 19.3 / 17.4sp.
        assertEquals(listOf(1f, 0.78f, 0.69f, 0.62f, 0.62f), (4..8).map { c.rowScale(it, 4) })
        assertEquals(listOf(0.62f, 0.62f, 0.69f, 0.78f, 1f), (0..4).map { c.rowScale(it, 4) })
        assertEquals(listOf(0.78f, 0.69f, 0.62f), (0..2).map { c.rowScale(it, -1) })
        // Constant pitch: no resting offset anywhere.
        for (i in 0..7) for (a in -1..7) assertEquals(0f, c.restingOffsetDp(i, a))
        assertEquals(240L, LyricsController.rowAnimMs(LyricsController.Style.SPOTIFY))
        val unsynced = controller(0L to "a", 0L to "b")
        assertEquals(0.76f, unsynced.rowScale(0, -1))
        assertEquals(0.76f, unsynced.rowScale(1, -1))
        assertEquals(LyricsController.SPOTIFY_UNSYNCED_SCALE, unsynced.rowScale(1, -1))
        for (i in 0..7) for (a in -1..7) assertTrue(c.rowScale(i, a) <= 1f)
    }

    @Test
    fun lyricsTextHitTestingSeparatesTextFromBlankSpace() {
        val slop = 4f
        // Two short lines (left 72..300) and a translation below, in a 1080px-wide row.
        val boxes = listOf(
            LyricsController.TextBox(72f, 40f, 300f, 100f),
            LyricsController.TextBox(72f, 100f, 260f, 160f),
            LyricsController.TextBox(72f, 220f, 200f, 260f),
        )
        assertTrue(LyricsController.hitTextBoxes(150f, 70f, boxes, slop)) // on the text
        assertTrue(LyricsController.hitTextBoxes(303f, 70f, boxes, slop)) // within the slop right of it
        assertTrue(LyricsController.hitTextBoxes(69f, 37f, boxes, slop)) // within the slop, top-left corner
        assertFalse(LyricsController.hitTextBoxes(800f, 70f, boxes, slop)) // the blank right margin
        assertFalse(LyricsController.hitTextBoxes(305f, 70f, boxes, slop)) // just past the slop
        assertFalse(LyricsController.hitTextBoxes(100f, 190f, boxes, slop)) // between the lines and the translation
        assertFalse(LyricsController.hitTextBoxes(100f, 10f, boxes, slop)) // the blank top padding
        assertFalse(LyricsController.hitTextBoxes(100f, 100f, emptyList(), slop)) // nothing drawn
        assertEquals(4f, LyricsController.TEXT_TOUCH_SLOP_DP)
    }

    @Test
    fun transformedBoundsHitTestingMatchesTouchDispatch() {
        fun hit(x: Float, y: Float, l: Float, t: Float, r: Float, b: Float, tx: Float = 0f, ty: Float = 0f, sx: Float = 1f, sy: Float = 1f, px: Float = 0f, py: Float = 0f) =
            LyricsController.hitTransformedBounds(x, y, l, t, r, b, tx, ty, sx, sy, px, py)
        // Unscaled row at (0, 200)..(1080, 300).
        assertTrue(hit(540f, 250f, 0f, 200f, 1080f, 300f))
        assertTrue(hit(0f, 200f, 0f, 200f, 1080f, 300f)) // top-left edge inclusive
        assertFalse(hit(1080f, 250f, 0f, 200f, 1080f, 300f)) // right edge exclusive
        assertFalse(hit(540f, 199f, 0f, 200f, 1080f, 300f))
        assertFalse(hit(540f, 300f, 0f, 200f, 1080f, 300f))

        // A 0.88x receded row, LTR: pivot at padH = 72 → drawn x spans 72 - 72*0.88 .. 72 + 1008*0.88 ≈ 8.64 .. 959.04.
        val s = 0.88f
        val ltrPivot = LyricsController.pivotX(1080, 72f, rtl = false)
        assertTrue(hit(500f, 250f, 0f, 200f, 1080f, 300f, sx = s, sy = s, px = ltrPivot, py = 50f))
        assertTrue(hit(950f, 250f, 0f, 200f, 1080f, 300f, sx = s, sy = s, px = ltrPivot, py = 50f))
        assertFalse(hit(1000f, 250f, 0f, 200f, 1080f, 300f, sx = s, sy = s, px = ltrPivot, py = 50f)) // vacated right strip
        assertFalse(hit(1070f, 250f, 0f, 200f, 1080f, 300f, sx = s, sy = s, px = ltrPivot, py = 50f))
        // Vertical shrink about the center: 200 + 50 - 44 .. 200 + 50 + 44 → 206 .. 294.
        assertFalse(hit(500f, 203f, 0f, 200f, 1080f, 300f, sx = s, sy = s, px = ltrPivot, py = 50f))
        assertTrue(hit(500f, 210f, 0f, 200f, 1080f, 300f, sx = s, sy = s, px = ltrPivot, py = 50f))

        // RTL: pivot at width - padH = 1008 → drawn x spans 1008 - 1008*0.88 .. 1008 + 72*0.88 ≈ 120.96 .. 1071.36.
        val rtlPivot = LyricsController.pivotX(1080, 72f, rtl = true)
        assertTrue(hit(580f, 250f, 0f, 200f, 1080f, 300f, sx = s, sy = s, px = rtlPivot, py = 50f))
        assertTrue(hit(130f, 250f, 0f, 200f, 1080f, 300f, sx = s, sy = s, px = rtlPivot, py = 50f))
        assertFalse(hit(80f, 250f, 0f, 200f, 1080f, 300f, sx = s, sy = s, px = rtlPivot, py = 50f)) // vacated left strip
        assertFalse(hit(10f, 250f, 0f, 200f, 1080f, 300f, sx = s, sy = s, px = rtlPivot, py = 50f))
        assertFalse(hit(1075f, 250f, 0f, 200f, 1080f, 300f, sx = s, sy = s, px = rtlPivot, py = 50f))

        // A chip at (400, 900)..(680, 960) sliding in, translated 24px down: drawn at 924..984.
        assertFalse(hit(540f, 910f, 400f, 900f, 680f, 960f, ty = 24f)) // the strip it vacated
        assertTrue(hit(540f, 930f, 400f, 900f, 680f, 960f, ty = 24f))
        assertTrue(hit(540f, 980f, 400f, 900f, 680f, 960f, ty = 24f)) // shifted below its layout box
        assertFalse(hit(540f, 990f, 400f, 900f, 680f, 960f, ty = 24f))
        assertTrue(hit(420f, 950f, 400f, 900f, 680f, 960f, tx = 10f, ty = 24f))
        assertFalse(hit(405f, 950f, 400f, 900f, 680f, 960f, tx = 10f, ty = 24f))

        // Zero scale and empty boxes never hit.
        assertFalse(hit(540f, 250f, 0f, 200f, 1080f, 300f, sx = 0f))
        assertFalse(hit(540f, 250f, 0f, 200f, 1080f, 300f, sy = 0f))
        assertFalse(hit(0f, 0f, 0f, 0f, 0f, 0f))
        assertFalse(hit(5f, 5f, 10f, 10f, 0f, 0f))
    }

    @Test
    fun lyricsBlurGrowsWithDistanceAndClearsWhenItShould() {
        fun r(d: Int, active: Boolean = false, browsing: Boolean = false, unsynced: Boolean = false, reduce: Boolean = false) =
            LyricsController.blurRadiusDp(LyricsController.Style.APPLE, d, active, browsing, unsynced, reduce)
        assertEquals(0f, r(0))
        assertEquals(0f, r(-2))
        assertEquals(1f, r(1))
        assertEquals(2f, r(2))
        assertEquals(3f, r(3))
        assertEquals(3f, r(4))
        assertEquals(3f, r(1_000))
        for (d in 0..5) {
            assertEquals(0f, r(d, active = true))
            assertEquals(0f, r(d, browsing = true))
            assertEquals(0f, r(d, unsynced = true))
            assertEquals(0f, r(d, reduce = true))
        }
        val c = controller(1_000L to "a", 2_000L to "b", 3_000L to "c", 4_000L to "d", 5_000L to "e")
        assertEquals(0, c.blurDistance(2, 2))
        assertEquals(2, c.blurDistance(0, 2))
        assertEquals(2, c.blurDistance(4, 2))
        // Before the first line, row 0 is the one about to play: sharp.
        assertEquals(0, c.blurDistance(0, -1))
        assertEquals(3, c.blurDistance(3, -1))
    }

    @Test
    fun lyricsScaleRecedesAboutTheLeadingEdge() {
        val c = controller(1_000L to "a", 2_000L to "b", 3_000L to "c")
        c.style = LyricsController.Style.APPLE
        assertEquals(1f, c.rowScale(1, 1))
        assertEquals(0.76f, c.rowScale(0, 1))
        assertEquals(0.76f, c.rowScale(2, 1))
        // Before any line: row 0 primed at tier 1.
        assertEquals(0.76f, c.rowScale(0, -1))
        assertEquals(0.67f, c.rowScale(1, -1))
        assertEquals(0.60f, c.rowScale(2, -1))
        val far = controller(*Array(8) { (it * 1_000L + 1_000L) to "l$it" })
        far.style = LyricsController.Style.APPLE
        // Four size steps by tier: 31 / 23.6 / 20.8 / 18.6sp.
        assertEquals(1f, far.rowScale(4, 4))
        assertEquals(0.76f, far.rowScale(3, 4))
        assertEquals(0.76f, far.rowScale(5, 4))
        assertEquals(0.67f, far.rowScale(6, 4))
        assertEquals(0.67f, far.rowScale(2, 4))
        assertEquals(0.60f, far.rowScale(7, 4))
        assertEquals(0.60f, far.rowScale(0, 4))
        for (i in 0..7) for (a in -1..7) assertTrue(far.rowScale(i, a) <= 1f)
        assertEquals(320L, LyricsController.rowAnimMs(LyricsController.Style.APPLE))
        val unsynced = controller(0L to "a", 0L to "b")
        unsynced.style = LyricsController.Style.APPLE
        assertEquals(0.72f, unsynced.rowScale(0, -1))
        assertEquals(0.72f, unsynced.rowScale(1, -1))
        assertEquals(LyricsController.APPLE_UNSYNCED_SCALE, unsynced.rowScale(1, -1))
        // Pivot on the text's leading edge (24dp in), mirrored in RTL.
        assertEquals(72f, LyricsController.pivotX(1080, 72f, rtl = false))
        assertEquals(1008f, LyricsController.pivotX(1080, 72f, rtl = true))
    }

    @Test
    fun lyricsAppleOpacityStepsByDistance() {
        val c = controller(*Array(6) { (it * 1_000L + 1_000L) to "l$it" })
        c.style = LyricsController.Style.APPLE
        assertEquals(1f, c.rowAlpha(2, 2))
        assertEquals(0.62f, c.rowAlpha(3, 2)) // the next line
        assertEquals(0.54f, c.rowAlpha(4, 2))
        assertEquals(0.50f, c.rowAlpha(5, 2))
        assertEquals(0.38f, c.rowAlpha(1, 2))
        assertEquals(0.34f, c.rowAlpha(0, 2))
        // Before any line: row 0 primed at tier 1.
        assertEquals(0.62f, c.rowAlpha(0, -1))
        assertEquals(0.54f, c.rowAlpha(1, -1))
        assertEquals(0.50f, c.rowAlpha(2, -1))
    }

    @Test
    fun lyricsRowPitchStaysConstantInBothStyles() {
        val c = controller(*Array(6) { (it * 1_000L + 1_000L) to "l$it" })
        val unsynced = controller(0L to "a", 0L to "b")
        for (style in LyricsController.Style.values()) {
            c.style = style
            unsynced.style = style
            for (i in 0..5) for (a in -1..5) assertEquals(0f, c.restingOffsetDp(i, a))
            for (i in 0..1) assertEquals(0f, unsynced.restingOffsetDp(i, 0))
        }
    }

    @Test
    fun lyricsAppleCascadeWaveIsStaggeredAndSettlesAtZero() {
        assertEquals(0L, LyricsController.cascadeDelayMs(0))
        assertEquals(0L, LyricsController.cascadeDelayMs(-3))
        assertEquals(0L, LyricsController.cascadeDelayMs(1))
        assertEquals(45L, LyricsController.cascadeDelayMs(2))
        assertEquals(90L, LyricsController.cascadeDelayMs(3))
        assertEquals(180L, LyricsController.cascadeDelayMs(5))
        assertEquals(180L, LyricsController.cascadeDelayMs(50)) // capped

        val amp = LyricsController.APPLE_CASCADE_AMPLITUDE_DP
        val dur = LyricsController.APPLE_CASCADE_DURATION_MS
        assertEquals(10f, amp)
        assertEquals(560L, dur)
        // Nothing before or at the delay.
        assertEquals(0f, LyricsController.cascadeOffsetDp(0L, 90L))
        assertEquals(0f, LyricsController.cascadeOffsetDp(90L, 90L))
        // The peak, ~the amplitude, about 24% in.
        val peakAt = 90L + (dur * 0.24f).toLong()
        val peak = LyricsController.cascadeOffsetDp(peakAt, 90L)
        assertEquals(amp, peak, 0.05f)
        var max = 0f
        for (t in 0L..(90L + dur)) {
            val v = LyricsController.cascadeOffsetDp(t, 90L)
            assertTrue("at $t: $v", v >= 0f && v <= amp + 1e-3f)
            max = maxOf(max, v)
        }
        assertEquals(amp, max, 0.01f)
        // Tapered to exactly 0 at (and after) the end.
        assertEquals(0f, LyricsController.cascadeOffsetDp(90L + dur, 90L))
        assertEquals(0f, LyricsController.cascadeOffsetDp(90L + dur + 100L, 90L))
        assertTrue(LyricsController.cascadeOffsetDp(90L + dur - 1L, 90L) < 0.05f)
        // A zero amplitude never moves.
        assertEquals(0f, LyricsController.cascadeOffsetDp(peakAt, 90L, amplitudeDp = 0f))
    }

    @Test
    fun fitScaleXSqueezesOnlyLinesThatOverflow() {
        assertEquals(1f, LyricsController.fitScaleX(900f, 936f), 0f)
        assertEquals(1f, LyricsController.fitScaleX(936f, 936f), 0f)
        assertEquals(1f, LyricsController.fitScaleX(954f, 0f), 0f)
        assertEquals(1f, LyricsController.fitScaleX(954f, -1f), 0f)
        // Roboto: a lighter weight measuring ~2% wider than Black.
        val sx = LyricsController.fitScaleX(954f, 936f)
        assertTrue(sx < 1f)
        assertTrue(954f * sx <= 936f)
        assertTrue(sx >= 0.97f)
        assertEquals(0.5f, LyricsController.fitScaleX(10_000f, 100f), 0f)
    }
}

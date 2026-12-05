package mygo_core

import mygo_core.ui.FocusDeferral
import mygo_core.ui.LaneScrollFence
import mygo_core.ui.LyricsController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsControllerLogicTest {
    // ---- LyricsController ------------------------------------------------------------------------------

    private fun json(vararg lines: Pair<Long, String>): String = JSONArray().apply {
        lines.forEachIndexed { i, (ms, text) -> put(JSONObject().put("id", "l$i").put("startMs", ms).put("text", text).put("translation", "")) }
    }.toString()

    private fun controller(vararg lines: Pair<Long, String>) = LyricsController().apply { setLinesJson(json(*lines)) }

    @Test
    fun lyricsParseToleratesMissingAndNullFields() {
        val lines = LyricsController.parse(
            """[{"id":7,"startMs":1200,"text":"a","translation":null},{"text":"b"},"junk",{"id":"x","startMs":"oops","text":"c","translation":"tr"}]""",
        )
        assertEquals(3, lines.size)
        assertEquals("7", lines[0].id)
        assertEquals("", lines[0].translation)
        assertEquals("1", lines[1].id) // a missing id: the index
        assertEquals(0L, lines[1].startMs)
        assertEquals(0L, lines[2].startMs)
        assertEquals("tr", lines[2].translation)
        assertTrue(LyricsController.parse("not json").isEmpty())
        assertTrue(LyricsController.parse("{}").isEmpty())
        assertTrue(LyricsController.parse("").isEmpty())
    }

    @Test
    fun lyricsActiveIndexIsABinarySearch() {
        val c = controller(1_000L to "a", 5_000L to "b", 9_000L to "c")
        assertFalse(c.isUnsynced)
        assertEquals(-1, c.activeIndex(0L))
        assertEquals(-1, c.activeIndex(999L))
        assertEquals(0, c.activeIndex(1_000L))
        assertEquals(0, c.activeIndex(4_999L))
        assertEquals(1, c.activeIndex(5_000L))
        assertEquals(2, c.activeIndex(9_000L))
        assertEquals(2, c.activeIndex(Long.MAX_VALUE))

        // Out-of-order input is sorted by time.
        val unordered = controller(9_000L to "c", 1_000L to "a", 5_000L to "b")
        assertEquals(listOf("a", "b", "c"), unordered.lines.map { it.text })

        // A large file stays consistent with a linear scan.
        val many = controller(*Array(1_000) { (it * 1_000L + 500L) to "line $it" })
        for (pos in listOf(0L, 499L, 500L, 123_456L, 999_499L, 999_500L, 2_000_000L)) {
            val linear = many.lines.indexOfLast { it.startMs <= pos }
            assertEquals("at $pos", linear, many.activeIndex(pos))
        }
        assertEquals(-1, LyricsController().activeIndex(1_000L))
    }

    @Test
    fun lyricsDetectUnsynced() {
        val c = controller(0L to "a", 0L to "b", 0L to "c")
        assertTrue(c.isUnsynced)
        assertEquals(-1, c.activeIndex(50_000L))
        assertEquals(LyricsController.ALPHA_UNSYNCED, c.rowAlpha(0, -1))
        assertEquals(LyricsController.ALPHA_UNSYNCED, c.rowAlpha(2, -1))
        assertFalse(c.isInterlude(10_000L))
        assertNull(c.nextBoundary(0L))
        // One line at 0 is synced (it is active from the start).
        val single = controller(0L to "only")
        assertFalse(single.isUnsynced)
        assertEquals(0, single.activeIndex(0L))
    }

    @Test
    fun lyricsRowOpacityIsAsymmetric() {
        val c = controller(*Array(8) { (it * 1_000L + 1_000L) to "l$it" })
        // Spotify (the default): crisp contrast, upcoming readable, past muted, by tier.
        assertEquals(LyricsController.Style.SPOTIFY, c.style)
        assertEquals(1.0f, c.rowAlpha(4, 4))
        assertEquals(0.74f, c.rowAlpha(5, 4))
        assertEquals(0.64f, c.rowAlpha(6, 4))
        assertEquals(0.58f, c.rowAlpha(7, 4))
        assertEquals(0.46f, c.rowAlpha(3, 4))
        assertEquals(0.40f, c.rowAlpha(2, 4))
        assertEquals(0.36f, c.rowAlpha(1, 4))
        assertEquals(0.36f, c.rowAlpha(0, 4))
        // Before the first line, all upcoming, row 0 primed at tier 1.
        assertEquals(0.74f, c.rowAlpha(0, -1))
        assertEquals(0.64f, c.rowAlpha(1, -1))
        assertEquals(0.58f, c.rowAlpha(2, -1))
        assertEquals(0.58f, c.rowAlpha(5, -1))
        assertEquals(1.0f, LyricsController.ALPHA_ACTIVE)
        assertEquals(0.36f, LyricsController.SPOTIFY_ALPHA_CREDIT_INACTIVE)
        assertEquals(0.72f, LyricsController.ALPHA_CREDIT_ACTIVE)
        assertEquals(0.88f, LyricsController.ALPHA_UNSYNCED)
        // Apple: deeper recession, by tier.
        c.style = LyricsController.Style.APPLE
        assertEquals(1.0f, c.rowAlpha(4, 4))
        assertEquals(0.62f, c.rowAlpha(5, 4))
        assertEquals(0.54f, c.rowAlpha(6, 4))
        assertEquals(0.50f, c.rowAlpha(7, 4))
        assertEquals(0.38f, c.rowAlpha(3, 4))
        assertEquals(0.34f, c.rowAlpha(2, 4))
        assertEquals(0.34f, c.rowAlpha(1, 4))
        assertEquals(0.34f, c.rowAlpha(0, 4))
        assertEquals(0.62f, c.rowAlpha(0, -1))
        assertEquals(0.54f, c.rowAlpha(1, -1))
        assertEquals(0.50f, c.rowAlpha(2, -1))
        assertEquals(0.34f, LyricsController.APPLE_ALPHA_CREDIT_INACTIVE)
        // Both: active > each tier, never louder with distance, upcoming above past,
        // credits no louder than the faintest past tier, unsynced near full.
        for (style in LyricsController.Style.values()) {
            c.style = style
            val credit = if (style == LyricsController.Style.APPLE) LyricsController.APPLE_ALPHA_CREDIT_INACTIVE else LyricsController.SPOTIFY_ALPHA_CREDIT_INACTIVE
            for (d in 1..3) {
                val up = c.rowAlpha(4 + d, 4)
                val past = c.rowAlpha(4 - d, 4)
                assertTrue(LyricsController.ALPHA_ACTIVE > up)
                assertTrue(up - past >= 0.15f - 1e-6f)
                assertTrue(credit <= past)
                assertTrue(LyricsController.ALPHA_UNSYNCED > up)
                if (d > 1) {
                    assertTrue(up <= c.rowAlpha(4 + d - 1, 4))
                    assertTrue(past <= c.rowAlpha(4 - d + 1, 4))
                }
            }
        }
    }

    @Test
    fun lyricsEmphasisTierIsAFourStepFocusLens() {
        val c = controller(*Array(8) { (it * 1_000L + 1_000L) to "l$it" })
        // Synced: distance from the active line, capped at 3.
        assertEquals(listOf(0, 1, 2, 3, 3), (4..8).map { c.emphasisTier(it, 4) })
        assertEquals(listOf(3, 3, 2, 1, 0), (0..4).map { c.emphasisTier(it, 4) })
        // Before the first line: row 0 primed at tier 1, no row falsely active.
        assertEquals(listOf(1, 2, 3, 3), (0..3).map { c.emphasisTier(it, -1) })
        // Unsynced: no focus at all.
        val unsynced = controller(0L to "a", 0L to "b", 0L to "c")
        for (i in 0..2) assertEquals(3, unsynced.emphasisTier(i, -1))
        // Weights: Black / SemiBold / Medium / Regular; credits Medium at every tier.
        assertEquals(listOf(900, 600, 500, 400), (0..3).map { LyricsController.fontWeight(it, credit = false) })
        for (t in 0..3) assertEquals(500, LyricsController.fontWeight(t, credit = true))
        assertEquals(900, LyricsController.WEIGHT_TIER_0)
        assertEquals(600, LyricsController.WEIGHT_TIER_1)
        assertEquals(500, LyricsController.WEIGHT_TIER_2)
        assertEquals(400, LyricsController.WEIGHT_TIER_3)
        assertEquals(500, LyricsController.WEIGHT_CREDIT)
        assertEquals(400, LyricsController.WEIGHT_TRANSLATION)
    }

    @Test
    fun lyricsFadingEdgeIsCappedForShortViewports() {
        // Tall viewport: the full edge; a short in-place stage: a fifth of its height.
        assertEquals(216, LyricsController.fadingEdgePx(216, 2000))
        assertEquals(60, LyricsController.fadingEdgePx(216, 300))
        assertEquals(0, LyricsController.fadingEdgePx(216, 0))
        assertEquals(0, LyricsController.fadingEdgePx(216, -10))
    }

    @Test
    fun lyricsCreditRowsAreCompact() {
        val spotify = LyricsController.Style.SPOTIFY
        val apple = LyricsController.Style.APPLE
        assertEquals(28f, LyricsController.textSizeSp(spotify, credit = false))
        assertEquals(31f, LyricsController.textSizeSp(apple, credit = false))
        assertEquals(14f, LyricsController.textSizeSp(spotify, credit = true))
        assertEquals(14f, LyricsController.textSizeSp(apple, credit = true))
        assertEquals(15f, LyricsController.TRANSLATION_SP)
        assertEquals(1.14f, LyricsController.lineSpacing(spotify))
        assertEquals(1.16f, LyricsController.lineSpacing(apple))
        assertEquals(5f, LyricsController.verticalPaddingDp(spotify, credit = false))
        assertEquals(6f, LyricsController.verticalPaddingDp(apple, credit = false))
        assertEquals(4f, LyricsController.verticalPaddingDp(spotify, credit = true))
        assertEquals(4f, LyricsController.verticalPaddingDp(apple, credit = true))
        assertEquals(4f, LyricsController.translationGapDp(spotify))
        assertEquals(6f, LyricsController.translationGapDp(apple))
        assertEquals(72f, LyricsController.FADING_EDGE_DP)
        // Credits are compact metadata, but never dwarfed below the translation's rhythm.
        assertTrue(LyricsController.CREDIT_TEXT_SP < LyricsController.SPOTIFY_TEXT_SP)
        assertTrue(LyricsController.CREDIT_TEXT_SP >= 14f)
        val c = controller(0L to "作词：林夕", 0L to "作曲：陈辉阳", 1_000L to "Hello", 2_000L to "Lyricist sings")
        assertTrue(c.isCredit(0))
        assertTrue(c.isCredit(1))
        assertFalse(c.isCredit(2))
        assertTrue(c.isCredit(3)) // still an opening line, and a credit by its text
        assertFalse(c.isCredit(-1))
        assertFalse(c.isCredit(99))
        // A new file: credits recomputed.
        c.setLinesJson(json(1_000L to "Hello", 2_000L to "World"))
        assertFalse(c.isCredit(0))
        assertTrue(c.creditIndices.isEmpty())
    }

    @Test
    fun lyricsInterludeLaneSitsBelowTheAnchorOrAboveTheFirstRow() {
        val none = LyricsController.LaneSide.NONE
        // No interlude: no lane anywhere.
        for (pos in 0 until 4) assertEquals(none, LyricsController.interludeLaneSide(pos, 1, interlude = false))
        assertEquals(none, LyricsController.interludeLaneSide(0, -1, interlude = false))
        // An interlude after line 1: below it only.
        assertEquals(LyricsController.LaneSide.BOTTOM, LyricsController.interludeLaneSide(1, 1, interlude = true))
        assertEquals(none, LyricsController.interludeLaneSide(0, 1, interlude = true))
        assertEquals(none, LyricsController.interludeLaneSide(2, 1, interlude = true))
        // An intro before the first line (no active line yet, or a reset one): above the first row.
        assertEquals(LyricsController.LaneSide.TOP, LyricsController.interludeLaneSide(0, -1, interlude = true))
        assertEquals(LyricsController.LaneSide.TOP, LyricsController.interludeLaneSide(0, Int.MIN_VALUE, interlude = true))
        assertEquals(none, LyricsController.interludeLaneSide(1, -1, interlude = true))
        // A row being removed (no adapter position): never.
        assertEquals(none, LyricsController.interludeLaneSide(-1, 1, interlude = true))
        assertEquals(28f, LyricsController.INTERLUDE_LANE_DP)

        // The controller's own interludes put the lane where the dots belong.
        val c = controller(8_000L to "a", 9_000L to "b", 20_000L to "c")
        val intro = c.isInterlude(2_000L)
        assertEquals(LyricsController.LaneSide.TOP, LyricsController.interludeLaneSide(0, c.activeIndex(2_000L), intro))
        val gap = c.isInterlude(13_000L)
        assertEquals(LyricsController.LaneSide.BOTTOM, LyricsController.interludeLaneSide(1, c.activeIndex(13_000L), gap))
        assertEquals(none, LyricsController.interludeLaneSide(1, c.activeIndex(9_500L), c.isInterlude(9_500L)))
    }

    @Test
    fun lyricsDetectCreditHeaderLines() {
        for (t in listOf("作词：林夕", "作曲 : 陈辉阳", "编曲:Someone", "词：A", "曲 B", "制作人：C", "Lyricist: X",
            "composer: Y", "Arranger：Z", "Producer Q", "Written by W", "Lyrics by V", "作詞：日本")) {
            assertTrue(t, LyricsController.isCreditText(t))
        }
        for (t in listOf("曲终人散", "词不达意", "Producer", "Writtenby X", "I wrote a song", "")) {
            assertFalse(t, LyricsController.isCreditText(t))
        }
        val c = controller(
            0L to "作词：林夕", 0L to "作曲：陈辉阳", 1_000L to "Hello", 2_000L to "World",
            3_000L to "x", 4_000L to "y", 5_000L to "作词：late", // index 6: past the scanned opening lines
        )
        assertEquals(setOf(0, 1), c.creditIndices)
        assertEquals(LyricsController.SPOTIFY_ALPHA_CREDIT_INACTIVE, c.rowAlpha(0, 3))
        // An active credit line stays compact metadata: softer than a lyric, louder than when inactive.
        assertEquals(LyricsController.ALPHA_CREDIT_ACTIVE, c.rowAlpha(1, 1))
        assertEquals(LyricsController.ALPHA_ACTIVE, c.rowAlpha(2, 2))
        assertTrue(LyricsController.ALPHA_CREDIT_ACTIVE < LyricsController.ALPHA_ACTIVE)
        assertEquals(LyricsController.SPOTIFY_ALPHA_UPCOMING_3, c.rowAlpha(6, 3))
        c.style = LyricsController.Style.APPLE
        assertEquals(LyricsController.APPLE_ALPHA_CREDIT_INACTIVE, c.rowAlpha(0, 3))
        assertEquals(LyricsController.ALPHA_CREDIT_ACTIVE, c.rowAlpha(1, 1))
        assertTrue(LyricsController.ALPHA_CREDIT_ACTIVE > LyricsController.APPLE_ALPHA_UPCOMING_1)
        assertEquals(LyricsController.APPLE_ALPHA_UPCOMING_3, c.rowAlpha(6, 3))
        // Credit lines keep full size in both styles, active or not.
        assertEquals(1f, c.rowScale(0, 3))
        assertEquals(1f, c.rowScale(1, 1))
        c.style = LyricsController.Style.SPOTIFY
        assertEquals(1f, c.rowScale(0, 3))
        assertEquals(1f, c.rowScale(0, -1))
    }

    @Test
    fun lyricsDetectInterludes() {
        val c = controller(8_000L to "a", 9_000L to "b", 20_000L to "c")
        assertTrue(c.isInterlude(2_000L)) // a ≥ 5 s intro
        assertFalse(c.isInterlude(8_500L)) // a 1 s gap
        assertFalse(c.isInterlude(12_000L)) // only 3 s into "b"
        assertTrue(c.isInterlude(13_000L)) // 4 s into an 11 s gap
        assertTrue(c.isInterlude(19_999L))
        assertFalse(c.isInterlude(20_000L)) // the last line has no next
        assertFalse(controller(3_000L to "a", 4_000L to "b").isInterlude(1_000L)) // a short intro

        val blank = controller(0L to "x", 1_000L to "", 10_000L to "y")
        assertTrue(blank.isInterlude(1_500L)) // a blank active line in a long gap
        assertFalse(blank.isInterlude(500L))

        assertEquals(9_000L, c.nextBoundary(8_500L))
        assertEquals(13_000L, c.nextBoundary(10_000L))
        assertEquals(20_000L, c.nextBoundary(15_000L))
        assertEquals(8_000L, c.nextBoundary(0L))
        assertEquals(24_000L, c.nextBoundary(20_000L))
        assertNull(c.nextBoundary(30_000L))
    }

    @Test
    fun lyricsOptimisticSeekLock() {
        val c = controller(1_000L to "a", 5_000L to "b", 9_000L to "c")
        c.lockTo(2, 0L)
        assertEquals(2, c.effectiveActive(1_200L, 100L)) // the stale position doesn't win
        assertEquals(2, c.lockIndex)
        assertEquals(2, c.effectiveActive(9_100L, 300L)) // the player arrived: lock released
        assertEquals(-1, c.lockIndex)
        assertEquals(0, c.effectiveActive(1_200L, 400L))

        c.lockTo(1, 1_000L)
        assertEquals(1, c.effectiveActive(1_200L, 1_000L + LyricsController.SEEK_LOCK_MS - 1))
        assertEquals(0, c.effectiveActive(1_200L, 1_000L + LyricsController.SEEK_LOCK_MS)) // timed out
        assertEquals(-1, c.lockIndex)

        c.lockTo(1, 0L)
        c.clearLock() // a trackKey change
        assertEquals(0, c.effectiveActive(1_200L, 10L))

        c.lockTo(99, 0L) // out of range: ignored
        assertEquals(-1, c.lockIndex)

        c.lockTo(1, 0L)
        assertTrue(c.setLinesJson(json(1_000L to "new")))
        assertEquals(-1, c.lockIndex) // new lyrics drop the lock
        assertFalse(c.setLinesJson(json(1_000L to "new"))) // unchanged
    }

    @Test
    fun lyricsFocusIsJustUnderAQuarterOfTheViewport() {
        assertEquals(0.24f, LyricsController.FOCUS_FRACTION)
        assertEquals(216, LyricsController.focusOffset(900))
        assertEquals(66, LyricsController.focusDelta(100, 200, 0, 900))
        assertEquals(0, LyricsController.focusDelta(166, 266, 0, 900))
        assertEquals(-284, LyricsController.focusDelta(450, 550, 0, 900))
        assertEquals(244 - 50, LyricsController.focusDelta(0, 100, 100, 700))
        // No canyon: the leading space is 22% (was a third).
        assertEquals(528, LyricsController.leadingSpace(2400, 0))
        assertEquals(480, LyricsController.leadingSpace(2400, 48))
    }

    @Test
    fun lyricsEdgeSpaceLetsTheFirstAndLastRowsReachTheFocus() {
        val pad = 48 // 16dp at xxhdpi
        for (h in listOf(300, 900, 1201, 2400)) {
            val lead = LyricsController.leadingSpace(h, pad)
            val trail = LyricsController.trailingSpace(h, pad)
            // The list keeps a positive page for TalkBack's scroll actions.
            assertTrue(h - 2 * pad > 0)
            for (rowH in listOf(60, 150)) {
                // Scrolled to the top, row 0 starts just above the focus: its center is at (or within
                // 2% of the viewport above) the focus, never a third of the screen away.
                val firstTop = pad + lead
                val focus = LyricsController.focusOffset(h)
                assertTrue("h=$h", firstTop + rowH / 2 >= focus - h * 0.02f - 1)
                assertTrue("h=$h", firstTop <= focus)
                // Scrolled to the end, the last row's center is at or above the focus.
                val lastBottom = h - pad - trail
                assertTrue("h=$h", lastBottom - rowH / 2 <= LyricsController.focusOffset(h))
                assertTrue(LyricsController.focusDelta(lastBottom - rowH, lastBottom, 0, h) >= 0)
            }
        }
        assertEquals(0, LyricsController.leadingSpace(90, 48))
        assertEquals(0, LyricsController.trailingSpace(60, 48))
    }

    @Test
    fun introLaneIsCappedByTheLeadingSpace() {
        // Room enough: the whole lane.
        assertEquals(84, LyricsController.introLaneHeight(leadingSpace = 300, desiredLane = 84))
        assertEquals(84, LyricsController.introLaneHeight(leadingSpace = 84, desiredLane = 84))
        // A short viewport: only the leading space there is, so row 0 never moves.
        assertEquals(40, LyricsController.introLaneHeight(leadingSpace = 40, desiredLane = 84))
        assertEquals(0, LyricsController.introLaneHeight(leadingSpace = 0, desiredLane = 84))
        assertEquals(0, LyricsController.introLaneHeight(leadingSpace = -5, desiredLane = 84))
        // Carving the capped lane out of the leading space keeps row 0's top exactly where it was.
        for (h in listOf(60, 120, 252, 600, 2000)) {
            val lead = LyricsController.leadingSpace(h, 0)
            val lane = LyricsController.introLaneHeight(lead, 84)
            assertEquals("h=$h", lead, maxOf(0, lead - lane) + lane)
        }
    }

    // ---- FocusDeferral (lyrics centering while hidden) -------------------------------------------

    @Test
    fun lyricsCenteringIsDoneAtOnceWhileVisible() {
        val d = FocusDeferral()
        assertTrue(d.request(visible = true))
        assertFalse(d.pending)
        // Nothing owed: becoming visible again re-centers nothing.
        assertFalse(d.onVisible(followPaused = false, hasLines = true))
    }

    @Test
    fun lyricsCenteringAskedWhileHiddenIsOwedUntilVisible() {
        val d = FocusDeferral()
        // A prop or size change while hidden posts nothing...
        assertFalse(d.request(visible = false))
        assertFalse(d.request(visible = false))
        assertTrue(d.pending)
        // ...and is done once, on becoming visible.
        assertTrue(d.onVisible(followPaused = false, hasLines = true))
        assertFalse(d.pending)
        assertFalse(d.onVisible(followPaused = false, hasLines = true))
    }

    @Test
    fun lyricsCenteringCutShortByAHideIsRestoredOnVisible() {
        val d = FocusDeferral()
        assertTrue(d.request(visible = true)) // a smooth scroll / posted correction under way
        d.interrupted() // hidden before it finished
        assertTrue(d.pending)
        assertTrue(d.onVisible(followPaused = false, hasLines = true))
    }

    @Test
    fun lyricsCenteringOwedWaitsWhileBrowsingOrWithoutLines() {
        val d = FocusDeferral()
        d.interrupted()
        // Browsing: left alone (resuming the follow re-centers), still owed.
        assertFalse(d.onVisible(followPaused = true, hasLines = true))
        assertTrue(d.pending)
        assertFalse(d.onVisible(followPaused = false, hasLines = false))
        assertTrue(d.pending)
        // A visible centering (resuming the follow) settles what was owed.
        assertTrue(d.request(visible = true))
        assertFalse(d.pending)
        assertFalse(d.onVisible(followPaused = false, hasLines = true))
    }

    @Test
    fun laneScrollFiresOnceForItsOwnGenerationWhileEligible() {
        val f = LaneScrollFence()
        val gen = f.arm()
        assertTrue(f.pending)
        assertFalse("ineligible (unsynced / browsing / hidden)", f.fire(gen, eligible = false))
        assertFalse(f.pending)
        val gen2 = f.arm()
        assertTrue(f.fire(gen2, eligible = true))
        // The layout listener and the fallback post can both arrive: only one scroll.
        assertFalse(f.fire(gen2, eligible = true))
    }

    @Test
    fun laneScrollSupersededOrCancelledNeverFires() {
        val f = LaneScrollFence()
        val stale = f.arm()
        val fresh = f.arm()
        assertFalse("superseded", f.fire(stale, eligible = true))
        assertTrue(f.pending)
        assertTrue(f.cancel())
        assertFalse("cancelled (next scrollToActive / hide / detach)", f.fire(fresh, eligible = true))
        assertFalse(f.cancel())
        // A cancel with nothing held still fences out any late callback.
        val late = f.arm()
        f.cancel()
        assertFalse(f.fire(late, eligible = true))
        assertTrue(f.generation > late)
    }

    @Test
    fun lyricsLineChangeOwedWhileHiddenJumpsOnVisible() {
        val d = FocusDeferral()
        // A centering asked for while hidden: becoming live refreshes with forceInstant = pending.
        assertFalse(d.request(visible = false))
        val forceInstant = d.pending
        assertTrue(forceInstant)
        // That instant centering settles the debt, so onVisible adds no second scroll.
        assertTrue(d.request(visible = true))
        assertFalse(d.onVisible(followPaused = false, hasLines = true))
        // Nothing owed: the next becoming-live refresh animates as usual.
        assertFalse(d.pending)
    }
}

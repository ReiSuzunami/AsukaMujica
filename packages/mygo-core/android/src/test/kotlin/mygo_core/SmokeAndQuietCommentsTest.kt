package mygo_core

import mygo_core.ui.LyricLine
import mygo_core.ui.LyricsQuietPlanner
import mygo_core.ui.SmokeSeekbarMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmokeAndQuietCommentsTest {

    // ---- Smoke Comet Seekbar Math -------------------------------------------------------

    @Test
    fun smokeStyleNormalizationAndFrameThrottle() {
        assertEquals(SmokeSeekbarMath.STYLE_WAVY, SmokeSeekbarMath.normalizeStyle(""))
        assertEquals(SmokeSeekbarMath.STYLE_WAVY, SmokeSeekbarMath.normalizeStyle("wavy"))
        assertEquals(SmokeSeekbarMath.STYLE_SMOKE, SmokeSeekbarMath.normalizeStyle("smoke"))
        assertEquals(SmokeSeekbarMath.STYLE_SMOKE, SmokeSeekbarMath.normalizeStyle(" SMOKE "))

        // Steady smoke throttles to 30fps (~33.3ms), transitions render immediately.
        assertFalse(SmokeSeekbarMath.frameDue(draggingOrTransitioning = false, sinceLastDrawNanos = 16_000_000L))
        assertTrue(SmokeSeekbarMath.frameDue(draggingOrTransitioning = false, sinceLastDrawNanos = 34_000_000L))
        assertTrue(SmokeSeekbarMath.frameDue(draggingOrTransitioning = true, sinceLastDrawNanos = 8_000_000L))
    }

    @Test
    fun smokeShownSettlesAndWispsRespondToBassDeterministically() {
        // Reduce motion snaps immediately to 0.
        assertEquals(0f, SmokeSeekbarMath.stepShown(0.8f, active = true, dtMs = 16f, reduceMotion = true), 1e-6f)

        // Playing rises smoothly toward 1 over SETTLE_MS (clamping individual frame dtMs <= 100ms);
        // pausing settles cleanly back to 0.
        var halfUp = 0f
        repeat(6) { halfUp = SmokeSeekbarMath.stepShown(halfUp, active = true, dtMs = 50f, reduceMotion = false) }
        assertEquals(0.5f, halfUp, 1e-4f)
        var fullUp = halfUp
        repeat(8) { fullUp = SmokeSeekbarMath.stepShown(fullUp, active = true, dtMs = 50f, reduceMotion = false) }
        assertEquals(1f, fullUp, 1e-4f)
        var settledDown = fullUp
        repeat(12) { settledDown = SmokeSeekbarMath.stepShown(settledDown, active = false, dtMs = 50f, reduceMotion = false) }
        assertEquals(0f, settledDown, 1e-4f)

        // Wisps vanish when hidden or bar too short.
        assertNull(SmokeSeekbarMath.computeWisp(0, 1.0f, 0.5f, shown = 0f, playedSpanDp = 120f))
        assertNull(SmokeSeekbarMath.computeWisp(0, 1.0f, 0.5f, shown = 1f, playedSpanDp = 1f))

        // Higher bass energy produces wider & brighter wisps trailing behind playhead (dxDp <= 0).
        val quiet = SmokeSeekbarMath.computeWisp(5, 0.7f, bass = 0.0f, shown = 1f, playedSpanDp = 120f)
        val loud = SmokeSeekbarMath.computeWisp(5, 0.7f, bass = 0.9f, shown = 1f, playedSpanDp = 120f)
        assertNotNull(quiet)
        assertNotNull(loud)
        assertTrue(quiet!!.dxDp <= 0f)
        assertTrue(loud!!.dxDp <= quiet.dxDp)
        assertTrue(loud.radiusDp > quiet.radiusDp)
        assertTrue(loud.alpha > quiet.alpha)
        assertTrue(loud.alpha <= 0.85f)

        // Zero-allocation computeWispInto matches computeWisp identically.
        val out = SmokeSeekbarMath.MutableWisp()
        assertFalse(SmokeSeekbarMath.computeWispInto(0, 1.0f, 0.5f, shown = 0f, playedSpanDp = 120f, out = out))
        assertTrue(SmokeSeekbarMath.computeWispInto(5, 0.7f, bass = 0.9f, shown = 1f, playedSpanDp = 120f, out = out))
        assertEquals(loud.dxDp, out.dxDp, 1e-6f)
        assertEquals(loud.dyDp, out.dyDp, 1e-6f)
        assertEquals(loud.radiusDp, out.radiusDp, 1e-6f)
        assertEquals(loud.alpha, out.alpha, 1e-6f)
    }

    // ---- Interlude Hot Comments Planner -------------------------------------------------

    @Test
    fun creditLineDetectorSkipsMetadataAndKeepsRealLyrics() {
        assertTrue(LyricsQuietPlanner.isCreditLine("作词 : 林夕"))
        assertTrue(LyricsQuietPlanner.isCreditLine("编曲：常石磊"))
        assertTrue(LyricsQuietPlanner.isCreditLine("Mixed: John Doe"))
        assertTrue(LyricsQuietPlanner.isCreditLine("Producer : Yuki"))
        assertFalse(LyricsQuietPlanner.isCreditLine("你说：今晚月色真美"))
        assertFalse(LyricsQuietPlanner.isCreditLine("In the quiet night we sing"))
        assertFalse(LyricsQuietPlanner.isCreditLine("   "))
    }

    @Test
    fun quietSpansSkipCreditsDetectIntroInterludeOutroAndRotateComments() {
        val lines = listOf(
            LyricLine("0", 1_000L, "作词 : 小明", ""),
            LyricLine("1", 3_000L, "作曲 : 小红", ""),
            LyricLine("2", 14_000L, "First sung line", ""),
            LyricLine("3", 19_000L, "Second line (5s gap, too short)", ""),
            LyricLine("4", 44_000L, "After 25s interlude", ""),
            LyricLine("5", 50_000L, "Final line", ""),
        )
        val spans = LyricsQuietPlanner.computeQuietSpans(lines, isUnsynced = false, durationMs = 72_000L)
        // Intro (0..14s), Mid-interlude (19s..44s), Outro (50s..72s)
        assertEquals(3, spans.size)
        assertEquals(0L, spans[0].startMs)
        assertEquals(14_000L, spans[0].endMs)
        assertEquals(19_000L, spans[1].startMs)
        assertEquals(44_000L, spans[1].endMs)
        assertEquals(50_000L, spans[2].startMs)
        assertEquals(72_000L, spans[2].endMs)

        val commentsJson = """
            [
              {"id":"c1","author":"Alice","text":"Low likes comment","likes":5},
              {"id":"c2","author":"Bob","text":"Top comment","likes":999},
              {"id":"c3","author":"Carol","text":"Second best","likes":250},
              {"id":"c4","author":"Long","text":"${"x".repeat(150)}","likes":9999},
              {"id":"c5","author":"Empty","text":"   ","likes":500}
            ]
        """.trimIndent()
        val parsed = LyricsQuietPlanner.parseHotComments(commentsJson)
        assertEquals(3, parsed.size)
        assertEquals("c2", parsed[0].id)
        assertEquals("c3", parsed[1].id)
        assertEquals("c1", parsed[2].id)

        // Before intro lead (500ms < 800ms) -> null
        assertNull(LyricsQuietPlanner.pickAt(spans, parsed, 500L))
        // Inside intro slot 0 -> c2
        val introPick = LyricsQuietPlanner.pickAt(spans, parsed, 3_000L)
        assertEquals("c2", introPick?.comment?.id)
        // Inside intro slot 1 (after 10s -> 10_800ms) -> c3
        val introSlot2 = LyricsQuietPlanner.pickAt(spans, parsed, 11_000L)
        assertEquals("c3", introSlot2?.comment?.id)
        // During active vocal section (15s) -> null
        assertNull(LyricsQuietPlanner.pickAt(spans, parsed, 15_000L))
        // Mid-interlude continues rotating cumulatively instead of restarting at c2!
        val midPick = LyricsQuietPlanner.pickAt(spans, parsed, 22_000L)
        assertEquals("c1", midPick?.comment?.id)

        // Next boundary from vocal section points straight to mid-interlude visibleStartMs
        assertEquals(spans[1].visibleStartMs, LyricsQuietPlanner.nextBoundary(spans, parsed, 15_000L))
    }

    @Test
    fun instrumentalTrackWithoutLyricsBecomesSingleQuietSpanWhileUnsyncedIsExcluded() {
        val instSpans = LyricsQuietPlanner.computeQuietSpans(emptyList(), isUnsynced = false, durationMs = 120_000L)
        assertEquals(1, instSpans.size)
        assertEquals(0L, instSpans[0].startMs)
        assertEquals(120_000L, instSpans[0].endMs)

        val unsyncedLines = listOf(LyricLine("0", 0L, "Plain lyric", ""))
        assertTrue(LyricsQuietPlanner.computeQuietSpans(unsyncedLines, isUnsynced = true, durationMs = 120_000L).isEmpty())
    }
}

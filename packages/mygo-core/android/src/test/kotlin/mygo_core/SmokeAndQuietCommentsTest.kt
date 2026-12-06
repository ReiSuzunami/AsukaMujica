package mygo_core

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
}

package mygo_core

import mygo_core.ui.SeekbarSpec
import mygo_core.ui.WavySeekbarEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeekbarLogicTest {
    // ---- WavySeekbarEngine --------------------------------------------------------------------------

    private fun engine(durationMs: Long = 200_000L, positionMs: Long = 1_000L, playing: Boolean = false): WavySeekbarEngine =
        WavySeekbarEngine().apply {
            setDuration(durationMs)
            setPosition(positionMs, 0L)
            setPlaying(playing, 0L)
        }

    @Test
    fun seekbarInterpolatesWhilePlayingAndHoldsWhilePaused() {
        val e = engine(playing = true)
        assertEquals(1_000L, e.positionAt(0L))
        assertEquals(1_500L, e.positionAt(500L))
        assertEquals(1_999L, e.positionAt(999L))
        // A fresh snapshot rebases.
        e.setPosition(2_100L, 1_000L)
        assertEquals(2_300L, e.positionAt(1_200L))
        // Extrapolation is capped when snapshots stop arriving.
        assertEquals(2_100L + WavySeekbarEngine.MAX_EXTRAPOLATION_MS, e.positionAt(60_000L))

        // Pausing freezes where it was shown (no jump), and nothing advances.
        e.setPlaying(false, 1_400L)
        assertEquals(2_500L, e.positionAt(1_400L))
        assertEquals(2_500L, e.positionAt(9_000L))
        e.setPlaying(true, 10_000L)
        assertEquals(2_600L, e.positionAt(10_100L))
    }

    @Test
    fun seekbarClampsToDuration() {
        val e = engine(durationMs = 10_000L, positionMs = 9_800L, playing = true)
        assertEquals(10_000L, e.positionAt(1_000L))
        assertEquals(1f, e.fractionAt(1_000L))
        e.setPosition(-50L, 2_000L)
        assertEquals(0L, e.positionAt(2_000L))
        // Unknown duration: no fraction, but positions stay non-negative.
        val unknown = engine(durationMs = 0L, positionMs = 5_000L)
        assertEquals(0f, unknown.fractionAt(0L))
        assertEquals(5_000L, unknown.positionAt(0L))
        assertEquals(5_000L, engine(durationMs = 10_000L).msForFraction(0.5f))
        assertEquals(10_000L, engine(durationMs = 10_000L).msForFraction(7f))
    }

    @Test
    fun seekbarHoldsACommittedSeekUntilThePlayerLands() {
        val e = engine(playing = true)
        e.startDrag(50_000L)
        assertTrue(e.dragging)
        assertEquals(50_000L, e.positionAt(10L))
        e.updateDrag(60_000L)
        assertEquals(60_000L, e.commitDrag(100L))
        assertFalse(e.dragging)
        // A stale snapshot doesn't pull the thumb back.
        e.setPosition(1_200L, 200L)
        assertEquals(60_000L, e.positionAt(300L))
        // A snapshot within ±1.5 s of the target releases the hold.
        e.setPosition(59_000L, 400L)
        assertNull(e.pendingTargetMs)
        assertEquals(59_100L, e.positionAt(500L))
    }

    @Test
    fun seekbarHoldExpiresAfterTimeout() {
        val e = engine(playing = false)
        e.startDrag(80_000L)
        e.commitDrag(0L)
        e.setPosition(1_000L, 10L)
        assertEquals(80_000L, e.positionAt(WavySeekbarEngine.PENDING_HOLD_MS - 1))
        assertEquals(1_000L, e.positionAt(WavySeekbarEngine.PENDING_HOLD_MS))
        assertNull(e.pendingTargetMs)
    }

    @Test
    fun seekbarHoldExpiryIsTimedOnItsOwnWhileFramesStillRun() {
        // Paused, normal motion: the commit leaves the thickness animating back down
        // (frames still posted), yet the hold's expiry has its own deadline.
        val e = engine(playing = false)
        e.startDrag(80_000L)
        repeat(30) { e.step(16f) }
        assertEquals(1f, e.thickness)
        e.commitDrag(1_000L)
        assertTrue(e.needsFrames())
        assertEquals(WavySeekbarEngine.PENDING_HOLD_MS, e.pendingRemainingMs(1_000L))
        var t = 1_000L
        while (e.needsFrames()) {
            e.step(16f)
            t += 16L
        }
        assertTrue("frames settle before the hold ends", t < 1_000L + WavySeekbarEngine.PENDING_HOLD_MS)
        // Nothing animates any more and the player never moves: only the deadline redraws.
        assertEquals(1_000L + WavySeekbarEngine.PENDING_HOLD_MS - t, e.pendingRemainingMs(t))
        assertEquals(80_000L, e.positionAt(t))
        val deadline = t + e.pendingRemainingMs(t)!!
        assertEquals(1_000L, e.positionAt(deadline))
        assertNull(e.pendingRemainingMs(deadline))
        assertNull(e.pendingTargetMs)
        // A landed snapshot clears it early.
        e.commitDirect(50_000L, 10_000L)
        e.setPosition(50_200L, 10_100L)
        assertNull(e.pendingRemainingMs(10_100L))
    }

    @Test
    fun seekbarUnknownDurationCancelsADragUnderWay() {
        val e = engine(playing = true)
        e.startDrag(80_000L)
        assertFalse(e.setDuration(150_000L)) // a known duration keeps the drag
        assertTrue(e.dragging)
        assertTrue(e.setDuration(0L)) // the caller emits seekCancel
        assertFalse(e.dragging)
        assertEquals(0L, e.durationMs)
        assertFalse(e.setDuration(0L)) // nothing left to cancel
        assertFalse(e.setDuration(-5L))
        // Nothing to commit: a later ACTION_UP sees no drag.
        assertNull(e.pendingTargetMs)
        assertFalse(engine().setDuration(0L))
    }

    @Test
    fun seekbarTrackKeyChangeCancelsDragAndHold() {
        val e = engine(playing = true)
        e.setTrackKey("a")
        e.startDrag(30_000L)
        assertFalse(e.setTrackKey("a")) // unchanged: nothing happens
        assertTrue(e.dragging)
        assertTrue(e.setTrackKey("b")) // a drag was cancelled
        assertFalse(e.dragging)
        e.startDrag(40_000L)
        e.commitDrag(0L)
        assertFalse(e.setTrackKey("c"))
        assertNull(e.pendingTargetMs)
        // Cancel never commits.
        e.startDrag(70_000L)
        e.cancelDrag()
        assertNull(e.pendingTargetMs)
        assertFalse(e.dragging)
    }

    @Test
    fun seekbarFractionFromTouchHonorsRtl() {
        assertEquals(0.25f, WavySeekbarEngine.fractionFromX(35f, 10f, 100f, rtl = false), 1e-6f)
        assertEquals(0.75f, WavySeekbarEngine.fractionFromX(35f, 10f, 100f, rtl = true), 1e-6f)
        assertEquals(0f, WavySeekbarEngine.fractionFromX(-40f, 10f, 100f, rtl = false), 1e-6f)
        assertEquals(1f, WavySeekbarEngine.fractionFromX(-40f, 10f, 100f, rtl = true), 1e-6f)
        assertEquals(1f, WavySeekbarEngine.fractionFromX(500f, 10f, 100f, rtl = false), 1e-6f)
        assertEquals(0f, WavySeekbarEngine.fractionFromX(50f, 10f, 0f, rtl = false), 1e-6f)
    }

    @Test
    fun seekbarAmplitudeConverges() {
        val e = engine(playing = true)
        assertEquals(0f, e.amplitude)
        assertEquals(1f, e.targetAmplitude())
        e.step(WavySeekbarEngine.AMPLITUDE_TAU_MS)
        assertEquals(0.632f, e.amplitude, 0.01f) // one time constant: 1 - 1/e
        repeat(60) { e.step(16f) }
        assertEquals(1f, e.amplitude)
        assertTrue(e.needsFrames()) // playing: the wave and the position move

        // Dragging flattens the wave and thickens the track.
        e.startDrag(10_000L)
        assertEquals(0f, e.targetAmplitude())
        repeat(60) { e.step(16f) }
        assertEquals(0f, e.amplitude)
        assertEquals(1f, e.thickness)
        e.cancelDrag()

        // Paused and settled: no frames at all.
        e.setPlaying(false, 0L)
        repeat(60) { e.step(16f) }
        assertEquals(0f, e.amplitude)
        assertEquals(0f, e.thickness)
        assertFalse(e.needsFrames())
    }

    @Test
    fun seekbarReduceMotionSnapsWithoutAWave() {
        val e = engine(playing = true)
        repeat(60) { e.step(16f) }
        assertEquals(1f, e.amplitude)
        e.setReduceMotion(true)
        assertEquals(0f, e.amplitude) // instantly
        assertEquals(0f, e.targetAmplitude())
        e.step(16f)
        assertEquals(0f, e.amplitude)
        e.startDrag(5_000L)
        assertEquals(1f, e.thickness) // thickness snaps too
        e.cancelDrag()
        assertEquals(0f, e.thickness)
        val phase = e.phase
        e.step(500f)
        assertEquals(phase, e.phase) // no wave motion
    }

    @Test
    fun seekbarShortPlayedSegmentsStayStraight() {
        val min = 24f
        // Up to half the minimum: no wave at all (a crisp line, never a bent blob).
        assertEquals(0f, WavySeekbarEngine.waveScaleForLength(0f, min))
        assertEquals(0f, WavySeekbarEngine.waveScaleForLength(-5f, min))
        assertEquals(0f, WavySeekbarEngine.waveScaleForLength(12f, min))
        assertEquals(0f, WavySeekbarEngine.waveScaleForLength(Float.NaN, min))
        // Then a linear ramp to the full wave at the minimum.
        assertEquals(0.5f, WavySeekbarEngine.waveScaleForLength(18f, min), 1e-6f)
        assertEquals(0.25f, WavySeekbarEngine.waveScaleForLength(15f, min), 1e-6f)
        assertEquals(1f, WavySeekbarEngine.waveScaleForLength(24f, min))
        assertEquals(1f, WavySeekbarEngine.waveScaleForLength(500f, min))
        // Monotonic over the ramp.
        var last = -1f
        var px = 0f
        while (px <= 30f) {
            val k = WavySeekbarEngine.waveScaleForLength(px, min)
            assertTrue("$px", k >= last && k in 0f..1f)
            last = k
            px += 0.5f
        }
        // Scales with density (minimum in px), and a degenerate minimum never hides the wave.
        assertEquals(0f, WavySeekbarEngine.waveScaleForLength(30f, 72f))
        assertEquals(1f, WavySeekbarEngine.waveScaleForLength(72f, 72f))
        assertEquals(1f, WavySeekbarEngine.waveScaleForLength(3f, 0f))
    }

    // ---- M1.7: seekbar proportions ---------------------------------------------------------------------------

    @Test
    fun seekbarHasSleekMusicalProportions() {
        // The full 48dp accessibility touch target, the track centered in it.
        assertEquals(48f, SeekbarSpec.HEIGHT_DP)
        assertEquals(4f, SeekbarSpec.INSET_DP)
        // Resting → dragging.
        assertEquals(4.5f, SeekbarSpec.strokeDp(0f))
        assertEquals(8f, SeekbarSpec.strokeDp(1f))
        assertEquals(6.25f, SeekbarSpec.strokeDp(0.5f), 1e-6f)
        assertEquals(3.5f, SeekbarSpec.thumbWidthDp(0f))
        assertEquals(4f, SeekbarSpec.thumbWidthDp(1f))
        assertEquals(16f, SeekbarSpec.thumbHeightDp(0f))
        assertEquals(24f, SeekbarSpec.thumbHeightDp(1f))
        // Out-of-range thickness never overshoots.
        assertEquals(4.5f, SeekbarSpec.strokeDp(-1f))
        assertEquals(24f, SeekbarSpec.thumbHeightDp(2f))
        assertEquals(2.5f, SeekbarSpec.AMPLITUDE_DP)
        assertEquals(36f, SeekbarSpec.WAVELENGTH_DP)
        // The wave ramps in over 12dp..24dp of played track.
        assertEquals(0f, WavySeekbarEngine.waveScaleForLength(12f, SeekbarSpec.WAVE_MIN_LENGTH_DP))
        assertEquals(1f, WavySeekbarEngine.waveScaleForLength(24f, SeekbarSpec.WAVE_MIN_LENGTH_DP))
        // A 3dp gap from the thumb's edge (none without a thumb).
        assertEquals(1.75f + 3f, SeekbarSpec.gapFromCenterDp(0f, showThumb = true), 1e-6f)
        assertEquals(2f + 3f, SeekbarSpec.gapFromCenterDp(1f, showThumb = true), 1e-6f)
        assertEquals(0f, SeekbarSpec.gapFromCenterDp(1f, showThumb = false))
        // Everything (dragged thumb, widest stroke + wave) fits inside the touch area.
        val c = SeekbarSpec.HEIGHT_DP / 2
        assertTrue(c - SeekbarSpec.thumbHeightDp(1f) / 2 >= 0f)
        assertTrue(c + SeekbarSpec.thumbHeightDp(1f) / 2 <= SeekbarSpec.HEIGHT_DP)
        assertTrue(c - SeekbarSpec.AMPLITUDE_DP - SeekbarSpec.strokeDp(1f) / 2 >= 0f)
        assertTrue(c + SeekbarSpec.AMPLITUDE_DP + SeekbarSpec.strokeDp(1f) / 2 <= SeekbarSpec.HEIGHT_DP)
    }
}

package mygo_core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The seekbar's frame budget: a steady wave at most every 10 ms, passive half-pixel ticks without a wave. */
class SeekbarFrameThrottleTest {
    private fun engine(playing: Boolean, reduceMotion: Boolean = false, durationMs: Long = 200_000L) = WavySeekbarEngine().apply {
        setDuration(durationMs)
        setPosition(0L, 0L)
        setReduceMotion(reduceMotion)
        setPlaying(playing, 0L)
    }

    @Test
    fun reduceMotionPlaybackOnlyTicksPassively() {
        val e = engine(playing = true, reduceMotion = true)
        assertFalse(e.needsContinuousFrames()) // no wave, nothing transitions
        assertTrue(e.needsPassiveTicks()) // the thumb still creeps along
        assertTrue(e.needsFrames())
        // Paused: nothing at all.
        e.setPlaying(false, 10L)
        assertFalse(e.needsPassiveTicks())
        assertFalse(e.needsFrames())
        // Dragging or an unknown duration: no passive ticks either.
        val d = engine(playing = true, reduceMotion = true)
        d.startDrag(5_000L)
        assertFalse(d.needsPassiveTicks())
        assertFalse(engine(playing = true, reduceMotion = true, durationMs = 0L).needsPassiveTicks())
    }

    @Test
    fun wavingAndTransitionsNeedContinuousFrames() {
        val e = engine(playing = true)
        assertTrue(e.needsContinuousFrames()) // the amplitude ramps up
        assertFalse(e.steadyWave())
        repeat(80) { e.step(16f) }
        assertTrue(e.needsContinuousFrames()) // the wave keeps moving
        assertTrue(e.steadyWave())
        // A drag thickens (full rate), then the release thins back.
        e.startDrag(1_000L)
        assertFalse(e.steadyWave())
        repeat(80) { e.step(16f) }
        e.commitDrag(2_000L)
        assertFalse(e.steadyWave())
        // Paused: the amplitude ramps down at full rate, then frames stop.
        repeat(80) { e.step(16f) }
        e.setPlaying(false, 3_000L)
        assertFalse(e.steadyWave())
        repeat(80) { e.step(16f) }
        assertFalse(e.needsContinuousFrames())
        assertFalse(e.needsFrames())
    }

    @Test
    fun passiveTickWaitsForHalfAPixel() {
        // 200 s over 1000 px: 0.5 px every 100 ms.
        assertEquals(100L, WavySeekbarEngine.nextPassiveTickDelayMs(200_000L, 1000f))
        // A 10-minute track on 800 px: 375 ms.
        assertEquals(375L, WavySeekbarEngine.nextPassiveTickDelayMs(600_000L, 800f))
        // Clamped: a short clip never spins faster than 100 ms, a long mix waits at most 1 s.
        assertEquals(100L, WavySeekbarEngine.nextPassiveTickDelayMs(10_000L, 1000f))
        assertEquals(1000L, WavySeekbarEngine.nextPassiveTickDelayMs(10_800_000L, 500f))
        // Unknown duration or width: the slowest tick.
        assertEquals(1000L, WavySeekbarEngine.nextPassiveTickDelayMs(0L, 1000f))
        assertEquals(1000L, WavySeekbarEngine.nextPassiveTickDelayMs(200_000L, 0f))
        assertEquals(1000L, WavySeekbarEngine.nextPassiveTickDelayMs(200_000L, Float.NaN))
    }

    /** Drives the view's frame loop: frames every periodNs, drawn when [WavySeekbarEngine.frameDue]. */
    private fun run(e: WavySeekbarEngine, periodNs: Long, frames: Int): Int {
        var last = 0L
        var drawn = 0
        for (i in 1..frames) {
            val t = i * periodNs
            if (last != 0L && !WavySeekbarEngine.frameDue(e.steadyWave(), t - last)) continue
            e.step(if (last == 0L) 16f else ((t - last) / 1_000_000f).coerceIn(0f, 64f))
            last = t
            drawn++
        }
        return drawn
    }

    private fun steady() = engine(playing = true).apply { repeat(80) { step(16f) } }

    @Test
    fun steadyWaveDrawsAtSixtyHertzWithExactSpeed() {
        val period120 = 8_333_333L
        val period60 = 16_666_667L
        val fast = engine(playing = true).apply { repeat(80) { step(16f) } }
        val slow = engine(playing = true).apply { repeat(80) { step(16f) } }
        assertTrue(fast.steadyWave())
        val p0 = fast.phase
        // One second at 120 Hz: half the frames drawn, the phase advancing by the full 0.6 wavelengths.
        val drawn120 = run(fast, period120, 120)
        assertEquals(60, drawn120)
        // At 60 Hz every frame is drawn.
        val q0 = slow.phase
        assertEquals(60, run(slow, period60, 60))
        val adv120 = ((fast.phase - p0) + 1f) % 1f
        val adv60 = ((slow.phase - q0) + 1f) % 1f
        assertEquals(WavySeekbarEngine.WAVE_SPEED, adv120, 0.02f)
        assertEquals(adv60, adv120, 0.02f)
        // A transition (not steady) runs at the native rate.
        assertTrue(WavySeekbarEngine.frameDue(steadyWave = false, sinceLastDrawNanos = period120))
        assertFalse(WavySeekbarEngine.frameDue(steadyWave = true, sinceLastDrawNanos = period120))
        assertTrue(WavySeekbarEngine.frameDue(steadyWave = true, sinceLastDrawNanos = period60))
        assertEquals(10_000_000L, WavySeekbarEngine.WAVE_FRAME_INTERVAL_NANOS)
    }

    @Test
    fun steadyWaveKeepsNinetyHertzAndHalvesFasterDisplays() {
        val period90 = 11_111_111L
        val period144 = 6_944_444L
        // 90 Hz: every frame (no drop to 45 fps), at the same wave speed.
        val nine = steady()
        val n0 = nine.phase
        assertEquals(90, run(nine, period90, 90))
        assertEquals(WavySeekbarEngine.WAVE_SPEED, ((nine.phase - n0) + 1f) % 1f, 0.02f)
        assertTrue(WavySeekbarEngine.frameDue(steadyWave = true, sinceLastDrawNanos = period90))
        // 144 Hz: every other vsync, 72 fps.
        val fast = steady()
        val f0 = fast.phase
        assertEquals(72, run(fast, period144, 144))
        assertEquals(WavySeekbarEngine.WAVE_SPEED, ((fast.phase - f0) + 1f) % 1f, 0.02f)
        assertFalse(WavySeekbarEngine.frameDue(steadyWave = true, sinceLastDrawNanos = period144))
    }
}

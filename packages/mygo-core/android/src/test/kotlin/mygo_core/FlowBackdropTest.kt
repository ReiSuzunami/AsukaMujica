package mygo_core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random
import mygo_core.player.EnergyMeter
import mygo_core.player.EnergyTimeline
import mygo_core.player.PlayheadEnergy
import mygo_core.ui.AmbientBackdropMath
import mygo_core.ui.BeatPulse
import mygo_core.ui.FlowBackdropMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FlowBackdropTest {
    private val rate = 44_100

    /** Stereo 16-bit: 60 Hz thumps every beatMs, each fading over about 80 ms, over a quiet hum. */
    private fun kicks(ms: Int, beatMs: Int, gain: Double, fromMs: Int = 0): ByteBuffer {
        val n = rate * ms / 1000
        val b = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) {
            val t = i.toDouble() / rate + fromMs / 1000.0
            val since = t % (beatMs / 1000.0)
            val v = gain * (exp(-since / 0.08) * sin(2 * PI * 60 * since) + 0.02 * sin(2 * PI * 90 * t))
            val s = (v.coerceIn(-1.0, 1.0) * 32767).toInt().toShort()
            b.putShort(s).putShort(s)
        }
        b.flip()
        return b
    }

    private fun meter(timeline: EnergyTimeline) = EnergyMeter(timeline).apply { configure(rate, 2) }

    @Test
    fun levelsAreKeptByMediaTimeAfterASeek() {
        val tl = EnergyTimeline()
        val m = meter(tl)
        m.restart(30_000_000L)
        m.process(kicks(1_000, 500, 0.8), float = false, measure = true)
        assertNull(tl.levelAt(29_000_000L))
        val hit = tl.levelAt(30_030_000L)!!
        val lull = tl.levelAt(30_400_000L)!!
        assertTrue("hit=$hit lull=$lull", hit > 4 * lull)
        assertTrue(tl.levelAt(30_530_000L)!! > 4 * lull)
        // Past what the sink was given there is nothing to show.
        assertNull(tl.levelAt(31_500_000L))
        m.restart(5_000_000L)
        assertNull(tl.levelAt(30_030_000L))
    }

    @Test
    fun theClockRunsWhileNobodyWatches() {
        val tl = EnergyTimeline()
        val m = meter(tl)
        m.restart(0L)
        repeat(60) { m.process(kicks(1_000, 500, 0.8), float = false, measure = false) }
        assertNull(tl.levelAt(59_000_000L))
        m.process(kicks(1_000, 500, 0.8), float = false, measure = true)
        assertTrue(tl.levelAt(60_530_000L)!! > 4 * tl.levelAt(60_900_000L)!!)
    }

    @Test
    fun thePlayheadRunsSmoothlyBetweenCoarseReports() {
        val p = PlayheadEnergy()
        var last = p.advance(10_000L, 16f)
        for (i in 1..240) {
            val real = 10_000f + i * 16f
            val head = p.advance((real / 250).toLong() * 250L, 16f)
            assertTrue("steps on", head > last)
            assertTrue("i=$i head=$head real=$real", head - real in -60f..60f)
            last = head
        }
        // A seek is followed at once.
        assertEquals(90_000f, p.advance(90_000L, 16f), 0f)
    }

    /** The pulse over ms of kicks at a beat; returns (time, value) per 60 fps frame. */
    private fun pulseOver(beatMs: Int, gain: Double): List<Pair<Float, Float>> {
        val tl = EnergyTimeline()
        val m = meter(tl)
        m.restart(0L)
        m.process(kicks(9_000, beatMs, gain), float = false, measure = true)
        val p = BeatPulse()
        val out = ArrayList<Pair<Float, Float>>()
        var t = 0f
        while (t < 8_500f) {
            out += t to p.step(tl.levelAt(((t + BeatPulse.LEAD_MS) * 1000).toLong()), 1000f / 60)
            t += 1000f / 60
        }
        return out
    }

    @Test
    fun thePulsePeaksWithTheBeatAtAnyLoudness() {
        for (gain in doubleArrayOf(0.08, 0.3, 0.9)) {
            val run = pulseOver(500, gain)
            for (beat in 8..15) {
                val around = run.filter { it.first in beat * 500f - 100f..beat * 500f + 350f }
                val peak = around.maxByOrNull { it.second }!!
                assertTrue("gain=$gain beat=$beat peak=$peak", peak.second > 0.45f)
                // The thump itself crests a little after its onset; a frame early or three late reads as on the beat.
                assertTrue("gain=$gain late=${peak.first - beat * 500f}", peak.first - beat * 500f in -20f..60f)
                assertTrue("falls between beats", around.last().second < peak.second * 0.6f)
            }
        }
    }

    @Test
    fun silenceAndASteadyHumDoNotPulse() {
        val silent = BeatPulse()
        repeat(300) { assertEquals(0f, silent.step(0f, 16.7f), 0f) }
        val hum = BeatPulse()
        var most = 0f
        repeat(600) { i -> most = maxOf(most, hum.step(0.3f + 0.01f * sin(i * 0.9f), 16.7f)) }
        assertTrue("hum=$most", most < 0.15f)
        val gone = BeatPulse()
        gone.step(0.1f, 16f)
        repeat(6) { gone.step(0.5f, 16f) }
        assertTrue(gone.value > 0.3f)
        repeat(120) { gone.step(null, 16f) }
        assertEquals(0f, gone.value, 0f)
    }

    @Test
    fun aMixOfRedAndGreenStaysInsideTheCoversRange() {
        val r = FlowBackdropMath.range(intArrayOf(0xFFFF0000.toInt(), 0xFF009400.toInt()))
        assertEquals(0xFF000000.toInt(), r[0])
        assertEquals(0xFFFF9400.toInt(), r[1])
        val rnd = Random(3)
        repeat(200) {
            val px = IntArray(6) { rnd.nextInt() or (0xFF shl 24) }
            val range = FlowBackdropMath.range(px)
            var mixed = px[0]
            for (p in px) mixed = FlowBackdropMath.mix(mixed, p, rnd.nextFloat())
            for (s in intArrayOf(0, 8, 16)) {
                val v = (mixed ushr s) and 0xFF
                assertTrue(v >= ((range[0] ushr s) and 0xFF) - 1 && v <= ((range[1] ushr s) and 0xFF) + 1)
            }
        }
    }

    private fun surface(dark: Boolean): AmbientBackdropMath.Surface {
        val fg = if (dark) 0xFFE6E1E9.toInt() else 0xFF1D1B20.toInt()
        val fgVariant = if (dark) 0xFFCAC4CF.toInt() else 0xFF49454E.toInt()
        val bg = if (dark) 0xFF141218.toInt() else 0xFFFEF7FF.toInt()
        return AmbientBackdropMath.surface(bg, bg, 0xFF6750A4.toInt(), AmbientBackdropMath.tintAlpha(dark), AmbientBackdropMath.worstCaseTextRoles(dark, fg, fgVariant))
    }

    @Test
    fun everyCoverMixKeepsTheLyricsReadableThroughACoverChange() {
        val covers = listOf(
            intArrayOf(0xFFFF0000.toInt(), 0xFF009400.toInt()), intArrayOf(0xFFFFFFFF.toInt(), 0xFF000000.toInt()),
            intArrayOf(0xFFFFEB3B.toInt(), 0xFF1A237E.toInt()), intArrayOf(0xFF101010.toInt(), 0xFF202030.toInt()),
        )
        val rnd = Random(7)
        for (dark in listOf(true, false)) {
            val s = surface(dark)
            for (a in covers) for (b in covers) {
                val from = FlowBackdropMath.toned(a, dark)
                val to = FlowBackdropMath.toned(b, dark)
                val caps = FlowBackdropMath.capTable(FlowBackdropMath.range(from), FlowBackdropMath.range(to), s, FlowBackdropMath.maxAlpha(dark))
                for (t in floatArrayOf(0f, 0.3f, 0.5f, 0.9f, 1f)) {
                    val px = FlowBackdropMath.mix(
                        FlowBackdropMath.mix(from[0], from[1], rnd.nextFloat()), FlowBackdropMath.mix(to[0], to[1], rnd.nextFloat()), t,
                    )
                    val alpha = AmbientBackdropMath.crossfadeScaleAt(caps, t)
                    assertTrue("dark=$dark t=$t alpha=$alpha", AmbientBackdropMath.passes(s, intArrayOf(px), floatArrayOf(alpha)))
                }
            }
        }
    }

    @Test
    fun coversAtOddsWithTheThemeStillShow() {
        val white = intArrayOf(0xFFFFFFFF.toInt(), 0xFFD8D8E8.toInt())
        val black = intArrayOf(0xFF000000.toInt(), 0xFF301020.toInt())
        for ((dark, px) in listOf(true to white, false to black)) {
            val caps = FlowBackdropMath.capTable(null, FlowBackdropMath.range(FlowBackdropMath.toned(px, dark)), surface(dark), FlowBackdropMath.maxAlpha(dark))
            assertTrue("dark=$dark cap=${caps.last()}", caps.last() >= 0.28f)
        }
        assertNotNull(FlowBackdropMath.COPIES)
    }
}

package mygo_core.player

import java.nio.ByteBuffer
import java.util.WeakHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * One player's low-frequency energy against media time. The audio sink is fed well before the listener
 * hears it (its buffer holds a quarter of a second and more), so a level is kept with the moment of the
 * track it belongs to and read at the playhead, never "now". Written on the playback thread, read on the
 * main thread; a flush (a seek, another track) starts it over.
 */
internal class EnergyTimeline(private val capacity: Int = CAPACITY) {
    private val times = LongArray(capacity)
    private val levels = FloatArray(capacity)
    private var head = 0
    private var size = 0

    @Synchronized
    fun clear() {
        head = 0
        size = 0
    }

    /** A window's [level], centered at [timeUs] of the track; windows come in order. */
    @Synchronized
    fun add(timeUs: Long, level: Float) {
        times[head] = timeUs
        levels[head] = level
        head = (head + 1) % capacity
        if (size < capacity) size++
    }

    /** The level at [timeUs], between its two nearest windows; null when nothing recorded lies there. */
    @Synchronized
    fun levelAt(timeUs: Long): Float? {
        for (back in 1..size) {
            val i = Math.floorMod(head - back, capacity)
            val after = timeUs - times[i]
            if (after < 0) continue
            if (back == 1) return if (after <= MAX_GAP_US) levels[i] else null
            val n = (i + 1) % capacity
            val gap = times[n] - times[i]
            if (gap <= 0 || gap > MAX_GAP_US) return if (after <= MAX_GAP_US) levels[i] else null
            return levels[i] + (levels[n] - levels[i]) * (after.toFloat() / gap)
        }
        return null
    }

    companion object {
        /** About ten seconds of [EnergyMeter] windows: more than any sink buffers ahead. */
        const val CAPACITY = 512
        private const val MAX_GAP_US = 60_000L
        private val byPlayer = WeakHashMap<Any, EnergyTimeline>()

        /** Main thread, as [of]. */
        fun register(player: Any, timeline: EnergyTimeline) {
            byPlayer[player] = timeline
        }

        fun of(player: Any): EnergyTimeline? = byPlayer[player]
    }
}

/**
 * Follows the playing track's energy, one read per frame, on the main thread. The player's own position can
 * stand still for a quarter of a second between an audio output's reports, so the playhead runs on the frame
 * clock and is drawn to each new report; a jump (a seek, another track) is taken at once.
 */
internal class PlayheadEnergy {
    private var player: Any? = null
    private var reported = -1L
    private var headMs = 0f

    /**
     * The level [leadMs] ahead of what is being heard, [dtMs] after the last read; null when there is none to
     * follow (nothing loaded, a remote device playing, or audio from before anyone watched).
     */
    fun next(dtMs: Float, leadMs: Long): Float? {
        val svc = MyGoMediaSessionService.instance ?: return null
        if (svc.remotes.remote != null || svc.loader.current == null) return null
        val exo = svc.exo
        if (exo !== player) {
            player = exo
            reported = -1L
        }
        val head = advance(exo.currentPosition, dtMs)
        return EnergyTimeline.of(exo)?.levelAt(((head + leadMs) * 1000f).toLong())
    }

    /** The playhead [dtMs] on, given the player's latest [positionMs]. */
    fun advance(positionMs: Long, dtMs: Float): Float {
        val first = reported < 0
        val expected = headMs + dtMs
        val off = positionMs - expected
        headMs = when {
            first || abs(off) > MAX_DRIFT_MS -> positionMs.toFloat()
            positionMs == reported -> expected
            else -> expected + off * PULL
        }
        reported = positionMs
        return headMs
    }

    private companion object {
        const val MAX_DRIFT_MS = 400f
        const val PULL = 0.12f
    }
}

/**
 * PCM to [EnergyTimeline]: the kick and bass band's level in [WINDOW_MS] windows. Frames are counted even
 * while nobody watches ([measure] false), so the clock is right for whoever starts mid-track; only the
 * filtering is skipped. Playback thread only.
 */
internal class EnergyMeter(private val timeline: EnergyTimeline) {
    private var rate = 44_100
    private var channels = 2
    private var baseUs = 0L
    private var frames = 0L
    private var alpha = 0f
    private var lp1 = 0f
    private var lp2 = 0f
    private var sum = 0.0
    private var count = 0

    fun configure(sampleRateHz: Int, channelCount: Int) {
        rate = sampleRateHz.coerceAtLeast(8_000)
        channels = channelCount.coerceAtLeast(1)
        val rc = 1.0 / (2.0 * PI * CUTOFF_HZ)
        val dt = 1.0 / rate
        alpha = (dt / (rc + dt)).toFloat()
    }

    /** The stream starts over at [positionUs] of the track. */
    fun restart(positionUs: Long) {
        timeline.clear()
        baseUs = positionUs
        frames = 0
        dropWindow()
    }

    private fun dropWindow() {
        sum = 0.0
        count = 0
        lp1 = 0f
        lp2 = 0f
    }

    /** Takes in interleaved PCM (16-bit, or float) without moving [buf]'s position. */
    fun process(buf: ByteBuffer, float: Boolean, measure: Boolean) {
        val sampleBytes = if (float) 4 else 2
        val frameBytes = channels * sampleBytes
        val total = buf.remaining() / frameBytes
        if (!measure) {
            frames += total
            if (count > 0) dropWindow()
            return
        }
        val window = rate * WINDOW_MS / 1000
        val start = buf.position()
        for (f in 0 until total) {
            val at = start + f * frameBytes
            var mono = 0f
            for (c in 0 until channels) {
                mono += if (float) buf.getFloat(at + c * 4).coerceIn(-1f, 1f) else buf.getShort(at + c * 2) / 32768f
            }
            lp1 += alpha * (mono / channels - lp1)
            lp2 += alpha * (lp1 - lp2)
            sum += (lp2 * lp2).toDouble()
            frames++
            if (++count >= window) {
                timeline.add(baseUs + (frames - window / 2) * 1_000_000L / rate, sqrt(sum / count).toFloat())
                sum = 0.0
                count = 0
            }
        }
    }

    companion object {
        const val WINDOW_MS = 20
        private const val CUTOFF_HZ = 140.0
    }
}

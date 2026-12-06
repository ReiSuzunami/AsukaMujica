package mygo_core.ui

import android.view.View
import kotlin.math.abs
import kotlin.math.max
import mygo_core.MyGoWavySeekbar
import mygo_core.MyGoWavySeekbarEvents

/**
 * The seekbar's proportions (dp) as plain JVM code: a sleek 4.5dp track
 * (8dp while dragging) whose played part waves 2.5dp over a 36dp wavelength,
 * a 3.5×16dp pill thumb (4×24dp while dragging) with a 3dp gap either side,
 * centered in a full 48dp touch target.
 */
object SeekbarSpec {
    /** The intrinsic height: the 48dp accessibility touch target (the track is centered in it). */
    const val HEIGHT_DP = 48f
    const val INSET_DP = 4f
    const val TRACK_DP = 4.5f
    const val TRACK_DRAG_DP = 8f
    const val AMPLITUDE_DP = 2.5f
    const val WAVELENGTH_DP = 36f
    /** Played segments shorter than half of this stay straight, ramping to the full wave at it. */
    const val WAVE_MIN_LENGTH_DP = 24f
    const val THUMB_W_DP = 3.5f
    const val THUMB_W_DRAG_DP = 4f
    const val THUMB_H_DP = 16f
    const val THUMB_H_DRAG_DP = 24f
    const val THUMB_GAP_DP = 3f

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t.coerceIn(0f, 1f)

    /** For a drag thickness 0..1 (the engine's): the track's stroke and the thumb's size. */
    fun strokeDp(thickness: Float): Float = lerp(TRACK_DP, TRACK_DRAG_DP, thickness)
    fun thumbWidthDp(thickness: Float): Float = lerp(THUMB_W_DP, THUMB_W_DRAG_DP, thickness)
    fun thumbHeightDp(thickness: Float): Float = lerp(THUMB_H_DP, THUMB_H_DRAG_DP, thickness)

    /** From the thumb's center to where the track's round cap ends on either side. */
    fun gapFromCenterDp(thickness: Float, showThumb: Boolean): Float =
        if (showThumb) thumbWidthDp(thickness) / 2f + THUMB_GAP_DP else 0f
}

/**
 * The seekbar's state, as plain JVM code driven by explicit timestamps (ms):
 *
 * - the shown position: Media3's ~1 s snapshots, extrapolated while playing
 *   (clamped to the duration, at most [MAX_EXTRAPOLATION_MS] past a snapshot);
 * - a drag, and after its commit a held preview of the target until a
 *   snapshot lands within [PENDING_MATCH_MS] of it or [PENDING_HOLD_MS] pass;
 * - a new [trackKey] cancels both;
 * - the wave's amplitude (1 while playing, not dragging and motion allowed,
 *   else 0) and the track's thickness (1 while dragging), each converging
 *   exponentially (instantly under reduce motion), and the wave's phase.
 */
class WavySeekbarEngine {
    companion object {
        const val PENDING_HOLD_MS = 1500L
        const val PENDING_MATCH_MS = 1500L
        const val MAX_EXTRAPOLATION_MS = 3000L
        const val AMPLITUDE_TAU_MS = 110f
        const val THICKNESS_TAU_MS = 70f
        /** Wave phase speed, in wavelengths per second. */
        const val WAVE_SPEED = 0.6f
        const val EPS = 0.005f
        /** A steady wave redraws at most every 10 ms: 60 Hz at 60/120 Hz, 90 at 90 Hz, 72 at 144 Hz. */
        const val WAVE_FRAME_INTERVAL_NANOS = 10_000_000L
        /** A still track's passive ticks: as often as the thumb moves half a px, within these bounds (ms). */
        const val PASSIVE_TICK_MIN_MS = 100L
        const val PASSIVE_TICK_MAX_MS = 1000L

        /**
         * The delay until a playing thumb on a trackWidthPx track of a
         * durationMs track has moved half a pixel, within
         * [PASSIVE_TICK_MIN_MS]..[PASSIVE_TICK_MAX_MS] (the longest for an
         * unknown duration or width).
         */
        fun nextPassiveTickDelayMs(durationMs: Long, trackWidthPx: Float): Long {
            if (durationMs <= 0L || trackWidthPx.isNaN() || trackWidthPx <= 0f) return PASSIVE_TICK_MAX_MS
            return (durationMs * 0.5 / trackWidthPx).toLong().coerceIn(PASSIVE_TICK_MIN_MS, PASSIVE_TICK_MAX_MS)
        }

        /**
         * Whether a frame sinceLastDrawNanos after the last drawn one is
         * drawn: always while something transitions, at most ~60 Hz for a
         * steady wave (the skipped time is carried into the next step).
         */
        fun frameDue(steadyWave: Boolean, sinceLastDrawNanos: Long): Boolean =
            !steadyWave || sinceLastDrawNanos >= WAVE_FRAME_INTERVAL_NANOS

        /** A touch's fraction along the track (mirrored in RTL), clamped to 0..1. */
        fun fractionFromX(x: Float, trackStart: Float, trackWidth: Float, rtl: Boolean): Float {
            if (trackWidth <= 0f) return 0f
            val f = ((x - trackStart) / trackWidth).coerceIn(0f, 1f)
            return if (rtl) 1f - f else f
        }

        /**
         * How much of the wave a played segment segmentPx long may carry: none
         * up to half of minWavePx (a short segment stays a crisp straight
         * line, never a bent blob), ramping linearly to the full wave at
         * minWavePx.
         */
        fun waveScaleForLength(segmentPx: Float, minWavePx: Float): Float {
            if (minWavePx <= 0f) return 1f
            val half = minWavePx * 0.5f
            if (segmentPx.isNaN() || segmentPx <= half) return 0f
            return ((segmentPx - half) / half).coerceIn(0f, 1f)
        }
    }

    var durationMs: Long = 0L
        private set
    var playing: Boolean = false
        private set
    var reduceMotion: Boolean = false
        private set
    var trackKey: String = ""
        private set
    var dragging: Boolean = false
        private set
    var dragPositionMs: Long = 0L
        private set
    var pendingTargetMs: Long? = null
        private set
    private var pendingSince = 0L
    private var snapshotMs = 0L
    private var snapshotAt = 0L

    var amplitude: Float = 0f
        private set
    var thickness: Float = 0f
        private set
    /** Wave phase in wavelengths (0..1). */
    var phase: Float = 0f
        private set

    private fun clampToDuration(ms: Long): Long = if (durationMs > 0) ms.coerceIn(0L, durationMs) else max(0L, ms)

    /**
     * A new duration; an unknown one (<= 0) cancels a drag under way (nothing
     * could be committed: the target would be 0). Whether a drag was cancelled.
     */
    fun setDuration(ms: Long): Boolean {
        durationMs = max(0L, ms)
        if (durationMs > 0L || !dragging) return false
        cancelDrag()
        return true
    }

    fun setPosition(ms: Long, now: Long) {
        snapshotMs = max(0L, ms)
        snapshotAt = now
        val pending = pendingTargetMs
        if (pending != null && abs(ms - pending) <= PENDING_MATCH_MS) pendingTargetMs = null
    }

    fun setPlaying(value: Boolean, now: Long) {
        if (value == playing) return
        // Rebase so the shown position doesn't jump when extrapolation starts or stops.
        snapshotMs = basePosition(now)
        snapshotAt = now
        playing = value
    }

    fun setReduceMotion(value: Boolean) {
        reduceMotion = value
        if (value) {
            amplitude = targetAmplitude()
            thickness = targetThickness()
        }
    }

    /** A new track: cancels a drag and the pending preview; whether a drag was cancelled. */
    fun setTrackKey(key: String): Boolean {
        if (key == trackKey) return false
        trackKey = key
        pendingTargetMs = null
        val wasDragging = dragging
        cancelDrag()
        return wasDragging
    }

    private fun basePosition(now: Long): Long {
        val elapsed = if (playing) (now - snapshotAt).coerceIn(0L, MAX_EXTRAPOLATION_MS) else 0L
        return clampToDuration(snapshotMs + elapsed)
    }

    /** How long the committed preview is still held after now (null: none held). */
    fun pendingRemainingMs(now: Long): Long? {
        if (!pendingActive(now)) return null
        return (PENDING_HOLD_MS - (now - pendingSince)).coerceIn(1L, PENDING_HOLD_MS)
    }

    /** Whether the committed preview is still held at now (an expired one is dropped). */
    fun pendingActive(now: Long): Boolean {
        if (pendingTargetMs == null) return false
        if (now - pendingSince >= PENDING_HOLD_MS) {
            pendingTargetMs = null
            return false
        }
        return true
    }

    /** The position shown at now. */
    fun positionAt(now: Long): Long = when {
        dragging -> dragPositionMs
        pendingActive(now) -> clampToDuration(pendingTargetMs ?: 0L)
        else -> basePosition(now)
    }

    fun fractionAt(now: Long): Float =
        if (durationMs <= 0) 0f else (positionAt(now).toDouble() / durationMs).toFloat().coerceIn(0f, 1f)

    fun msForFraction(f: Float): Long = (durationMs * f.coerceIn(0f, 1f).toDouble()).toLong()

    fun startDrag(ms: Long) {
        dragging = true
        dragPositionMs = clampToDuration(ms)
        if (reduceMotion) setReduceMotion(true)
    }

    fun updateDrag(ms: Long) {
        if (dragging) dragPositionMs = clampToDuration(ms)
    }

    /** Ends a drag with a commit: the target, held as a preview until Media3 catches up. */
    fun commitDrag(now: Long): Long {
        val target = dragPositionMs
        dragging = false
        pendingTargetMs = target
        pendingSince = now
        if (reduceMotion) setReduceMotion(true)
        return target
    }

    /** A one-shot seek (accessibility): held like a drag's commit. */
    fun commitDirect(ms: Long, now: Long): Long {
        val target = clampToDuration(ms)
        pendingTargetMs = target
        pendingSince = now
        return target
    }

    fun cancelDrag() {
        dragging = false
        if (reduceMotion) setReduceMotion(true)
    }

    fun targetAmplitude(): Float = if (playing && !reduceMotion && !dragging) 1f else 0f
    fun targetThickness(): Float = if (dragging) 1f else 0f

    /** Advances the animations by dtMs. */
    fun step(dtMs: Float) {
        if (reduceMotion) {
            amplitude = targetAmplitude()
            thickness = targetThickness()
        } else {
            amplitude = AlbumColorMath.approach(amplitude, targetAmplitude(), dtMs, AMPLITUDE_TAU_MS, EPS)
            thickness = AlbumColorMath.approach(thickness, targetThickness(), dtMs, THICKNESS_TAU_MS, EPS)
        }
        if (amplitude > 0f) phase = (phase + WAVE_SPEED * dtMs / 1000f) % 1f
    }

    /** Whether the next frame changes anything (otherwise frames stop: zero idle work). */
    fun needsFrames(): Boolean = needsContinuousFrames() || needsPassiveTicks()

    /** Whether something animates every frame: the wave, or a thickness / amplitude transition. */
    fun needsContinuousFrames(): Boolean =
        amplitude > EPS || abs(amplitude - targetAmplitude()) > EPS || abs(thickness - targetThickness()) > EPS

    /** Only the thumb creeps along (no wave, e.g. reduce motion): a redraw each half pixel is enough. */
    fun needsPassiveTicks(): Boolean = playing && !dragging && durationMs > 0

    /** The wave at rest at full amplitude, no transition under way: ~60 Hz is enough. */
    fun steadyWave(): Boolean =
        amplitude >= 1f - EPS && abs(amplitude - targetAmplitude()) <= EPS && abs(thickness - targetThickness()) <= EPS
}

internal fun formatTime(ms: Long): String {
    val total = max(0L, ms) / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    val ss = if (s < 10) "0$s" else "$s"
    return if (h > 0) "$h:${if (m < 10) "0$m" else "$m"}:$ss" else "$m:$ss"
}

internal class MyGoWavySeekbarImpl(events: MyGoWavySeekbarEvents) : MyGoWavySeekbar {
    private val bar = WavySeekbarView(events.context, events)
    override val view: View get() = bar
    override fun setPositionMs(value: Long) = bar.setPositionMs(value)
    override fun setDurationMs(value: Long) = bar.setDurationMs(value)
    override fun setPlaying(value: Boolean) = bar.setPlaying(value)
    override fun setCanSeek(value: Boolean) = bar.setCanSeek(value)
    override fun setReduceMotion(value: Boolean) = bar.setReduceMotion(value)
    override fun setActiveColor(value: String) = bar.setColors(active = value)
    override fun setInactiveColor(value: String) = bar.setColors(inactive = value)
    override fun setThumbColor(value: String) = bar.setColors(thumb = value)
    override fun setTrackKey(value: String) = bar.setTrackKey(value)
    override fun setSeekbarStyle(value: String) = bar.setSeekbarStyle(value)
}

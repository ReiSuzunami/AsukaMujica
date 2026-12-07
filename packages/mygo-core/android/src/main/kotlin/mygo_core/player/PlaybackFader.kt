package mygo_core.player

import android.os.Handler
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Deferred
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure JVM-testable fade & crossfade curves matching upstream `egoist/mygo-music`
 * (`internal/player/fade.go` cosine S-curve for play/pause fades) plus equal-power
 * curves for track-to-track crossfades so perceived loudness never dips mid-overlap.
 */
object FadeCurves {
    const val PLAY_FADE_IN_MS = 260L
    const val PAUSE_FADE_OUT_MS = 160L
    const val MANUAL_CROSSFADE_CAP_MS = 1_500L
    const val MAX_CROSSFADE_MS = 10_000L

    /** Smooth S-curve cosine interpolation between [from] and [to] at [progress] in 0..1. */
    fun cosineRamp(from: Float, to: Float, progress: Float): Float {
        val t = progress.coerceIn(0f, 1f)
        val eased = (0.5 - 0.5 * cos(PI * t)).toFloat()
        return from + (to - from) * eased
    }

    /** Equal-power fade-out (1 -> 0): `cos(t * pi/2)`. */
    fun equalPowerOut(progress: Float): Float =
        cos(progress.coerceIn(0f, 1f) * (PI * 0.5)).toFloat().coerceIn(0f, 1f)

    /** Equal-power fade-in (0 -> 1): `sin(t * pi/2)`. */
    fun equalPowerIn(progress: Float): Float =
        sin(progress.coerceIn(0f, 1f) * (PI * 0.5)).toFloat().coerceIn(0f, 1f)

    /** Clamps user crossfade duration (ms): 0 disables crossfade, max 10s. */
    fun clampCrossfadeMs(ms: Long): Long = ms.coerceIn(0L, MAX_CROSSFADE_MS)
}

/** Pure JVM-testable trigger policy for auto-next crossfade pre-resolution and hand-off. */
internal object CrossfadePolicy {
    const val PRELOAD_LEAD_MS = 3_000L
    const val MIN_TRACK_DURATION_MULTIPLIER = 3L

    enum class Action { NONE, PRELOAD, TRIGGER }

    fun evaluate(
        crossfadeMs: Long,
        durationMs: Long,
        positionMs: Long,
        playing: Boolean,
        remoteMode: Boolean,
        hasNextTrack: Boolean,
        standbyReady: Boolean,
        desiredPlaying: Boolean = true,
    ): Action {
        if (crossfadeMs <= 0L || !playing || !desiredPlaying || remoteMode || !hasNextTrack) return Action.NONE
        if (durationMs <= 0L || durationMs < crossfadeMs * MIN_TRACK_DURATION_MULTIPLIER) return Action.NONE
        val remaining = (durationMs - positionMs).coerceAtLeast(0L)
        if (standbyReady && remaining <= crossfadeMs) return Action.TRIGGER
        if (remaining <= crossfadeMs + PRELOAD_LEAD_MS) return Action.PRELOAD
        return Action.NONE
    }

    /**
     * Exact milliseconds until the next background crossfade milestone (PRELOAD or TRIGGER),
     * or null when no timer is needed (crossfade off, paused, remote, no next track, short
     * or unknown duration, or preload already in-flight/failed awaiting its own callback).
     */
    fun nextWakeDelayMs(
        crossfadeMs: Long,
        durationMs: Long,
        positionMs: Long,
        playing: Boolean,
        remoteMode: Boolean,
        hasNextTrack: Boolean,
        preloadStarted: Boolean,
        standbyReady: Boolean,
        desiredPlaying: Boolean = true,
    ): Long? {
        if (crossfadeMs <= 0L || !playing || !desiredPlaying || remoteMode || !hasNextTrack) return null
        if (durationMs <= 0L || durationMs < crossfadeMs * MIN_TRACK_DURATION_MULTIPLIER) return null
        val remaining = (durationMs - positionMs).coerceAtLeast(0L)
        if (!preloadStarted) return (remaining - (crossfadeMs + PRELOAD_LEAD_MS)).coerceAtLeast(0L)
        if (standbyReady) return (remaining - crossfadeMs).coerceAtLeast(0L)
        return null
    }
}

/**
 * Main-thread volume gain ramp (~60 Hz stepping) for one playback deck.
 * Supports both cosine play/pause fades and equal-power crossfade ramps.
 */
internal class DeckGainRamp(
    private val handler: Handler,
    private val nowMs: () -> Long = SystemClock::uptimeMillis,
    private val onLevel: (Float) -> Unit,
) {
    enum class Curve { COSINE, EQUAL_POWER_IN, EQUAL_POWER_OUT }

    var level: Float = 1f
        private set
    private var running = false
    private var startLevel = 1f
    private var targetLevel = 1f
    private var startMs = 0L
    private var durationMs = 0L
    private var curve = Curve.COSINE
    private var onComplete: (() -> Unit)? = null

    private val step = object : Runnable {
        override fun run() {
            if (!running) return
            val elapsed = (nowMs() - startMs).coerceAtLeast(0L)
            val progress = if (durationMs <= 0L) 1f else (elapsed.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
            level = when (curve) {
                Curve.COSINE -> FadeCurves.cosineRamp(startLevel, targetLevel, progress)
                Curve.EQUAL_POWER_IN -> startLevel + (targetLevel - startLevel) * FadeCurves.equalPowerIn(progress)
                Curve.EQUAL_POWER_OUT -> targetLevel + (startLevel - targetLevel) * FadeCurves.equalPowerOut(progress)
            }
            onLevel(level)
            if (progress >= 1f) {
                running = false
                val done = onComplete
                onComplete = null
                done?.invoke()
            } else {
                handler.postDelayed(this, FRAME_MS)
            }
        }
    }

    /** Immediately sets [value] and cancels any in-flight ramp (never fires old onComplete). */
    fun snap(value: Float) {
        cancel()
        level = value.coerceIn(0f, 1f)
        onLevel(level)
    }

    /** Starts a ramp from [from] (or current [level]) to [to] over [durationMs]. */
    fun start(
        from: Float = level,
        to: Float,
        durationMs: Long,
        curve: Curve = Curve.COSINE,
        onComplete: (() -> Unit)? = null,
    ) {
        cancel()
        val f = from.coerceIn(0f, 1f)
        val t = to.coerceIn(0f, 1f)
        if (durationMs <= 0L || f == t) {
            level = t
            onLevel(level)
            onComplete?.invoke()
            return
        }
        startLevel = f
        targetLevel = t
        this.durationMs = durationMs
        this.curve = curve
        this.onComplete = onComplete
        startMs = nowMs()
        level = f
        running = true
        onLevel(level)
        handler.postDelayed(step, FRAME_MS)
    }

    fun isRunning(): Boolean = running

    fun cancel() {
        running = false
        onComplete = null
        handler.removeCallbacks(step)
    }

    private companion object {
        const val FRAME_MS = 16L
    }
}

/** Outgoing deck fading to silence during a manual skip or auto-next crossfade. */
internal class RetiringDeck(
    val pluginId: String,
    val downloadId: String,
    val player: ExoPlayer,
    val relayInstanceId: Long?,
    val offlineTreeUri: String?,
    val normScale: Float,
    val loudness: DeckLoudnessEffect,
    val ramp: DeckGainRamp,
    var heldSessionPluginId: String? = null,
    var released: Boolean = false,
)

/** Pre-buffered next-track deck waiting to take over at the auto-next crossfade boundary. */
internal class StandbyDeck(
    val loaded: Loaded,
    val player: ExoPlayer,
    val item: MediaItem,
    val lateArtwork: Deferred<String?>?,
    var heldSessionPluginId: String?,
    var ready: Boolean = false,
    var failed: Boolean = false,
)

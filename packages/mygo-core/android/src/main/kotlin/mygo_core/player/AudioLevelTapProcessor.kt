package mygo_core.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sqrt
import mygo_core.runtime.TrackDownloader

/**
 * Lock-free audio bass energy bridge between ExoPlayer's [AudioLevelTapProcessor]
 * and the Smoke Comet seekbar UI. Zero RECORD_AUDIO permission required: PCM is
 * tapped directly inside ExoPlayer's AudioSink only while a smoke seekbar is live.
 */
object AudioEnergyTap {
    private val observers = AtomicInteger(0)

    @Volatile
    var bassLevel: Float = 0f
        internal set

    fun addObserver() {
        observers.incrementAndGet()
    }

    fun removeObserver() {
        val next = observers.decrementAndGet().coerceAtLeast(0)
        if (next == 0) {
            observers.set(0)
            bassLevel = 0f
        }
    }

    fun hasObservers(): Boolean = observers.get() > 0

    fun reset() {
        bassLevel = 0f
    }
}

/**
 * Pure JVM-testable low-pass bass energy estimator: filters mono-summed PCM around
 * 180 Hz (strided every 4 frames for minimal CPU), shapes RMS perceptually into
 * 0..1 with fast attack and smooth release to drive the smoke comet head glow.
 */
internal class BassEnergyEstimator(
    private val sampleRateHz: Int = 44_100,
    private val channels: Int = 2,
) {
    private var lpState = 0f
    private var smoothed = 0f

    private val lpAlpha: Float = run {
        val effRate = (sampleRateHz.coerceAtLeast(8_000) / STRIDE).toFloat()
        val rc = (1.0 / (2.0 * PI * CUTOFF_HZ)).toFloat()
        val dt = 1f / effRate
        (dt / (rc + dt)).coerceIn(0.02f, 0.95f)
    }

    fun reset() {
        lpState = 0f
        smoothed = 0f
    }

    /** Processes interleaved 16-bit little-endian PCM from [buf] without mutating its position. */
    fun processPcm16(buf: ByteBuffer): Float {
        val start = buf.position()
        val end = buf.limit()
        val ch = channels.coerceAtLeast(1)
        val frameBytes = ch * 2
        val totalFrames = (end - start) / frameBytes
        if (totalFrames <= 0) return smoothed

        var sumSq = 0.0
        var count = 0
        var f = 0
        while (f < totalFrames) {
            val base = start + f * frameBytes
            var mono = 0f
            for (c in 0 until ch) {
                mono += buf.getShort(base + c * 2).toFloat() / 32768f
            }
            mono /= ch
            lpState += lpAlpha * (mono - lpState)
            val bass = lpState
            sumSq += (bass * bass).toDouble()
            count++
            f += STRIDE
        }
        return finishBlock(sumSq, count)
    }

    /** Processes interleaved 32-bit float PCM from [buf] without mutating its position. */
    fun processPcmFloat(buf: ByteBuffer): Float {
        val start = buf.position()
        val end = buf.limit()
        val ch = channels.coerceAtLeast(1)
        val frameBytes = ch * 4
        val totalFrames = (end - start) / frameBytes
        if (totalFrames <= 0) return smoothed

        var sumSq = 0.0
        var count = 0
        var f = 0
        while (f < totalFrames) {
            val base = start + f * frameBytes
            var mono = 0f
            for (c in 0 until ch) {
                mono += buf.getFloat(base + c * 4).coerceIn(-1f, 1f)
            }
            mono /= ch
            lpState += lpAlpha * (mono - lpState)
            val bass = lpState
            sumSq += (bass * bass).toDouble()
            count++
            f += STRIDE
        }
        return finishBlock(sumSq, count)
    }

    private fun finishBlock(sumSq: Double, count: Int): Float {
        if (count <= 0) return smoothed
        val rms = sqrt(sumSq / count).toFloat()
        // Perceptual boost so typical pop/rock bass registers cleanly around 0.25..0.95.
        val raw = sqrt((rms * GAIN).coerceIn(0f, 1f))
        val coeff = if (raw > smoothed) ATTACK else RELEASE
        smoothed += (raw - smoothed) * coeff
        if (smoothed < 0.004f) smoothed = 0f
        return smoothed.coerceIn(0f, 1f)
    }

    companion object {
        private const val STRIDE = 4
        private const val CUTOFF_HZ = 180.0
        private const val GAIN = 3.2f
        private const val ATTACK = 0.42f
        private const val RELEASE = 0.16f
    }
}

/**
 * Passthrough ExoPlayer [BaseAudioProcessor] that taps decoded PCM bass energy
 * into [AudioEnergyTap] only while this player is primary and something watches it (a smoke
 * seekbar, the lyrics stage's backdrop), and into [timeline] by media time.
 */
@OptIn(UnstableApi::class)
internal class AudioLevelTapProcessor(
    private val isPrimary: () -> Boolean,
) : BaseAudioProcessor() {
    /** This player's energy by media time, kept for whichever player is primary by the time it is heard. */
    val timeline = EnergyTimeline()
    private val meter = EnergyMeter(timeline)
    private var estimator = BassEnergyEstimator()
    private var encoding = C.ENCODING_INVALID

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val enc = inputAudioFormat.encoding
        if (enc != C.ENCODING_PCM_16BIT && enc != C.ENCODING_PCM_FLOAT) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        encoding = enc
        estimator = BassEnergyEstimator(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        meter.configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        meter.process(inputBuffer, float = encoding == C.ENCODING_PCM_FLOAT, measure = AudioEnergyTap.hasObservers())
        if (isPrimary() && AudioEnergyTap.hasObservers()) {
            val level = when (encoding) {
                C.ENCODING_PCM_16BIT -> estimator.processPcm16(inputBuffer)
                C.ENCODING_PCM_FLOAT -> estimator.processPcmFloat(inputBuffer)
                else -> 0f
            }
            AudioEnergyTap.bassLevel = level
        }
        // Media3 DefaultAudioSink reuses inputBuffer on subsequent calls and may drain output
        // partially, so replaceOutputBuffer copy is required for buffer safety; all PCM math
        // above is strictly skipped whenever no Smoke seekbar observer is attached.
        val out = replaceOutputBuffer(remaining)
        out.put(inputBuffer)
        out.flip()
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        estimator.reset()
        meter.restart(streamMetadata.positionOffsetUs)
        if (isPrimary()) AudioEnergyTap.bassLevel = 0f
    }

    override fun onReset() {
        estimator.reset()
        timeline.clear()
        encoding = C.ENCODING_INVALID
        if (isPrimary()) AudioEnergyTap.bassLevel = 0f
    }
}

/** Shared Media3 audio attributes for music playback. */
internal fun mygoMediaAudioAttributes(): AudioAttributes = AudioAttributes.Builder()
    .setUsage(C.USAGE_MEDIA)
    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
    .build()

/**
 * Selects ExoPlayer wake mode for a track: local offline files and remote-device
 * entries need only CPU wake ([C.WAKE_MODE_LOCAL]), avoiding unnecessary Wi-Fi locks;
 * active online streaming uses [C.WAKE_MODE_NETWORK].
 */
internal fun wakeModeForTrack(pluginId: String, remoteMode: Boolean, listenActive: Boolean = false): Int =
    when {
        listenActive -> C.WAKE_MODE_NETWORK
        remoteMode || pluginId.isEmpty() || pluginId == TrackDownloader.OFFLINE_PLUGIN_ID -> C.WAKE_MODE_LOCAL
        else -> C.WAKE_MODE_NETWORK
    }

/**
 * Builds an [ExoPlayer] instance equipped with an [AudioLevelTapProcessor] so
 * the Smoke Comet seekbar reads live bass energy with zero RECORD_AUDIO permission.
 */
@OptIn(UnstableApi::class)
internal fun buildMyGoExoPlayer(
    context: Context,
    handleAudioFocus: Boolean,
    wakeMode: Int = C.WAKE_MODE_LOCAL,
    isPrimary: (ExoPlayer) -> Boolean,
): ExoPlayer {
    var built: ExoPlayer? = null
    val tap = AudioLevelTapProcessor { built != null && isPrimary(built!!) }
    val renderers = object : DefaultRenderersFactory(context) {
        override fun buildAudioSink(
            ctx: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean,
        ): AudioSink = DefaultAudioSink.Builder(ctx)
            .setAudioProcessors(arrayOf(tap))
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
            .build()
    }
    return ExoPlayer.Builder(context, renderers)
        .setAudioAttributes(mygoMediaAudioAttributes(), handleAudioFocus)
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(wakeMode)
        .build()
        .also {
            built = it
            EnergyTimeline.register(it, tap.timeline)
            it.repeatMode = Player.REPEAT_MODE_OFF
            it.shuffleModeEnabled = false
        }
}

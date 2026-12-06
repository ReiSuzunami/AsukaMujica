package mygo_core.player

import android.media.audiofx.LoudnessEnhancer
import android.util.Log
import androidx.media3.common.C
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Loudness normalization ported directly from upstream `egoist/mygo-music`
 * (`internal/player/player.go`):
 *
 * - Preamp target: +4.0 dB (ReplayGain -18 LUFS reference -> ~-14 LUFS loudness).
 * - If both [gainDb] and [peak] are 0 (or non-finite), gain is 1.0 (no-op).
 * - Linear gain `g = 10^((gainDb + 4.0) / 20.0)`, capped by `1.0 / peak` when `peak > 0`
 *   to prevent digital clipping.
 * - On Android, `ExoPlayer.volume` is capped at 1.0, so attenuation (`g <= 1.0`) is
 *   applied via player volume and positive boost (`g > 1.0`) via a lazily created
 *   `LoudnessEnhancer` safely capped at +12 dB.
 */
object LoudnessNormalizer {
    const val NORM_PREAMP_DB = 4.0
    const val MIN_LINEAR_GAIN = 0.05
    const val MAX_LINEAR_GAIN = 4.0
    const val MAX_BOOST_MB = 1_200

    data class GainSplit(val exoScale: Float, val boostMillibels: Int)

    /** Linear gain scalar matching upstream `normGain(st)`. */
    fun computeGain(gainDb: Double, peak: Double): Double {
        if (!gainDb.isFinite() || !peak.isFinite()) return 1.0
        if (gainDb == 0.0 && peak == 0.0) return 1.0
        var g = 10.0.pow((gainDb + NORM_PREAMP_DB) / 20.0)
        if (peak > 0.0) {
            g = min(g, 1.0 / peak)
        }
        return g.coerceIn(MIN_LINEAR_GAIN, MAX_LINEAR_GAIN)
    }

    /** Splits a linear gain into ExoPlayer volume scalar (<= 1f) + LoudnessEnhancer mB (>= 0). */
    fun splitGain(linearGain: Double): GainSplit {
        if (!linearGain.isFinite() || linearGain <= 0.0) return GainSplit(1f, 0)
        if (linearGain <= 1.0) {
            return GainSplit(linearGain.toFloat().coerceIn(0.05f, 1f), 0)
        }
        val mb = (20.0 * log10(linearGain) * 100.0).roundToInt().coerceIn(0, MAX_BOOST_MB)
        return GainSplit(1f, mb)
    }
}

/**
 * Per-deck optional [LoudnessEnhancer] wrapper: allocated lazily only when a
 * quiet track genuinely needs positive boost (`boostMillibels > 0`), and always
 * guarded against ROMs where Android AudioEffect is unavailable.
 */
internal class DeckLoudnessEffect {
    private var sessionId = C.AUDIO_SESSION_ID_UNSET
    private var enhancer: LoudnessEnhancer? = null
    private var appliedMb = 0

    fun apply(audioSessionId: Int, boostMillibels: Int) {
        val targetMb = boostMillibels.coerceIn(0, LoudnessNormalizer.MAX_BOOST_MB)
        if (audioSessionId == C.AUDIO_SESSION_ID_UNSET || audioSessionId == 0) {
            release()
            return
        }
        if (targetMb <= 0) {
            if (enhancer != null && appliedMb != 0) {
                runCatching {
                    enhancer?.setTargetGain(0)
                    enhancer?.enabled = false
                }
                appliedMb = 0
            }
            return
        }
        if (sessionId != audioSessionId) {
            release()
            sessionId = audioSessionId
        }
        val fx = enhancer ?: runCatching { LoudnessEnhancer(audioSessionId) }
            .onFailure { Log.d(TAG, "LoudnessEnhancer unavailable: ${it.javaClass.simpleName}") }
            .getOrNull()
            ?.also { enhancer = it }
            ?: return
        if (appliedMb != targetMb || !fx.enabled) {
            runCatching {
                fx.setTargetGain(targetMb)
                fx.enabled = true
                appliedMb = targetMb
            }.onFailure {
                Log.d(TAG, "LoudnessEnhancer failed: ${it.javaClass.simpleName}")
                release()
            }
        }
    }

    fun release() {
        enhancer?.let { fx -> runCatching { fx.release() } }
        enhancer = null
        sessionId = C.AUDIO_SESSION_ID_UNSET
        appliedMb = 0
    }

    private companion object {
        const val TAG = "MyGoLoudness"
    }
}

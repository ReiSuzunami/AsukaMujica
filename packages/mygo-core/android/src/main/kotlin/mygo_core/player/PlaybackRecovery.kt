package mygo_core.player

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource

/**
 * Pure JVM-testable mid-track stream recovery policy for transient IO/HTTP failures
 * (expired signed CDN URLs, Wi-Fi <-> 5G handoffs, Doze socket resets).
 *
 * - Retries at most [MAX_RETRIES] times with [FIRST_DELAY_MS] / [SECOND_DELAY_MS] backoff.
 * - Circuit-breaks HTTP 401/403 after a single fresh `stream()` attempt so genuinely
 *   forbidden or expired-account URLs are never hammered.
 * - Resets counters only on track change or after [STABLE_PLAYBACK_RESET_MS] of
 *   uninterrupted playback, preventing infinite "recover -> play 2s -> 403" loops.
 * - Never retries offline files, non-IO decoder errors, or paused sessions.
 */
internal class StreamRecoveryPolicy {
    data class Decision(val retry: Boolean, val delayMs: Long = 0L)

    var attempts: Int = 0
        private set
    private var authAttempts: Int = 0
    private var playingSinceMs: Long = 0L

    fun reset() {
        attempts = 0
        authAttempts = 0
        playingSinceMs = 0L
    }

    /** Records continuous playback start so only genuinely stable playback restores retry budget. */
    fun onPlayingStarted(nowMs: Long) {
        if (playingSinceMs == 0L && nowMs > 0L) playingSinceMs = nowMs
    }

    fun onPlayingStopped() {
        playingSinceMs = 0L
    }

    fun onMidTrackError(
        errorCode: Int,
        httpStatusCode: Int?,
        isOffline: Boolean,
        desiredPlaying: Boolean,
        nowMs: Long = 0L,
    ): Decision {
        if (playingSinceMs > 0L && nowMs > 0L && (nowMs - playingSinceMs) >= STABLE_PLAYBACK_RESET_MS) {
            reset()
        } else {
            playingSinceMs = 0L
        }
        if (!desiredPlaying || isOffline) return Decision(false)
        if (!isRecoverableErrorCode(errorCode)) return Decision(false)
        if (httpStatusCode == 401 || httpStatusCode == 403) {
            if (authAttempts >= MAX_AUTH_RETRIES) return Decision(false)
            authAttempts++
        }
        return nextAttempt()
    }

    /** Called when a recovery `stream()` resolve itself fails transiently (e.g. mid-handoff offline). */
    fun onRecoverResolveFailure(errorCode: String, isOffline: Boolean, desiredPlaying: Boolean): Decision {
        playingSinceMs = 0L
        if (!desiredPlaying || isOffline) return Decision(false)
        if (errorCode == "signIn" || errorCode == "setup" || errorCode == "unsupported" || errorCode == "notFound") {
            return Decision(false)
        }
        return nextAttempt()
    }

    private fun nextAttempt(): Decision {
        if (attempts >= MAX_RETRIES) return Decision(false)
        attempts++
        return Decision(true, if (attempts == 1) FIRST_DELAY_MS else SECOND_DELAY_MS)
    }

    companion object {
        const val MAX_RETRIES = 2
        const val MAX_AUTH_RETRIES = 1
        const val FIRST_DELAY_MS = 1_000L
        const val SECOND_DELAY_MS = 3_000L
        const val STABLE_PLAYBACK_RESET_MS = 30_000L
        private const val IO_ERROR_MIN = 2000
        private const val IO_ERROR_MAX = 2999

        @OptIn(UnstableApi::class)
        fun extractHttpStatusCode(error: Throwable?): Int? {
            var cur = error
            var depth = 0
            while (cur != null && depth++ < 8) {
                if (cur is HttpDataSource.InvalidResponseCodeException) return cur.responseCode
                cur = cur.cause
            }
            return null
        }

        fun isRecoverableErrorCode(errorCode: Int): Boolean =
            errorCode in IO_ERROR_MIN..IO_ERROR_MAX &&
                errorCode != PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND &&
                errorCode != PlaybackException.ERROR_CODE_IO_NO_PERMISSION
    }
}

/**
 * Pure JVM-testable state for an armed mid-track recovery backoff window:
 * tracks the target resume position (updated if the user seeks during backoff)
 * and settles cleanly into a resumable paused state if the user pauses mid-window.
 */
internal class PendingRecoveryState {
    data class Snapshot(val gen: Long, val itemId: String, val resumePosMs: Long, val playedReported: Boolean)

    private var armed: Snapshot? = null

    val active: Boolean get() = armed != null
    val resumePosMs: Long get() = armed?.resumePosMs ?: 0L

    fun arm(gen: Long, itemId: String, resumePosMs: Long, playedReported: Boolean) {
        armed = Snapshot(gen, itemId, resumePosMs.coerceAtLeast(0L), playedReported)
    }

    /** Updates the target recovery seek position while a backoff window is active; null when inactive. */
    fun updateSeek(positionMs: Long): Long? {
        val cur = armed ?: return null
        val clamped = positionMs.coerceAtLeast(0L)
        armed = cur.copy(resumePosMs = clamped)
        return clamped
    }

    fun take(): Snapshot? = armed.also { armed = null }
}

package mygo_core.ui

import android.os.SystemClock
import kotlin.math.max

/** The playback position between the host's reports: the last one, run on while playing (3 s at most). */
internal class LyricsClock {
    private var positionMs = 0L
    private var positionAt = 0L
    var playing = false
        private set

    fun setPosition(v: Long) {
        positionMs = max(0L, v)
        positionAt = SystemClock.uptimeMillis()
    }

    fun setPlaying(v: Boolean) {
        positionMs = now()
        positionAt = SystemClock.uptimeMillis()
        playing = v
    }

    fun now(): Long {
        if (!playing) return positionMs
        val elapsed = (SystemClock.uptimeMillis() - positionAt).coerceIn(0L, 3000L)
        return positionMs + elapsed
    }
}

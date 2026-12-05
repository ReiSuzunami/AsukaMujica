package mygo_core.ui

/**
 * The play button's loading arc visibility, as plain JVM code driven by
 * explicit timestamps (ms): a buffering spike shorter than
 * [REVEAL_DELAY_MS] never shows the arc; past it the arc fades in over
 * [FADE_MS], and fades out over [FADE_MS] once loading ends (back up without
 * a delay if loading resumes while it still shows). Not animating (hidden,
 * reduce motion) it snaps: 1 while loading, else 0.
 */
internal class LoadingReveal {
    companion object {
        const val REVEAL_DELAY_MS = 150L
        const val FADE_MS = 120L
    }

    var loading: Boolean = false
        private set
    /** When a pending reveal starts its fade-in (-1: none pending). */
    private var revealAt = -1L
    private var fadeStart = 0L
    private var fadeFrom = 0f
    private var fadeTo = 0f
    /** 0: no fade (the alpha is [fadeTo]). */
    private var fadeMs = 0L

    /** loading became value at now; animate: shown with motion on (otherwise it snaps). */
    fun set(value: Boolean, now: Long, animate: Boolean) {
        val current = alphaAt(now)
        loading = value
        revealAt = -1L
        if (!animate) {
            snap()
            return
        }
        when {
            value && current > 0f -> fade(current, 1f, now)
            value -> {
                hold(0f)
                revealAt = now + REVEAL_DELAY_MS
            }
            current > 0f -> fade(current, 0f, now)
            else -> hold(0f)
        }
    }

    /** Lands where loading says now (1 while loading, else 0), any delay or fade dropped. */
    fun snap() {
        revealAt = -1L
        hold(if (loading) 1f else 0f)
    }

    private fun hold(alpha: Float) {
        fadeFrom = alpha
        fadeTo = alpha
        fadeMs = 0L
    }

    private fun fade(from: Float, to: Float, now: Long) {
        fadeFrom = from
        fadeTo = to
        fadeStart = now
        fadeMs = (FADE_MS * kotlin.math.abs(to - from)).toLong().coerceAtLeast(1L)
    }

    /** The arc's alpha (0..1) at now. */
    fun alphaAt(now: Long): Float {
        if (revealAt >= 0L) return if (now < revealAt) 0f else ((now - revealAt).toFloat() / FADE_MS).coerceIn(0f, 1f)
        if (fadeMs == 0L) return fadeTo
        val p = ((now - fadeStart).toFloat() / fadeMs).coerceIn(0f, 1f)
        return fadeFrom + (fadeTo - fadeFrom) * p
    }

    /** How long until a pending reveal starts (null: none pending at now). */
    fun revealDelayMs(now: Long): Long? = if (revealAt >= 0L && now < revealAt) revealAt - now else null

    /** Whether the arc shows (or is about to fade in) at now: the spin runs only then. */
    fun spinning(now: Long): Boolean = alphaAt(now) > 0f || (loading && revealAt >= 0L && now >= revealAt)
}

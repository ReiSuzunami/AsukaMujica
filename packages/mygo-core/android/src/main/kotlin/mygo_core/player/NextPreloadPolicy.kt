package mygo_core.player

/**
 * Shared next-track preload policy (pure JVM). Normal playback ([NextTrackWarmer], crossfade off)
 * and Listen Together ([mygo_core.listen.LtNextPreloader]) both preload only the single next item
 * in play order, only once the playing track has reached 70% of its duration, and drop that
 * preload as soon as the next-up item changes (queue edit, shuffle, repeat, track switch).
 */
object NextPreloadPolicy {
    const val THRESHOLD_PERCENT = 70L

    /** The position (ms) at which the next track starts preloading. */
    fun thresholdMs(durationMs: Long): Long = durationMs.coerceAtLeast(0L) * THRESHOLD_PERCENT / 100L

    /**
     * Milliseconds until the 70% point (0 once reached), or null when nothing should be armed:
     * not playing (paused, buffering towards a pause) or an unknown duration.
     */
    fun msUntilArmed(durationMs: Long, positionMs: Long, playing: Boolean): Long? {
        if (!playing || durationMs <= 0L) return null
        return (thresholdMs(durationMs) - positionMs.coerceAtLeast(0L)).coerceAtLeast(0L)
    }

    /**
     * The item an automatic advance moves to (exactly [PlayQueue.next] with `auto = true`), or
     * null when nothing new would load: repeat-one, no next item, or the current one again.
     */
    fun nextItemId(playOrder: List<String>, currentItemId: String, repeatMode: String): String? {
        if (repeatMode == PlayQueue.REPEAT_ONE || playOrder.isEmpty()) return null
        val pos = playOrder.indexOf(currentItemId)
        if (pos < 0) return null
        val next = playOrder.getOrNull(pos + 1) ?: if (repeatMode != PlayQueue.REPEAT_OFF) playOrder.first() else null
        return next?.takeIf { it != currentItemId }
    }

    /** What to do with the next-track preload now. */
    sealed interface Step {
        /** Nothing to arm (paused, no next track, disabled, or already preloading the next one). */
        object Idle : Step
        /** Re-check in [delayMs] (when the 70% point is reached). */
        data class Wait(val delayMs: Long) : Step
        /** Start preloading [itemId]. */
        data class Start(val itemId: String) : Step
    }

    /** [dropHeld]: the preload held now must be cancelled (its item is no longer next, or preloading is off). */
    data class Decision(val dropHeld: Boolean, val step: Step)

    /**
     * One evaluation of the policy. [heldItemId] is the item already preloading (or preloaded) for
     * the current track, "" for none; [enabled] folds in every caller-specific gate.
     */
    fun decide(
        enabled: Boolean,
        playing: Boolean,
        durationMs: Long,
        positionMs: Long,
        nextItemId: String?,
        heldItemId: String,
    ): Decision {
        val drop = heldItemId.isNotEmpty() && (!enabled || heldItemId != nextItemId)
        val held = if (drop) "" else heldItemId
        if (!enabled || nextItemId == null) return Decision(drop, Step.Idle)
        val wait = msUntilArmed(durationMs, positionMs, playing) ?: return Decision(drop, Step.Idle)
        return when {
            held == nextItemId -> Decision(drop, Step.Idle)
            wait > 0L -> Decision(drop, Step.Wait(wait))
            else -> Decision(drop, Step.Start(nextItemId))
        }
    }
}

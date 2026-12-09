package mygo_core.listen

import mygo_core.QueueTrack

/**
 * Pure queue decisions for Listen Together entry/exit (JVM-testable, no Android types).
 *
 * Entry: the host's whole private queue becomes the room queue (order, play order and the
 * current entry kept), minus entries a room cannot stream, within [LtSequencer.MAX_QUEUE_SIZE].
 * Exit: the private queue comes back, with the last track heard together as its current entry
 * when this device can still play it (its own track, or the same song already in that queue).
 */
object LtQueueHandoff {
    /** One private entry carried into the room under a fresh room item id. */
    data class SeedEntry(val roomItemId: String, val track: QueueTrack)

    /**
     * Room queue seeded from the private one. [entries] keep display order, [playOrder] lists
     * room item ids; [currentIsOrigin] is false when the private current entry could not be
     * carried and the next carryable one became current instead (it then starts paused at 0).
     */
    data class Seed(
        val entries: List<SeedEntry>,
        val playOrder: List<String>,
        val currentRoomItemId: String,
        val currentIsOrigin: Boolean,
    ) {
        val current: SeedEntry get() = entries.first { it.roomItemId == currentRoomItemId }
    }

    /**
     * The room seed for a private queue, or null when nothing in it can be carried. Over [cap]
     * carryable entries, the window starts at the current entry in play order (shifted back only
     * when too few follow it), so what plays next stays in the room.
     */
    fun planSeed(
        tracks: List<QueueTrack>,
        playOrder: List<String>,
        currentItemId: String,
        carryable: (QueueTrack) -> Boolean,
        newId: () -> String,
        cap: Int = LtSequencer.MAX_QUEUE_SIZE,
    ): Seed? {
        if (cap <= 0) return null
        val byId = tracks.associateBy { it.itemId }
        val order = playOrder.filter { it in byId }.distinct().let { o -> if (o.size == byId.size) o else tracks.map { it.itemId }.distinct() }
        val ok = order.filter { id -> byId[id]?.let(carryable) == true }
        if (ok.isEmpty()) return null
        val okSet = ok.toHashSet()
        val originOk = currentItemId in okSet
        val curPos = order.indexOf(currentItemId)
        // The private current entry, else the first carryable entry after it (wrapping).
        val currentId = when {
            originOk -> currentItemId
            curPos < 0 -> ok.first()
            else -> (1..order.size).asSequence().map { order[(curPos + it) % order.size] }.firstOrNull { it in okSet } ?: ok.first()
        }
        val kept = if (ok.size <= cap) okSet else {
            val start = ok.indexOf(currentId).coerceIn(0, ok.size - cap)
            ok.subList(start, start + cap).toHashSet()
        }
        val ids = HashMap<String, String>(kept.size)
        val entries = tracks.filter { it.itemId in kept }.map { t -> val rid = newId(); ids[t.itemId] = rid; SeedEntry(rid, t) }
        return Seed(entries, order.filter { it in kept }.mapNotNull { ids[it] }, ids.getValue(currentId), originOk)
    }

    const val NEAR_END_MS = 3_000L

    /** (positionMs, paused) a carried track starts at: within its last 3s it restarts paused at 0. */
    fun seedPlan(durationMs: Long, positionMs: Long, wasPlaying: Boolean): Pair<Long, Boolean> {
        val nearEnd = durationMs > NEAR_END_MS && positionMs >= durationMs - NEAR_END_MS
        return if (nearEnd) 0L to true else positionMs.coerceAtLeast(0L) to !wasPlaying
    }

    /** What a leave keeps of the room: its last track [meta] (null for none) at [positionMs], [playing] on. */
    data class Exit(val meta: LtWireItem?, val positionMs: Long, val playing: Boolean)

    /**
     * The last room track and where it resumes privately. [playerPosMs] is this device's playback
     * position (the room position while PLAYING). Playback continues only on a plain manual leave
     * while the room is in [LtPhase.PLAYING] and this device is audibly playing it; leaving during
     * [LtPhase.PREPARING], host-ended exits, or paused/muted exits keep the track paused at its
     * captured position (resetting to 0 only when [LtPhase.ENDED]).
     */
    fun planExit(
        snap: LtWireSnapshot,
        playerPosMs: Long,
        continueAllowed: Boolean,
        localMutedPause: Boolean,
        localPlaying: Boolean = true,
    ): Exit {
        val meta = snap.currentItem()?.takeIf { snap.phase != LtPhase.EMPTY } ?: return Exit(null, 0L, false)
        val pos = when (snap.phase) {
            LtPhase.PLAYING -> playerPosMs.coerceAtLeast(0L)
            LtPhase.PREPARING -> snap.positionMs.coerceAtLeast(0L)
            else -> 0L
        }
        val playing = snap.phase == LtPhase.PLAYING && continueAllowed && !snap.paused && !localMutedPause && localPlaying
        return Exit(meta, pos, playing)
    }

    /** Stable identity of a private track across queues (its itemId changes; never on the wire). */
    fun originKey(track: QueueTrack): String = "${track.pluginId}|${track.trackId}"

    /** Same song by what the room shows of it: title + artist (case-insensitive), durations within 2s when both known. */
    fun sameSong(a: QueueTrack, meta: LtWireItem): Boolean {
        if (a.title.isBlank() || !a.title.trim().equals(meta.title.trim(), ignoreCase = true)) return false
        if (!a.artist.trim().equals(meta.artist.trim(), ignoreCase = true)) return false
        return a.durationMs <= 0L || meta.durationMs <= 0L || kotlin.math.abs(a.durationMs - meta.durationMs) <= 2_000L
    }

    /**
     * Index in the restored private queue of the last room track, or -1. A track this device
     * sourced ([local], with its private ids) matches by identity; a track streamed from the
     * other peer ([meta] only) matches by [sameSong]. Exact [preferredItemId] (preserved from
     * room seeding) wins over duplicates, followed by the restored current entry.
     */
    fun findKept(
        tracks: List<QueueTrack>,
        currentItemId: String,
        local: QueueTrack?,
        meta: LtWireItem?,
        preferredItemId: String = "",
    ): Int {
        val match: (QueueTrack) -> Boolean = when {
            local != null -> { t -> !t.remoteMode && originKey(t) == originKey(local) }
            meta != null -> { t -> !t.remoteMode && sameSong(t, meta) }
            else -> return -1
        }
        if (preferredItemId.isNotEmpty()) {
            val exact = tracks.indexOfFirst { it.itemId == preferredItemId && match(it) }
            if (exact >= 0) return exact
        }
        val cur = tracks.indexOfFirst { it.itemId == currentItemId }
        if (cur >= 0 && match(tracks[cur])) return cur
        return tracks.indexOfFirst(match)
    }
}

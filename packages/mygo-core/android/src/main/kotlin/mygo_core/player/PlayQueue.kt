package mygo_core.player

import java.util.UUID
import kotlin.random.Random
import mygo_core.QueueSnapshot
import mygo_core.QueueTrack
import org.json.JSONArray
import org.json.JSONObject

/**
 * The service-owned queue, as plain data (no Android, main thread only in the
 * service; JVM-tested):
 *
 * - [tracks]: the display order, each entry with a stable, unique itemId (so
 *   the same trackId may appear twice);
 * - [playOrder]: the itemIds in playback order: the display order, or with
 *   shuffle a Fisher-Yates permutation that starts at the current item (turning
 *   shuffle on never reloads the current track);
 * - [repeatMode] "off" | "all" | "one" and [shuffle], owned here and never by
 *   the single-item ExoPlayer;
 * - [version], bumped by every mutation of the queue's entries;
 * - the auto-advance circuit breaker ([recordAutoFailure]).
 */
class PlayQueue(
    private val random: Random = Random.Default,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    companion object {
        const val REPEAT_OFF = "off"
        const val REPEAT_ALL = "all"
        const val REPEAT_ONE = "one"
        const val MAX_CONSECUTIVE_ERRORS = 5
        const val SCHEMA = 1

        fun normalizeRepeat(mode: String): String? = when (mode.trim().lowercase()) {
            REPEAT_OFF, "" -> REPEAT_OFF
            REPEAT_ALL -> REPEAT_ALL
            REPEAT_ONE -> REPEAT_ONE
            else -> null
        }
    }

    var tracks: List<QueueTrack> = emptyList()
        private set
    var playOrder: List<String> = emptyList()
        private set
    var currentItemId: String = ""
        private set
    var repeatMode: String = REPEAT_OFF
        private set
    var shuffle: Boolean = false
        private set
    var version: Long = 0L
        private set
    var quality: String = ""

    /** Consecutive failed automatic advances (reset by any track that starts playing, or a user action). */
    var consecutiveErrors: Int = 0
        private set

    val size: Int get() = tracks.size
    fun isEmpty(): Boolean = tracks.isEmpty()

    fun indexOf(itemId: String): Int = tracks.indexOfFirst { it.itemId == itemId }
    fun orderPos(itemId: String): Int = playOrder.indexOf(itemId)
    fun item(itemId: String): QueueTrack? = tracks.firstOrNull { it.itemId == itemId }
    fun current(): QueueTrack? = item(currentItemId)
    val currentIndex: Int get() = indexOf(currentItemId)

    fun snapshot(): QueueSnapshot = QueueSnapshot(version = version, tracks = tracks)

    /** Bumps [version] without changing entries: their displayed form changed (Listen Together covers arrived). */
    internal fun touchDisplay() { version++ }

    // ---- mutations -----------------------------------------------------------------

    /** Entries with an itemId: kept when given and unique (here and in [taken]), else a new one. */
    private fun withIds(input: List<QueueTrack>, taken: MutableSet<String>): List<QueueTrack> = input.map { t ->
        val id = t.itemId.trim()
        if (id.isNotEmpty() && taken.add(id)) {
            if (id == t.itemId) t else t.copy(itemId = id)
        } else {
            var fresh = newId()
            while (!taken.add(fresh)) fresh = newId()
            t.copy(itemId = fresh)
        }
    }

    /** Replaces the queue; startIndex's entry becomes current. Its itemId ("" when empty). */
    fun set(input: List<QueueTrack>, startIndex: Int): String {
        tracks = withIds(input, HashSet())
        version++
        resetErrors()
        if (tracks.isEmpty()) {
            playOrder = emptyList()
            currentItemId = ""
            return ""
        }
        currentItemId = tracks[startIndex.coerceIn(0, tracks.size - 1)].itemId
        rebuildOrder()
        return currentItemId
    }

    /** Inserts track right after the current entry, in the display order and in [playOrder]. */
    fun enqueueNext(track: QueueTrack): QueueTrack {
        val t = withIds(listOf(track), tracks.mapTo(HashSet()) { it.itemId }).single()
        val at = currentIndex
        tracks = tracks.toMutableList().apply { add(if (at < 0) size else at + 1, t) }
        val pos = orderPos(currentItemId)
        playOrder = playOrder.toMutableList().apply { add(if (pos < 0) size else pos + 1, t.itemId) }
        if (currentItemId.isEmpty()) currentItemId = t.itemId
        version++
        return t
    }

    /**
     * Inserts track at display index (clamped to 0..size), e.g. to undo a
     * removal: its itemId is kept when unique, else a new one. Without shuffle
     * it plays at the same place; with shuffle right after the current entry
     * (at the end when nothing is current). Becomes current only in an empty
     * queue.
     */
    fun insertAt(track: QueueTrack, index: Int): QueueTrack {
        val added = withIds(listOf(track), tracks.mapTo(HashSet()) { it.itemId }).single()
        val at = index.coerceIn(0, tracks.size)
        tracks = tracks.toMutableList().apply { add(at, added) }
        val order = playOrder.toMutableList()
        if (!shuffle) {
            order.add(at.coerceAtMost(order.size), added.itemId)
        } else {
            val pos = orderPos(currentItemId)
            order.add(if (pos < 0) order.size else pos + 1, added.itemId)
        }
        playOrder = order
        if (currentItemId.isEmpty()) currentItemId = added.itemId
        version++
        return added
    }

    /**
     * Inserts track right before the current entry (display order and [playOrder]) and makes it
     * current, so the entry that was current plays next (Listen Together exit keeps the last
     * shared track). Its itemId is kept when unique, else a new one.
     */
    fun insertAsCurrent(track: QueueTrack): QueueTrack {
        val added = withIds(listOf(track), tracks.mapTo(HashSet()) { it.itemId }).single()
        val at = currentIndex
        tracks = tracks.toMutableList().apply { add(if (at < 0) size else at, added) }
        val pos = orderPos(currentItemId)
        playOrder = playOrder.toMutableList().apply { add(if (pos < 0) size else pos, added.itemId) }
        currentItemId = added.itemId
        resetErrors()
        version++
        return added
    }

    /** Appends to the display order; with shuffle each lands at a random place after the current entry. */
    fun append(input: List<QueueTrack>): List<QueueTrack> {
        if (input.isEmpty()) return emptyList()
        val added = withIds(input, tracks.mapTo(HashSet()) { it.itemId })
        tracks = tracks + added
        val order = playOrder.toMutableList()
        if (shuffle) {
            val after = orderPos(currentItemId) + 1
            for (t in added) order.add(after + random.nextInt(order.size - after + 1), t.itemId)
        } else {
            for (t in added) order.add(t.itemId)
        }
        playOrder = order
        if (currentItemId.isEmpty()) currentItemId = added.first().itemId
        version++
        return added
    }

    /**
     * What a removal leaves: whether it was the current entry, which entry is
     * current now, and whether playback has to stop (nothing comes after it).
     */
    data class Removal(val removedCurrent: Boolean, val newCurrentItemId: String, val endOfQueue: Boolean)

    /** Removes itemId; null when it isn't queued. */
    fun remove(itemId: String): Removal? {
        if (indexOf(itemId) < 0) return null
        val wasCurrent = itemId == currentItemId
        val pos = orderPos(itemId)
        tracks = tracks.filterNot { it.itemId == itemId }
        playOrder = playOrder.filterNot { it == itemId }
        version++
        if (!wasCurrent) return Removal(false, currentItemId, false)
        val next = playOrder.getOrNull(pos)
        val (cur, end) = when {
            playOrder.isEmpty() -> "" to true
            next != null -> next to false
            repeatMode == REPEAT_ALL -> playOrder.first() to false
            else -> playOrder.last() to true
        }
        currentItemId = cur
        return Removal(true, cur, end)
    }

    /** Makes itemId current (no reload by itself); whether it is queued. */
    fun moveTo(itemId: String): Boolean {
        if (indexOf(itemId) < 0) return false
        currentItemId = itemId
        return true
    }

    /** Applies an authoritative playOrder permutation (for Listen Together shuffle-pinning). */
    internal fun restoreOrderForRoom(order: List<String>) {
        if (order.size == tracks.size) {
            playOrder = order.toList()
        }
    }

    /** Replaces queue state directly from an authoritative Listen Together room snapshot. */
    internal fun applyRoomSnapshot(
        items: List<QueueTrack>,
        order: List<String>,
        currentId: String,
        repeat: String,
        isShuffle: Boolean,
    ) {
        tracks = items.toList()
        playOrder = if (order.size == items.size) order.toList() else items.map { it.itemId }
        currentItemId = if (currentId.isNotEmpty() && indexOf(currentId) >= 0) currentId else ""
        repeatMode = normalizeRepeat(repeat) ?: REPEAT_OFF
        shuffle = isShuffle
        version++
    }

    // ---- navigation ----------------------------------------------------------------------

    /**
     * The entry after the current one. Automatic (a track ended): repeat one
     * replays it, repeat all wraps, off stops (null). By the user (skip):
     * repeat one moves on like all, wrapping at the end.
     */
    fun next(auto: Boolean): String? {
        if (playOrder.isEmpty()) return null
        val pos = orderPos(currentItemId)
        if (pos < 0) return playOrder.first()
        if (auto && repeatMode == REPEAT_ONE) return currentItemId
        playOrder.getOrNull(pos + 1)?.let { return it }
        return if (repeatMode != REPEAT_OFF) playOrder.first() else null
    }

    /** The entry before the current one (wrapping at the start unless repeat is off). */
    fun previous(): String? {
        if (playOrder.isEmpty()) return null
        val pos = orderPos(currentItemId)
        if (pos < 0) return playOrder.first()
        if (pos > 0) return playOrder[pos - 1]
        return if (repeatMode != REPEAT_OFF && playOrder.size > 1) playOrder.last() else null
    }

    /** After a failed automatic load: the next entry, wrapping unless repeat is off (repeat one moves on). */
    fun nextAfterFailure(): String? {
        if (playOrder.isEmpty()) return null
        val pos = orderPos(currentItemId)
        if (pos < 0) return playOrder.first()
        playOrder.getOrNull(pos + 1)?.let { return it }
        return if (repeatMode != REPEAT_OFF) playOrder.first() else null
    }

    fun hasNext(): Boolean = next(auto = false) != null
    fun hasPrevious(): Boolean = previous() != null

    /** What [step] decided (it changes nothing itself). */
    sealed class Step {
        /** The explicit itemId isn't queued. */
        object NotQueued : Step()
        /** Nothing to move to: a zero delta, a 1-entry queue, or the order's end with repeat off. */
        object Boundary : Step()
        /** The explicit itemId is the current entry, already loaded or loading: left as it is (no restart). */
        data class Stay(val itemId: String) : Step()
        /** Load itemId (it becomes current). */
        data class Load(val itemId: String) : Step()
    }

    /**
     * A user's queue step (MiniPlayer swipes): itemId, when non-empty, is the
     * exact entry to select; otherwise delta's sign steps through [playOrder]
     * like a user skip ([next] with auto = false: repeat one moves on and
     * wraps; [previous]: wraps unless repeat is off). Never a restart of the
     * current entry: there is no previous-restarts-after rule here, and a
     * 1-entry queue (repeat one included) is a [Step.Boundary].
     * currentSettled: the current entry is loaded or loading (selecting it
     * again keeps it as it is).
     */
    fun step(delta: Int, itemId: String, currentSettled: Boolean): Step {
        if (itemId.isNotEmpty()) {
            if (indexOf(itemId) < 0) return Step.NotQueued
            if (itemId == currentItemId && currentSettled) return Step.Stay(itemId)
            return Step.Load(itemId)
        }
        if (delta == 0 || size <= 1) return Step.Boundary
        val target = (if (delta > 0) next(auto = false) else previous()) ?: return Step.Boundary
        return Step.Load(target)
    }

    // ---- modes ------------------------------------------------------------------------------

    /** Sets the repeat mode; whether mode was valid. */
    fun setRepeat(mode: String): Boolean {
        repeatMode = normalizeRepeat(mode) ?: return false
        return true
    }

    /** Shuffle on: a new order starting at the current entry; off: the display order. */
    fun setShuffle(enabled: Boolean) {
        if (shuffle == enabled) return
        shuffle = enabled
        rebuildOrder()
    }

    private fun rebuildOrder() {
        val ids = tracks.map { it.itemId }
        if (!shuffle) {
            playOrder = ids
            return
        }
        val rest = ids.filter { it != currentItemId }.toMutableList()
        // Fisher-Yates.
        for (i in rest.size - 1 downTo 1) {
            val j = random.nextInt(i + 1)
            val tmp = rest[i]
            rest[i] = rest[j]
            rest[j] = tmp
        }
        playOrder = if (currentItemId.isNotEmpty() && ids.contains(currentItemId)) listOf(currentItemId) + rest else rest
    }

    // ---- circuit breaker ----------------------------------------------------------------------

    /**
     * Counts a failed automatic load; whether advancing may go on. It stops
     * once min(entries, [MAX_CONSECUTIVE_ERRORS]) loads failed in a row, so a
     * queue of only unplayable tracks never loops stream() forever.
     */
    fun recordAutoFailure(): Boolean {
        consecutiveErrors++
        return consecutiveErrors < minOf(playOrder.size, MAX_CONSECUTIVE_ERRORS)
    }

    fun resetErrors() {
        consecutiveErrors = 0
    }

    /**
     * A replay of the current entry (repeat one, or repeat all over a single
     * entry: the prepared stream sought back to 0) failed before it started,
     * typically because its stream URL expired. It counts as a failed
     * automatic load; the first one in a row re-resolves the same entry
     * (a fresh stream()), any later one moves on like [nextAfterFailure], and
     * once min(entries, [MAX_CONSECUTIVE_ERRORS]) failed in a row: null (stop).
     */
    fun afterReplayFailure(): String? {
        if (currentItemId.isEmpty() || playOrder.isEmpty()) return null
        val first = consecutiveErrors == 0
        consecutiveErrors++
        if (first) return currentItemId
        if (consecutiveErrors >= minOf(playOrder.size, MAX_CONSECUTIVE_ERRORS)) return null
        return nextAfterFailure()
    }

    // ---- PlaybackRemote -----------------------------------------------------------------------

    /**
     * What a remote device gets when itemId (a remote track) starts there: the
     * run of remote entries of its plugin in [playOrder] (shuffle included)
     * starting at itemId, up to the first local or other-plugin entry; just
     * itemId under repeat one. Empty when itemId isn't a queued remote entry.
     */
    fun remoteSlice(itemId: String): List<String> {
        val start = orderPos(itemId)
        val first = item(itemId)
        if (start < 0 || first == null || !first.remoteMode) return emptyList()
        if (repeatMode == REPEAT_ONE) return listOf(itemId)
        val out = ArrayList<String>()
        for (i in start until playOrder.size) {
            val t = item(playOrder[i]) ?: break
            if (!t.remoteMode || t.pluginId != first.pluginId) break
            out += t.itemId
        }
        return out
    }

    // ---- persistence ---------------------------------------------------------------------------

    fun toJson(positionMs: Long): JSONObject {
        val arr = JSONArray()
        for (t in tracks) {
            arr.put(
                JSONObject()
                    .put("itemId", t.itemId)
                    .put("pluginId", t.pluginId)
                    .put("trackId", t.trackId)
                    .put("title", t.title)
                    .put("artist", t.artist)
                    .put("album", t.album)
                    .put("artworkUrl", t.artworkUrl)
                    .put("durationMs", t.durationMs)
                    .put("remoteMode", t.remoteMode)
                    .put("url", t.url),
            )
        }
        return JSONObject()
            .put("schema", SCHEMA)
            .put("version", version)
            .put("tracks", arr)
            .put("playOrder", JSONArray(playOrder))
            .put("currentItemId", currentItemId)
            .put("positionMs", positionMs.coerceAtLeast(0L))
            .put("repeatMode", repeatMode)
            .put("shuffle", shuffle)
            .put("quality", quality)
    }

    /**
     * Restores a [toJson] snapshot (an unknown schema, or garbage, restores
     * nothing); the persisted position. An order that isn't a permutation of
     * the entries is rebuilt; a missing current entry becomes the first.
     */
    fun restore(o: JSONObject): Long? {
        if (o.optInt("schema", -1) != SCHEMA) return null
        val arr = o.optJSONArray("tracks") ?: return null
        val list = ArrayList<QueueTrack>(arr.length())
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            list += QueueTrack(
                itemId = t.optString("itemId"),
                pluginId = t.optString("pluginId"),
                trackId = t.optString("trackId"),
                title = t.optString("title"),
                artist = t.optString("artist"),
                album = t.optString("album"),
                artworkUrl = t.optString("artworkUrl"),
                durationMs = t.optLong("durationMs"),
                remoteMode = t.optBoolean("remoteMode"),
                url = t.optString("url"),
            )
        }
        tracks = withIds(list, HashSet())
        version = o.optLong("version", 0L)
        repeatMode = normalizeRepeat(o.optString("repeatMode")) ?: REPEAT_OFF
        shuffle = o.optBoolean("shuffle", false)
        quality = o.optString("quality")
        val ids = tracks.map { it.itemId }
        val cur = o.optString("currentItemId")
        currentItemId = if (ids.contains(cur)) cur else ids.firstOrNull().orEmpty()
        val order = o.optJSONArray("playOrder")?.let { a -> List(a.length()) { a.optString(it) } }.orEmpty()
        if (order.size == ids.size && order.toSet() == ids.toSet()) playOrder = order else rebuildOrder()
        resetErrors()
        return o.optLong("positionMs", 0L).coerceAtLeast(0L)
    }
}

package mygo_core.listen

import mygo_core.QueueTrack
import mygo_core.player.PlayQueue
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** Explicit 4-state room playback phase (spec §5.1). */
object LtPhase {
    const val EMPTY = "empty"
    const val PREPARING = "preparing"
    const val PLAYING = "playing"
    const val ENDED = "ended"
}

/** Host guest control policy carried in every snapshot (spec §5.4). */
object LtGuestPolicy {
    const val FULL = "full"
    const val READ_ONLY = "read_only"

    fun normalize(raw: String): String = when (raw.trim().lowercase()) {
        READ_ONLY -> READ_ONLY
        else -> FULL
    }
}

/** Sanitized wire representation of a track; structurally excludes pluginId/trackId/url/headers. */
data class LtWireItem(
    val itemId: String,
    val sourcePeer: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("itemId", itemId)
        .put("sourcePeer", sourcePeer)
        .put("title", title)
        .put("artist", artist)
        .put("album", album)
        .put("durationMs", durationMs)

    fun toDisplayQueueTrack(): QueueTrack = QueueTrack(
        itemId = itemId,
        pluginId = "lt",
        trackId = itemId,
        title = title,
        artist = artist,
        album = album,
        artworkUrl = "",
        durationMs = durationMs,
        remoteMode = false,
        url = "",
    )

    companion object {
        fun fromJson(o: JSONObject): LtWireItem = LtWireItem(
            itemId = o.optString("itemId"),
            sourcePeer = o.optString("sourcePeer"),
            title = o.optString("title"),
            artist = o.optString("artist"),
            album = o.optString("album"),
            durationMs = o.optLong("durationMs", 0L),
        )

        fun sanitize(track: QueueTrack, roomItemId: String, sourcePeer: String): LtWireItem = LtWireItem(
            itemId = roomItemId,
            sourcePeer = sourcePeer,
            title = track.title.take(160),
            artist = track.artist.take(120),
            album = track.album.take(120),
            durationMs = track.durationMs.coerceAtLeast(0L),
        )
    }
}

/** Current track blob descriptor (audio + optional current-track artwork/lyrics blobs). */
data class LtBlobMeta(
    val blobId: String,
    val length: Long,
    val mime: String,
    val artBlobId: String = "",
    val lyricsBlobId: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("blobId", blobId)
        .put("length", length)
        .put("mime", mime)
        .apply {
            if (artBlobId.isNotEmpty()) put("artBlobId", artBlobId)
            if (lyricsBlobId.isNotEmpty()) put("lyricsBlobId", lyricsBlobId)
        }

    companion object {
        private val BLOB_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,40}$")

        fun isValidBlobId(id: String): Boolean = BLOB_ID_REGEX.matches(id)

        fun fromJson(o: JSONObject?): LtBlobMeta? {
            if (o == null) return null
            val id = o.optString("blobId")
            if (!isValidBlobId(id)) return null
            val art = o.optString("artBlobId").takeIf { isValidBlobId(it) }.orEmpty()
            val lyr = o.optString("lyricsBlobId").takeIf { isValidBlobId(it) }.orEmpty()
            return LtBlobMeta(
                blobId = id,
                length = o.optLong("length", -1L),
                mime = o.optString("mime"),
                artBlobId = art,
                lyricsBlobId = lyr,
            )
        }
    }
}

/** Authoritative wire snapshot broadcast by the room sequencer (spec §5.1). */
data class LtWireSnapshot(
    val rev: Long = 0L,
    val playRev: Long = 0L,
    val seekSeq: Long = 0L,
    val phase: String = LtPhase.EMPTY,
    val guestPolicy: String = LtGuestPolicy.FULL,
    val currentItemId: String = "",
    val paused: Boolean = true,
    val positionMs: Long = 0L,
    val positionAtMonoMs: Long = 0L,
    val repeatMode: String = PlayQueue.REPEAT_OFF,
    val shuffle: Boolean = false,
    val playOrder: List<String> = emptyList(),
    val blob: LtBlobMeta? = null,
    val items: List<LtWireItem> = emptyList(),
) {
    fun currentItem(): LtWireItem? = items.firstOrNull { it.itemId == currentItemId }

    fun toJson(includeQueue: Boolean = true): JSONObject = JSONObject().apply {
        put("rev", rev)
        put("playRev", playRev)
        put("seekSeq", seekSeq)
        put("phase", phase)
        put("guestPolicy", guestPolicy)
        put("currentItemId", currentItemId)
        put("paused", paused)
        put("positionMs", positionMs)
        put("positionAtMonoMs", positionAtMonoMs)
        put("repeatMode", repeatMode)
        put("shuffle", shuffle)
        if (blob != null) put("blob", blob.toJson()) else put("blob", JSONObject.NULL)
        if (includeQueue) {
            put("playOrder", JSONArray(playOrder))
            put("items", JSONArray().apply { items.forEach { put(it.toJson()) } })
        }
    }

    companion object {
        fun fromJson(o: JSONObject, previous: LtWireSnapshot? = null): LtWireSnapshot {
            val items = if (o.has("items") && !o.isNull("items")) {
                val arr = o.getJSONArray("items")
                List(arr.length()) { LtWireItem.fromJson(arr.getJSONObject(it)) }
            } else {
                previous?.items ?: emptyList()
            }
            val order = if (o.has("playOrder") && !o.isNull("playOrder")) {
                val arr = o.getJSONArray("playOrder")
                List(arr.length()) { arr.getString(it) }
            } else {
                previous?.playOrder ?: items.map { it.itemId }
            }
            return LtWireSnapshot(
                rev = o.optLong("rev", 0L),
                playRev = o.optLong("playRev", 0L),
                seekSeq = o.optLong("seekSeq", 0L),
                phase = o.optString("phase", LtPhase.EMPTY),
                guestPolicy = LtGuestPolicy.normalize(o.optString("guestPolicy", LtGuestPolicy.FULL)),
                currentItemId = o.optString("currentItemId", ""),
                paused = o.optBoolean("paused", true),
                positionMs = o.optLong("positionMs", 0L).coerceAtLeast(0L),
                positionAtMonoMs = o.optLong("positionAtMonoMs", 0L),
                repeatMode = PlayQueue.normalizeRepeat(o.optString("repeatMode")) ?: PlayQueue.REPEAT_OFF,
                shuffle = o.optBoolean("shuffle", false),
                playOrder = order,
                blob = LtBlobMeta.fromJson(o.optJSONObject("blob")),
                items = items,
            )
        }
    }
}

/** Pure-JVM clock drift calculator using Go's monotonic room clock (spec §5.4). */
object LtClockDrift {
    const val DEFAULT_DRIFT_THRESHOLD_MS = 2_000L

    fun expectedPositionMs(snapshot: LtWireSnapshot, roomNowMs: Long): Long {
        if (snapshot.phase != LtPhase.PLAYING || snapshot.paused) {
            return snapshot.positionMs.coerceAtLeast(0L)
        }
        val elapsed = (roomNowMs - snapshot.positionAtMonoMs).coerceAtLeast(0L)
        val raw = snapshot.positionMs + elapsed
        val dur = snapshot.currentItem()?.durationMs ?: 0L
        return if (dur > 0L) raw.coerceAtMost(dur) else raw
    }

    /** Returns target seek position when drift exceeds threshold while playing, else null. */
    fun driftTargetMs(
        snapshot: LtWireSnapshot,
        localPositionMs: Long,
        roomNowMs: Long,
        thresholdMs: Long = DEFAULT_DRIFT_THRESHOLD_MS,
    ): Long? {
        if (snapshot.phase != LtPhase.PLAYING || snapshot.paused) return null
        val expected = expectedPositionMs(snapshot, roomNowMs)
        return if (abs(expected - localPositionMs) > thresholdMs) expected else null
    }
}

/** Result of an atomic batch append / enqueue / pick commit on the room sequencer. */
data class LtCommitResult(
    val ok: Boolean,
    val errorCode: String = "",
    val acceptedIds: List<String> = emptyList(),
    val truncated: Int = 0,
    val snapshot: LtWireSnapshot? = null,
) {
    fun toAckJson(): JSONObject = JSONObject()
        .put("acceptedIds", JSONArray(acceptedIds))
        .put("truncated", truncated)
}

/** UI-facing immutable room status snapshot published to MyGoListen.watchState(). */
data class ListenUiState(
    val active: Boolean = false,
    val roomId: String = "",
    val role: String = "",
    val status: String = "idle",
    val peerId: String = "",
    val remotePeerId: String = "",
    val remoteNickname: String = "",
    val roomCode: String = "",
    val joinUrl: String = "",
    val guestPolicy: String = LtGuestPolicy.FULL,
    val phase: String = LtPhase.EMPTY,
    val rttMs: Long = 0L,
    val error: String = "",
    val lyricsJson: String = "",
    val lyricsItemId: String = "",
    val lyricsVersion: Long = 0L,
    /** "entering" | "leaving" | "" while a room entry/exit handoff runs. */
    val transition: String = "",
)

/** Host-side JSON intent dispatcher against [LtSequencer]. */
internal object LtIntentDispatch {
    val QUEUE_MUTATING_ACTIONS = setOf("enqueueNext", "pick", "append", "remove", "setShuffle", "setPlayMode")

    fun applyGuestIntent(seq: LtSequencer, remotePeerId: String, payload: JSONObject, nowMs: Long): LtCommitResult? {
        val action = payload.optString("action")
        val exp = payload.optLong("expectedPlayRev", -1L).takeIf { it >= 0 }
        return when (action) {
            "play" -> if (exp == null) LtCommitResult(false, "missing_play_rev") else seq.commitPlay(exp, true, nowMs)
            "pause" -> if (exp == null) LtCommitResult(false, "missing_play_rev") else seq.commitPause(exp, true, nowMs)
            "seek" -> if (exp == null) LtCommitResult(false, "missing_play_rev") else seq.commitSeek(exp, payload.optLong("positionMs", 0L), true, nowMs)
            "skipNext" -> if (exp == null) LtCommitResult(false, "missing_play_rev") else seq.commitSkipNext(exp, true, nowMs)
            "skipPrev" -> if (exp == null) LtCommitResult(false, "missing_play_rev") else seq.commitSkipPrev(exp, true, nowMs)
            "playItem" -> if (exp == null) LtCommitResult(false, "missing_play_rev") else seq.commitPlayItem(payload.optString("itemId"), exp, true, nowMs)
            "remove" -> seq.commitRemove(payload.optString("itemId"), true, nowMs)
            "setRepeat" -> seq.commitSetRepeat(payload.optString("mode"), true)
            "setShuffle" -> seq.commitSetShuffle(payload.optBoolean("enabled"), true)
            "setPlayMode" -> seq.commitSetPlayMode(payload.optBoolean("shuffle"), payload.optString("repeat"), true)
            "enqueueNext" -> seq.commitEnqueueNext(
                LtWireItem.fromJson(payload.optJSONObject("item") ?: return null).copy(sourcePeer = remotePeerId),
                true,
                nowMs,
            )
            "pick" -> seq.commitPick(
                LtWireItem.fromJson(payload.optJSONObject("item") ?: return null).copy(sourcePeer = remotePeerId),
                true,
                nowMs,
            )
            "append" -> {
                val arr = payload.optJSONArray("items") ?: JSONArray()
                seq.commitAppend(
                    List(arr.length()) { LtWireItem.fromJson(arr.getJSONObject(it)).copy(sourcePeer = remotePeerId) },
                    true,
                    nowMs,
                )
            }
            else -> null
        }
    }
}

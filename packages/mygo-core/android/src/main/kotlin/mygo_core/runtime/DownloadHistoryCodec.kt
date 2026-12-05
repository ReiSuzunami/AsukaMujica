package mygo_core.runtime

import mygo_core.DownloadItem
import mygo_core.runtime.TrackDownloader.CANCELLED
import mygo_core.runtime.TrackDownloader.COMPLETED
import mygo_core.runtime.TrackDownloader.DOWNLOADING
import mygo_core.runtime.TrackDownloader.FAILED
import mygo_core.runtime.TrackDownloader.MAX_HISTORY
import mygo_core.runtime.TrackDownloader.QUEUED
import org.json.JSONArray
import org.json.JSONObject

/**
 * Where a completed download's file was committed; native only, never
 * handed to `.asuka`. kind is [MEDIA] (a MediaStore content URI),
 * [TREE] (a SAF document URI under the picked folder treeUri) or [FILE]
 * (an absolute path in the app's own Music/AsukaMujica folder).
 * sizeBytes and mimeType are what was written (-1 and "" when unknown,
 * as in older histories): a delete refuses a file that no longer matches.
 */
internal data class FileHandle(
    val kind: String,
    val uriOrPath: String,
    val treeUri: String = "",
    val sizeBytes: Long = -1L,
    val mimeType: String = "",
) {
    companion object {
        const val MEDIA = "media"
        const val TREE = "tree"
        const val FILE = "file"
        val KINDS = setOf(MEDIA, TREE, FILE)
    }
}

/** What deleting a saved file did. */
internal sealed class DeleteOutcome {
    object Deleted : DeleteOutcome()

    /** The file was already gone (deleted in another app, its folder removed). */
    object AlreadyGone : DeleteOutcome()

    data class Failed(val code: String, val message: String) : DeleteOutcome()
}

/** The download list's status rules and its persisted history (pure JVM). */
internal object DownloadHistoryCodec {
    private const val HISTORY_VERSION = 1

    internal fun isActive(status: String) = status == QUEUED || status == DOWNLOADING

    internal fun isTerminal(status: String) = status == COMPLETED || status == FAILED || status == CANCELLED

    /** Newest first; at most [MAX_HISTORY] entries, never dropping an active one. */
    internal fun trimHistory(items: List<DownloadItem>): List<DownloadItem> {
        if (items.size <= MAX_HISTORY) return items
        var finishedRoom = MAX_HISTORY - items.count { isActive(it.status) }
        return items.filter { isActive(it.status) || finishedRoom-- > 0 }
    }

    /** A decoded history: terminal entries (newest first) and the completed ones' handles. */
    internal class History(val items: List<DownloadItem>, val handles: Map<String, FileHandle>)

    internal fun validHandle(h: FileHandle) = h.kind in FileHandle.KINDS && h.uriOrPath.isNotBlank()

    /**
     * The persisted history (pure JVM): the terminal entries of items in
     * order, duplicates and active ones skipped, at most [MAX_HISTORY]; a
     * completed entry carries its handle when handles has a valid one.
     */
    internal fun encodeHistory(items: List<DownloadItem>, handles: Map<String, FileHandle>): String {
        val arr = JSONArray()
        val seen = HashSet<String>()
        for (item in items) {
            if (arr.length() >= MAX_HISTORY) break
            if (item.id.isBlank() || !isTerminal(item.status) || !seen.add(item.id)) continue
            val o = JSONObject()
                .put("id", item.id)
                .put("pluginId", item.pluginId)
                .put("trackId", item.trackId)
                .put("title", item.title)
                .put("artist", item.artist)
                .put("quality", item.quality)
                .put("status", item.status)
                .put("bytesRead", item.bytesRead)
                .put("totalBytes", item.totalBytes)
                .put("fileName", item.fileName)
                .put("savedPath", item.savedPath)
                .put("errorCode", item.errorCode)
                .put("error", item.error)
                .put("album", item.album)
                .put("durationMs", item.durationMs)
                .put("artworkPath", item.artworkPath)
            val h = handles[item.id]
            if (item.status == COMPLETED && h != null && validHandle(h)) {
                o.put(
                    "handle",
                    JSONObject()
                        .put("kind", h.kind)
                        .put("uri", h.uriOrPath)
                        .put("tree", h.treeUri)
                        .put("size", h.sizeBytes)
                        .put("mime", h.mimeType),
                )
            }
            arr.put(o)
        }
        return JSONObject().put("v", HISTORY_VERSION).put("items", arr).toString()
    }

    /**
     * Reads [encodeHistory]'s JSON (pure JVM): a malformed entry (not an
     * object, no id, a non-terminal status, a duplicate id) is skipped, a
     * malformed handle dropped, malformed JSON is an empty history; at most
     * [MAX_HISTORY] entries.
     */
    internal fun decodeHistory(json: String?): History {
        val empty = History(emptyList(), emptyMap())
        if (json.isNullOrBlank()) return empty
        val arr = try {
            JSONObject(json).optJSONArray("items")
        } catch (t: Throwable) {
            null
        } ?: return empty
        val items = ArrayList<DownloadItem>()
        val out = HashMap<String, FileHandle>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            if (items.size >= MAX_HISTORY) break
            val o = arr.optJSONObject(i) ?: continue
            val item = try {
                decodeItem(o)
            } catch (t: Throwable) {
                null
            } ?: continue
            if (!seen.add(item.id)) continue
            items += item
            if (item.status == COMPLETED) {
                val h = o.optJSONObject("handle") ?: continue
                val size = if (h.isNull("size")) -1L else h.optLong("size", -1L).coerceAtLeast(-1L)
                val mime = if (h.isNull("mime")) "" else h.optString("mime", "")
                val handle = FileHandle(h.optString("kind"), h.optString("uri"), h.optString("tree"), size, mime)
                if (validHandle(handle)) out[item.id] = handle
            }
        }
        return History(items, out)
    }

    private fun decodeItem(o: JSONObject): DownloadItem? {
        val id = o.optString("id").trim()
        val status = o.optString("status")
        if (id.isEmpty() || !isTerminal(status)) return null
        return DownloadItem(
            id = id,
            pluginId = o.optString("pluginId"),
            trackId = o.optString("trackId"),
            title = o.optString("title"),
            artist = o.optString("artist"),
            quality = o.optString("quality"),
            status = status,
            bytesRead = o.optLong("bytesRead").coerceAtLeast(0L),
            totalBytes = o.optLong("totalBytes").coerceAtLeast(0L),
            fileName = o.optString("fileName"),
            savedPath = o.optString("savedPath"),
            errorCode = o.optString("errorCode"),
            error = o.optString("error"),
            album = o.optString("album"),
            durationMs = o.optLong("durationMs").coerceAtLeast(0L),
            artworkPath = o.optString("artworkPath"),
        )
    }
}

package mygo_core.listen

import android.os.Handler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import mygo_core.QueueTrack
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.NativeBridge
import mygo_core.runtime.TrackDownloader
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Transfers current-track artwork (<= 2 MiB) and lyrics JSON (<= 256 KiB) as ephemeral
 * room-scoped P2P blobs without blocking audio start or polluting local caches (spec §4.1).
 * Exposes ONLY the active room's dedicated `art/` subfolder via [activeArtworkRoot] so
 * [mygo_core.ui.ThemePalette] & [mygo_core.ui.ArtworkBitmaps] render friend covers without
 * widening access to audio/lyrics blobs or general cacheDir.
 */
internal class ListenExtrasTransfer(
    private val mainHandler: Handler,
    private val isRoomActive: (String) -> Boolean,
    private val onArtworkReady: (itemId: String, localPath: String) -> Unit,
    private val onLyricsReady: (itemId: String, lyricsJson: String) -> Unit,
    private val onSourceExtrasPublished: (itemId: String, playRev: Long, artBlobId: String, lyricsBlobId: String) -> Unit,
) {
    companion object {
        const val MAX_ARTWORK_BYTES = 2L shl 20 // 2 MiB
        const val MAX_LYRICS_BYTES = 256L shl 10 // 256 KiB

        @Volatile private var activeArtDir: File? = null

        /** Returns the single active room's `art/` directory while a room is active, else null. */
        fun activeArtworkRoot(): File? = activeArtDir
    }

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gen = AtomicLong(0L)

    @Volatile var activeSourcePluginId: String = ""; private set
    @Volatile private var srcArtBlobId = ""
    @Volatile private var srcLyricsBlobId = ""
    @Volatile private var srcArtFile: File? = null
    @Volatile private var srcArtDisplayFile: File? = null
    @Volatile private var srcLyricsFile: File? = null
    private var srcJob: Job? = null

    @Volatile private var recvItemId = ""
    @Volatile private var recvArtBlobId = ""
    @Volatile private var recvLyricsBlobId = ""
    @Volatile private var recvArtFile: File? = null
    @Volatile private var recvArtDisplayFile: File? = null
    @Volatile private var recvLyricsFile: File? = null
    @Volatile private var recvRoomDir: File? = null

    fun setActiveRoomDir(roomDir: File?) {
        activeArtDir = roomDir?.let { File(it, "art") }
    }

    private fun newId(prefix: String): String = prefix + "_" + UUID.randomUUID().toString().replace("-", "").take(12)

    private fun isInsideRoomDir(roomDir: File, candidate: File): Boolean = runCatching {
        val base = roomDir.canonicalFile.path
        candidate.canonicalFile.path.startsWith(base + File.separator)
    }.getOrDefault(false)

    private fun registerCompleteBlob(roomId: String, blobId: String, file: File, mime: String): Boolean {
        val reg = runCatching {
            JSONObject(
                NativeBridge.ltCall(
                    "blob_register",
                    JSONObject().put("roomId", roomId).put("blobId", blobId).put("path", file.absolutePath).put("mime", mime).toString(),
                ),
            )
        }.getOrNull() ?: return false
        if (!reg.optBoolean("ok")) return false
        val prog = runCatching {
            JSONObject(
                NativeBridge.ltCall(
                    "blob_progress",
                    JSONObject().put("roomId", roomId).put("blobId", blobId).put("writtenBytes", file.length()).put("state", "done").toString(),
                ),
            )
        }.getOrNull() ?: return false
        return prog.optBoolean("ok")
    }

    fun prepareSourceExtras(roomId: String, roomCacheDir: File, itemId: String, playRev: Long, realTrack: QueueTrack?) {
        cancelAll(roomId)
        if (realTrack == null) return
        val myGen = gen.incrementAndGet()
        activeSourcePluginId = realTrack.pluginId
        val stillCurrent = { gen.get() == myGen && isRoomActive(roomId) }

        srcJob = ioScope.launch {
            val artDir = File(roomCacheDir, "art").apply { mkdirs() }
            var regArtId = ""; var regArtFile: File? = null; var dispArtFile: File? = null
            var regLyricsId = ""; var regLyricsFile: File? = null
            try {
                val artSourcePath = runCatching {
                    if (realTrack.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID) {
                        TrackDownloader.resolvePlayableOffline(realTrack.trackId).also { it.treeUri?.let(TrackDownloader::releaseTreeRef) }.artworkPath
                    } else if (realTrack.artworkUrl.isNotBlank()) {
                        BridgeCoordinator.resolveArtwork(realTrack.pluginId, realTrack.artworkUrl, 512L)
                    } else ""
                }.getOrDefault("")

                if (stillCurrent() && artSourcePath.isNotEmpty()) {
                    val src = File(artSourcePath)
                    if (src.isFile && src.length() in 1..MAX_ARTWORK_BYTES) {
                        val aid = newId("a")
                        val dest = File(roomCacheDir, aid)
                        val disp = File(artDir, aid)
                        val copied = runCatching { src.copyTo(dest, overwrite = true); src.copyTo(disp, overwrite = true); true }.getOrDefault(false)
                        if (copied && stillCurrent() && registerCompleteBlob(roomId, aid, dest, "image/jpeg")) {
                            regArtId = aid; regArtFile = dest; dispArtFile = disp
                            if (stillCurrent()) {
                                srcArtBlobId = aid; srcArtFile = dest; srcArtDisplayFile = disp
                                mainHandler.post { if (stillCurrent()) onArtworkReady(itemId, disp.absolutePath) }
                            }
                        } else {
                            runCatching { dest.delete() }; runCatching { disp.delete() }
                        }
                    }
                }

                val lyricsRaw = runCatching {
                    if (realTrack.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID) TrackDownloader.offlineLyrics(realTrack.trackId)
                    else BridgeCoordinator.callBlocking(realTrack.pluginId, "lyrics", JSONObject().put("id", realTrack.trackId).toString())
                }.getOrDefault("").trim()

                if (stillCurrent() && lyricsRaw.isNotEmpty()) {
                    val bytes = lyricsRaw.toByteArray(Charsets.UTF_8)
                    if (bytes.size in 1..MAX_LYRICS_BYTES) {
                        val lid = newId("l")
                        val dest = File(roomCacheDir, lid)
                        val written = runCatching { dest.writeBytes(bytes); true }.getOrDefault(false)
                        if (written && stillCurrent() && registerCompleteBlob(roomId, lid, dest, "application/json")) {
                            regLyricsId = lid; regLyricsFile = dest
                            if (stillCurrent()) {
                                srcLyricsBlobId = lid; srcLyricsFile = dest
                                mainHandler.post { if (stillCurrent()) onLyricsReady(itemId, lyricsRaw) }
                            }
                        } else {
                            runCatching { dest.delete() }
                        }
                    }
                }

                if (stillCurrent() && (regArtId.isNotEmpty() || regLyricsId.isNotEmpty())) {
                    mainHandler.post { if (stillCurrent()) onSourceExtrasPublished(itemId, playRev, regArtId, regLyricsId) }
                }
            } finally {
                if (!stillCurrent()) {
                    if (regArtId.isNotEmpty() && isRoomActive(roomId)) {
                        runCatching { NativeBridge.ltCall("blob_revoke", JSONObject().put("roomId", roomId).put("blobId", regArtId).toString()) }
                    }
                    if (regLyricsId.isNotEmpty() && isRoomActive(roomId)) {
                        runCatching { NativeBridge.ltCall("blob_revoke", JSONObject().put("roomId", roomId).put("blobId", regLyricsId).toString()) }
                    }
                    runCatching { regArtFile?.delete() }; runCatching { dispArtFile?.delete() }; runCatching { regLyricsFile?.delete() }
                }
            }
        }
    }

    fun syncReceiverExtras(roomId: String, roomCacheDir: File, itemId: String, meta: LtBlobMeta) {
        if (recvItemId != itemId) {
            cancelReceiver(roomId)
            recvItemId = itemId
        }
        recvRoomDir = roomCacheDir
        if (meta.artBlobId.isNotEmpty() && meta.artBlobId != recvArtBlobId && LtBlobMeta.isValidBlobId(meta.artBlobId)) {
            if (recvArtBlobId.isNotEmpty()) cancelSingleRecvArt(roomId)
            startPullExtra(roomId, roomCacheDir, meta.artBlobId, MAX_ARTWORK_BYTES)?.let { dest ->
                recvArtBlobId = meta.artBlobId; recvArtFile = dest
            }
        }
        if (meta.lyricsBlobId.isNotEmpty() && meta.lyricsBlobId != recvLyricsBlobId && LtBlobMeta.isValidBlobId(meta.lyricsBlobId)) {
            if (recvLyricsBlobId.isNotEmpty()) cancelSingleRecvLyrics(roomId)
            startPullExtra(roomId, roomCacheDir, meta.lyricsBlobId, MAX_LYRICS_BYTES)?.let { dest ->
                recvLyricsBlobId = meta.lyricsBlobId; recvLyricsFile = dest
            }
        }
    }

    private fun startPullExtra(roomId: String, roomCacheDir: File, blobId: String, maxBytes: Long): File? {
        val env = runCatching {
            JSONObject(
                NativeBridge.ltCall(
                    "blob_pull",
                    JSONObject().put("roomId", roomId).put("blobId", blobId).put("expectedLength", -1L).put("maxBytes", maxBytes).toString(),
                ),
            )
        }.getOrNull() ?: return null
        if (!env.optBoolean("ok")) return null
        val path = env.optJSONObject("data")?.optString("path").orEmpty()
        val f = File(path)
        if (path.isEmpty() || !isInsideRoomDir(roomCacheDir, f)) {
            runCatching { NativeBridge.ltCall("blob_cancel_pull", JSONObject().put("roomId", roomId).put("blobId", blobId).toString()) }
            return null
        }
        return f
    }

    /** Returns true if this blob.progress event belonged to an extras pull (artwork/lyrics). */
    fun onBlobProgress(ev: JSONObject): Boolean {
        val bid = ev.optString("blobId")
        val state = ev.optString("state")
        val roomDir = recvRoomDir
        if (bid.isNotEmpty() && bid == recvArtBlobId) {
            if (state == "done") {
                val f = recvArtFile
                if (f != null && roomDir != null && isInsideRoomDir(roomDir, f) && f.isFile && f.length() <= MAX_ARTWORK_BYTES) {
                    val artDir = File(roomDir, "art").apply { mkdirs() }
                    val disp = File(artDir, bid)
                    if (runCatching { f.copyTo(disp, overwrite = true); true }.getOrDefault(false)) {
                        recvArtDisplayFile?.takeIf { it != disp }?.delete()
                        recvArtDisplayFile = disp
                        onArtworkReady(recvItemId, disp.absolutePath)
                    }
                }
            } else if (state == "aborted") {
                recvArtBlobId = ""
            }
            return true
        }
        if (bid.isNotEmpty() && bid == recvLyricsBlobId) {
            if (state == "done") {
                val f = recvLyricsFile
                if (f != null && roomDir != null && isInsideRoomDir(roomDir, f) && f.isFile && f.length() <= MAX_LYRICS_BYTES) {
                    val text = runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("")
                    if (text.isNotEmpty()) onLyricsReady(recvItemId, text)
                }
            } else if (state == "aborted") {
                recvLyricsBlobId = ""
            }
            return true
        }
        return false
    }

    fun cancelAll(roomId: String) {
        gen.incrementAndGet()
        activeSourcePluginId = ""
        srcJob?.cancel(); srcJob = null
        val aId = srcArtBlobId; val lId = srcLyricsBlobId
        srcArtBlobId = ""; srcLyricsBlobId = ""
        if (roomId.isNotEmpty()) {
            if (aId.isNotEmpty()) runCatching { NativeBridge.ltCall("blob_revoke", JSONObject().put("roomId", roomId).put("blobId", aId).toString()) }
            if (lId.isNotEmpty()) runCatching { NativeBridge.ltCall("blob_revoke", JSONObject().put("roomId", roomId).put("blobId", lId).toString()) }
        }
        srcArtFile?.delete(); srcArtFile = null
        srcArtDisplayFile?.delete(); srcArtDisplayFile = null
        srcLyricsFile?.delete(); srcLyricsFile = null
        cancelReceiver(roomId)
    }

    private fun cancelSingleRecvArt(roomId: String) {
        val roomDir = recvRoomDir; val aId = recvArtBlobId; recvArtBlobId = ""
        if (roomId.isNotEmpty() && aId.isNotEmpty()) runCatching { NativeBridge.ltCall("blob_cancel_pull", JSONObject().put("roomId", roomId).put("blobId", aId).toString()) }
        recvArtFile?.let { if (roomDir != null && isInsideRoomDir(roomDir, it)) it.delete() }; recvArtFile = null
        recvArtDisplayFile?.let { if (roomDir != null && isInsideRoomDir(roomDir, it)) it.delete() }; recvArtDisplayFile = null
    }

    private fun cancelSingleRecvLyrics(roomId: String) {
        val roomDir = recvRoomDir; val lId = recvLyricsBlobId; recvLyricsBlobId = ""
        if (roomId.isNotEmpty() && lId.isNotEmpty()) runCatching { NativeBridge.ltCall("blob_cancel_pull", JSONObject().put("roomId", roomId).put("blobId", lId).toString()) }
        recvLyricsFile?.let { if (roomDir != null && isInsideRoomDir(roomDir, it)) it.delete() }; recvLyricsFile = null
    }

    private fun cancelReceiver(roomId: String) {
        recvItemId = ""
        cancelSingleRecvArt(roomId)
        cancelSingleRecvLyrics(roomId)
        recvRoomDir = null
    }
}

package mygo_core.listen

import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import mygo_core.QueueSnapshot
import mygo_core.QueueTrack
import mygo_core.player.MyGoMediaSessionService
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.NativeBridge
import mygo_core.runtime.TrackDownloader
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** What the background prefetchers read from [ListenController] (main thread only). */
internal interface LtRoomPort {
    val roomId: String
    val roomDir: File?
    val localPeerId: String
    val remotePeerId: String
    val connected: Boolean
    val snapshot: LtWireSnapshot
    fun isRoomActive(id: String): Boolean
    /** Calibrated room clock now, or null while it is not calibrated. */
    fun roomNowMs(): Long?
    fun privateTrack(itemId: String): QueueTrack?
    fun send(type: String, payload: JSONObject)
}

/**
 * Android side of the room's background work: the next-track preload ([LtNextPreloader], 70% of
 * the current track) and queue cover prefetch ([LtQueueArtPrefetch]). Owns their fills, pulls,
 * files and timers; every wire payload carries only room item ids and blob descriptors (§3.3).
 * Covers are shown through `lt-art:<blobId>` artwork refs resolved inside the active room's
 * `art/` directory only ([resolveDisplay]). Main thread only (IO work hops back via [mainHandler]).
 */
@OptIn(UnstableApi::class)
internal class ListenPrefetch(
    private val svc: MyGoMediaSessionService,
    private val transfer: ListenBlobTransfer,
    private val mainHandler: Handler,
    private val port: LtRoomPort,
) {
    companion object {
        const val ART_REF_PREFIX = "lt-art:"
        private const val ART_PX = 512L

        /** Local cover file for an `lt-art:` ref, confined to the active room's `art/` dir; "" otherwise. */
        fun resolveDisplay(ref: String): String = resolveDisplayIn(ListenExtrasTransfer.activeArtworkRoot(), ref)

        internal fun resolveDisplayIn(root: File?, ref: String): String {
            if (root == null || !ref.startsWith(ART_REF_PREFIX)) return ""
            val blobId = ref.removePrefix(ART_REF_PREFIX)
            if (!LtBlobMeta.isValidBlobId(blobId)) return ""
            return File(root, blobId).takeIf { it.isFile }?.absolutePath.orEmpty()
        }
    }

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ---- next-track preload ----------------------------------------------------------------

    private val preloadFx: LtNextPreloader.Effects<LtSourceFill, LtBlobHandle> = object : LtNextPreloader.Effects<LtSourceFill, LtBlobHandle> {
        override val localPeerId: String get() = port.localPeerId
        override val connected: Boolean get() = port.connected
        override fun roomNowMs(): Long? = port.roomNowMs()
        override fun currentSettled(): Boolean =
            transfer.activeSourceHandle?.state != LtBlobState.FILLING && transfer.activeRecvHandle?.state != LtBlobState.FILLING
        override fun schedule(delayMs: Long) { mainHandler.removeCallbacks(tick); mainHandler.postDelayed(tick, delayMs) }
        override fun cancelSchedule() = mainHandler.removeCallbacks(tick)

        override fun startFill(item: LtWireItem): LtSourceFill? {
            val real = port.privateTrack(item.itemId)?.takeIf { !it.remoteMode } ?: return null
            val dir = port.roomDir ?: return null
            val blobId = transfer.newBlobId()
            val fill = LtSourceFill(port.roomId, item.itemId, real.pluginId, LtBlobHandle(blobId, File(dir, blobId)))
            fill.listener = object : LtSourceFill.Listener {
                override fun onReady(fill: LtSourceFill, meta: LtBlobMeta) = preload.onFillReady(fill, meta)
                override fun onFailed(fill: LtSourceFill, error: Throwable) = preload.onFillFailed(fill)
            }
            fill.start(transfer.ioScope, mainHandler, port::isRoomActive) { transfer.resolveUpstream(real, bypassCache = false) }
            return fill
        }

        override fun pluginOf(fill: LtSourceFill): String = fill.pluginId
        override fun killFill(fill: LtSourceFill) = fill.kill()
        override fun announce(itemId: String, meta: LtBlobMeta) = port.send("source.preload", LtPreloadPlan.announcePayload(itemId, meta))
        override fun announceRevoke(itemId: String, blobId: String) = port.send("source.preloadRevoke", LtPreloadPlan.revokePayload(itemId, blobId))

        override fun startPull(meta: LtBlobMeta): LtBlobHandle? {
            if (isCurrentAudioBlob(meta.blobId)) return null
            val dir = port.roomDir ?: return null
            val file = startPullInto(dir, meta.blobId, meta.length, LtBlobFiller.MAX_AUDIO_BLOB_BYTES) ?: return null
            return LtBlobHandle(meta.blobId, file, expectedLength = if (meta.length > 0L) meta.length else C.LENGTH_UNSET.toLong())
        }

        override fun cancelPull(pull: LtBlobHandle) {
            pull.markAborted("superseded")
            ltCall("blob_cancel_pull", pull.blobId)
            port.roomDir?.let { dir -> if (isInside(dir, pull.file)) pull.file.delete() }
        }
    }
    private val preload: LtNextPreloader<LtSourceFill, LtBlobHandle> = LtNextPreloader(preloadFx)
    private val tick: Runnable = Runnable { if (port.isRoomActive(port.roomId)) preload.evaluate(port.snapshot) }

    // ---- queue cover prefetch --------------------------------------------------------------

    private var artGen = 0L
    private var artJob: Job? = null

    private val artFx: LtQueueArtPrefetch.Effects = object : LtQueueArtPrefetch.Effects {
        override val localPeerId: String get() = port.localPeerId
        override val connected: Boolean get() = port.connected
        override fun pluginOf(itemId: String): String = port.privateTrack(itemId)?.pluginId.orEmpty()

        override fun resolve(itemId: String) {
            val real = port.privateTrack(itemId)
            val dir = port.roomDir
            if (real == null || dir == null) { mainHandler.post { art.onResolveFailed(itemId) }; return }
            val roomId = port.roomId
            val myGen = ++artGen
            artJob = ioScope.launch {
                var published: Pair<String, Long>? = null
                try {
                    published = publishCover(roomId, dir, real)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
                val result = published
                mainHandler.post {
                    if (artGen != myGen || !port.isRoomActive(roomId)) {
                        result?.let { (blobId, _) -> ltCall("blob_revoke", blobId, roomId); deleteFiles(dir, blobId) }
                    } else if (result == null) {
                        art.onResolveFailed(itemId)
                    } else {
                        art.onResolved(itemId, result.first, result.second)
                    }
                }
            }
        }

        override fun cancelResolve() { artGen++; artJob?.cancel(); artJob = null }
        override fun announce(payload: JSONObject) = port.send("source.queueArt", payload)
        override fun announceRevoke(itemIds: List<String>) = port.send("source.queueArtRevoke", LtQueueArtPrefetch.revokePayload(itemIds))
        override fun revoke(blobId: String) { ltCall("blob_revoke", blobId) }
        override fun pull(blobId: String): Boolean {
            if (isAnyAudioBlob(blobId)) return false
            val dir = port.roomDir ?: return false
            return startPullInto(dir, blobId, -1L, LtQueueArtPrefetch.MAX_ART_BYTES) != null
        }
        override fun cancelPull(blobId: String) { ltCall("blob_cancel_pull", blobId) }
        override fun delete(blobId: String) { port.roomDir?.let { deleteFiles(it, blobId) } }
        override fun changed() { svc.pq.touchDisplay(); svc.publisher.publish() }
    }
    private val art: LtQueueArtPrefetch = LtQueueArtPrefetch(artFx)

    /** Copies [real]'s cover (<= 1 MiB) into the room's `art/` dir and registers it; (blobId, bytes) or null. IO thread. */
    private suspend fun publishCover(roomId: String, dir: File, real: QueueTrack): Pair<String, Long>? {
        val path = when {
            real.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID -> TrackDownloader.offlineArtworkFor(real.trackId)
            real.artworkUrl.isNotBlank() -> BridgeCoordinator.resolveArtwork(real.pluginId, real.artworkUrl, ART_PX)
            else -> ""
        }
        val src = File(path)
        if (path.isEmpty() || !src.isFile || src.length() !in 1..LtQueueArtPrefetch.MAX_ART_BYTES) return null
        val blobId = "a_" + UUID.randomUUID().toString().replace("-", "").take(12)
        val disp = File(File(dir, "art").apply { mkdirs() }, blobId)
        src.copyTo(disp, overwrite = true)
        val ok = ltOk("blob_register", JSONObject().put("roomId", roomId).put("blobId", blobId).put("path", disp.absolutePath).put("mime", "image/jpeg")) &&
            ltOk("blob_progress", JSONObject().put("roomId", roomId).put("blobId", blobId).put("writtenBytes", disp.length()).put("state", "done"))
        if (!ok) { disp.delete(); return null }
        return blobId to disp.length()
    }

    private fun finishArtPull(blobId: String) {
        val dir = port.roomDir ?: return art.onPullFailed(blobId)
        val pulled = File(dir, blobId)
        val size = if (pulled.isFile) pulled.length() else 0L
        if (size !in 1..LtQueueArtPrefetch.MAX_ART_BYTES) { art.onPullFailed(blobId); return }
        val disp = File(File(dir, "art").apply { mkdirs() }, blobId)
        val moved = pulled.renameTo(disp) || runCatching { pulled.copyTo(disp, overwrite = true); pulled.delete(); true }.getOrDefault(false)
        if (moved) art.onPulled(blobId, size) else art.onPullFailed(blobId)
    }

    // ---- controller hooks ------------------------------------------------------------------

    fun onSnapshot(snap: LtWireSnapshot) { preload.onSnapshot(snap); art.onSnapshot(snap) }

    /** Handles `source.preload` / `source.queueArt` (and revocations); false for any other message type. */
    fun onWire(msgType: String, payload: JSONObject): Boolean = when (msgType) {
        "source.preload" -> {
            LtPreloadPlan.parseAnnounce(payload)?.takeUnless { isCurrentAudioBlob(it.second.blobId) }
                ?.let { (itemId, meta) -> preload.onAnnounce(port.snapshot, port.remotePeerId, itemId, meta) }
            true
        }
        "source.preloadRevoke" -> {
            LtPreloadPlan.parseRevoke(payload)?.let { (itemId, blobId) -> preload.onRemoteRevoke(port.snapshot, port.remotePeerId, itemId, blobId) }
            true
        }
        "source.queueArt" -> {
            art.onAnnounce(port.remotePeerId, LtQueueArtPrefetch.parseAnnounce(payload).filterNot { isAnyAudioBlob(it.second) })
            true
        }
        "source.queueArtRevoke" -> { art.onRemoteRevoke(port.remotePeerId, LtQueueArtPrefetch.parseRevoke(payload)); true }
        else -> false
    }

    /** Routes a blob.progress event of a preload or cover pull; false when it belongs to someone else. */
    fun onBlobProgress(ev: JSONObject): Boolean {
        val blobId = ev.optString("blobId")
        if (blobId.isEmpty() || blobId == transfer.activeRecvBlobId) return false
        val state = ev.optString("state")
        preload.receiverPull(blobId)?.let { handle ->
            val written = ev.optLong("writtenBytes", 0L)
            when (state) {
                "filling" -> handle.updateProgress(written)
                "done" -> handle.markDone(written)
                "aborted" -> preload.onReceiverAborted(blobId)
            }
            return true
        }
        if (!art.isPull(blobId)) return false
        if (state == "done") finishArtPull(blobId) else if (state == "aborted") art.onPullFailed(blobId)
        return true
    }

    fun onConnected() { preload.resend(); art.resend(); preload.evaluate(port.snapshot) }
    fun onDisconnected() { preload.cancelAll(); art.onDisconnected() }
    fun onPeerLeft() { preload.onPeerGone(); art.onDisconnected() }
    fun onPluginRevoked(pluginId: String) { preload.onPluginRevoked(pluginId); art.onPluginRevoked(pluginId) }
    fun cancelAll() { preload.cancelAll(); art.cancelAll() }

    /** Promotion of this peer's preload fill for [itemId], or null. */
    fun takeSource(itemId: String): LtSourceFill? = preload.takeSource(itemId)

    /** Promotion of the running preload pull of [blobId], or null. */
    fun takeReceiver(blobId: String): LtBlobHandle? = preload.takeReceiver(blobId)

    /** The prefetched cover of [itemId] on this device, or "". */
    fun artworkPathFor(itemId: String): String = art.blobFor(itemId)?.let { resolveDisplay(ART_REF_PREFIX + it) }.orEmpty()

    /** The room queue for the UI, prefetched covers attached as `lt-art:` refs (never on the wire, never persisted). */
    fun decorate(snapshot: QueueSnapshot): QueueSnapshot =
        snapshot.copy(tracks = snapshot.tracks.map { t -> art.blobFor(t.itemId)?.let { t.copy(artworkUrl = ART_REF_PREFIX + it) } ?: t })

    // ---- helpers ---------------------------------------------------------------------------

    private fun isCurrentAudioBlob(blobId: String): Boolean =
        blobId.isNotEmpty() && (blobId == port.snapshot.blob?.blobId || blobId == transfer.activeRecvBlobId || blobId == transfer.activeSourceBlobId)

    private fun isAnyAudioBlob(blobId: String): Boolean =
        isCurrentAudioBlob(blobId) || (blobId.isNotEmpty() && (blobId == preload.receiverBlobId || blobId == preload.sourceBlobId))

    private fun startPullInto(dir: File, blobId: String, expectedLength: Long, maxBytes: Long): File? {
        val req = JSONObject().put("roomId", port.roomId).put("blobId", blobId).put("expectedLength", expectedLength).put("maxBytes", maxBytes)
        val env = runCatching { JSONObject(NativeBridge.ltCall("blob_pull", req.toString())) }.getOrNull() ?: return null
        if (!env.optBoolean("ok")) return null
        val path = env.optJSONObject("data")?.optString("path").orEmpty()
        val file = File(path)
        if (path.isEmpty() || !isInside(dir, file)) { ltCall("blob_cancel_pull", blobId); return null }
        return file
    }

    private fun deleteFiles(dir: File, blobId: String) {
        if (!LtBlobMeta.isValidBlobId(blobId)) return
        for (f in listOf(File(dir, blobId), File(File(dir, "art"), blobId))) if (isInside(dir, f)) runCatching { f.delete() }
    }

    private fun isInside(dir: File, candidate: File): Boolean = runCatching {
        candidate.canonicalFile.path.startsWith(dir.canonicalFile.path + File.separator)
    }.getOrDefault(false)

    private fun ltCall(op: String, blobId: String, roomId: String = port.roomId) {
        if (roomId.isEmpty()) return
        runCatching { NativeBridge.ltCall(op, JSONObject().put("roomId", roomId).put("blobId", blobId).toString()) }
    }

    private fun ltOk(op: String, params: JSONObject): Boolean =
        runCatching { JSONObject(NativeBridge.ltCall(op, params.toString())).optBoolean("ok") }.getOrDefault(false)
}

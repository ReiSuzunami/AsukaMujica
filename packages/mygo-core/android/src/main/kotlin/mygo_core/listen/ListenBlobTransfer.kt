package mygo_core.listen

import android.net.Uri
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ContentDataSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import mygo_core.QueueTrack
import mygo_core.player.MyGoMediaSessionService
import mygo_core.player.StreamDataSources
import mygo_core.player.trackMetadata
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.NativeBridge
import mygo_core.runtime.TrackDownloader
import mygo_core.runtime.VirtualSpawnManager
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Owns source-peer LtBlob filling and receiving-peer LtBlob pull-on-demand + Media3 handoff.
 * Guarantees file creation + Go registration before source.ready, strict room-dir confinement
 * for received blobs, fill-scoped cleanup ([LtSourceFill.kill]), one-shot 403/410 bypassCache
 * replacement, and promotion of a next-track preload (source fill or receiver pull) in place.
 */
@OptIn(UnstableApi::class)
internal class ListenBlobTransfer(
    private val svc: MyGoMediaSessionService,
    private val mainHandler: Handler,
    private val isRoomActive: (String) -> Boolean,
    private val onSourceReady: (itemId: String, playRev: Long, meta: LtBlobMeta, replacingOld: String?) -> Unit,
    private val onSourceFailed: (itemId: String, playRev: Long, reason: String) -> Unit,
    private val onReceiverTransportAbort: (blobId: String, errorCode: String) -> Unit,
) {
    internal val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The private preparation behind the active source fill (never on the wire). */
    private class SourceCtx(
        val roomId: String,
        val roomCacheDir: File,
        val wireItem: LtWireItem,
        val realTrack: QueueTrack,
        val playRev: Long,
        val bypassCache: Boolean,
        val replacingOld: String?,
    )

    private var activeFill: LtSourceFill? = null
    private var activeCtx: SourceCtx? = null
    val activeSourceBlobId: String get() = activeFill?.blobId.orEmpty()
    val activeSourceHandle: LtBlobHandle? get() = activeFill?.handle
    val activeSourceMeta: LtBlobMeta? get() = activeFill?.meta
    val activeSourcePluginId: String get() = activeFill?.pluginId.orEmpty()
    val activeSourceItemId: String get() = activeCtx?.wireItem?.itemId.orEmpty()
    val activeSourcePlayRev: Long get() = activeCtx?.playRev ?: -1L
    val activeSourceReplacingOld: String? get() = activeCtx?.replacingOld

    @Volatile var activeRecvBlobId: String = ""; private set
    @Volatile var activeRecvHandle: LtBlobHandle? = null; private set
    @Volatile private var activeRecvRoomDir: File? = null

    fun newBlobId(): String = "b_" + UUID.randomUUID().toString().replace("-", "").take(12)

    private fun isInsideRoomDir(roomDir: File, candidate: File): Boolean = runCatching {
        val base = roomDir.canonicalFile.path
        val target = candidate.canonicalFile.path
        target.startsWith(base + File.separator)
    }.getOrDefault(false)

    fun startSourcePreparation(
        roomId: String,
        roomCacheDir: File,
        wireItem: LtWireItem,
        realTrack: QueueTrack?,
        forPlayRev: Long,
        bypassCache: Boolean,
        replacingOldBlobId: String?,
    ) {
        cancelSource(roomId)
        if (realTrack == null) { onSourceFailed(wireItem.itemId, forPlayRev, "missing_private_track"); return }
        if (realTrack.remoteMode) { onSourceFailed(wireItem.itemId, forPlayRev, "unsupported"); return }
        val blobId = newBlobId()
        val fill = LtSourceFill(roomId, wireItem.itemId, realTrack.pluginId, LtBlobHandle(blobId, File(roomCacheDir, blobId)))
        val ctx = SourceCtx(roomId, roomCacheDir, wireItem, realTrack, forPlayRev, bypassCache, replacingOldBlobId)
        activeFill = fill; activeCtx = ctx
        fill.listener = activeListener(ctx)
        fill.start(ioScope, mainHandler, isRoomActive) { resolveUpstream(realTrack, bypassCache) }
    }

    /**
     * Promotes a next-track preload fill to the active source for [wireItem] at [forPlayRev]
     * without restarting it: source.ready goes out at once when its first chunk is already
     * registered, else when it arrives.
     */
    fun adoptPreloaded(fill: LtSourceFill, roomCacheDir: File, wireItem: LtWireItem, realTrack: QueueTrack?, forPlayRev: Long) {
        if (realTrack == null || !fill.alive || fill.itemId != wireItem.itemId) {
            fill.kill()
            startSourcePreparation(fill.roomId, roomCacheDir, wireItem, realTrack, forPlayRev, false, null)
            return
        }
        cancelSource(fill.roomId)
        val ctx = SourceCtx(fill.roomId, roomCacheDir, wireItem, realTrack, forPlayRev, false, null)
        activeFill = fill; activeCtx = ctx
        fill.listener = activeListener(ctx)
        fill.meta?.let { meta -> mainHandler.post { if (activeFill === fill && fill.alive) onSourceReady(wireItem.itemId, forPlayRev, meta, null) } }
    }

    private fun activeListener(ctx: SourceCtx) = object : LtSourceFill.Listener {
        override fun onReady(fill: LtSourceFill, meta: LtBlobMeta) {
            if (activeFill === fill) onSourceReady(ctx.wireItem.itemId, ctx.playRev, meta, ctx.replacingOld)
        }

        override fun onFailed(fill: LtSourceFill, error: Throwable) {
            if (activeFill !== fill) return
            // One-shot 403/410 expired-URL recovery: bypass cache and issue source.replaceBlob if already playing.
            if (!ctx.bypassCache && LtBlobFiller.isHttpExpiredError(error)) {
                val oldToReplace = if (fill.meta != null) fill.blobId else ctx.replacingOld
                startSourcePreparation(ctx.roomId, ctx.roomCacheDir, ctx.wireItem, ctx.realTrack, ctx.playRev, true, oldToReplace)
            } else {
                onSourceFailed(ctx.wireItem.itemId, ctx.playRev, BridgeCoordinator.codeOf(error))
            }
        }
    }

    /** Resolves [track]'s private upstream (offline content:// or progressive stream); HLS/DASH throws. */
    fun resolveUpstream(track: QueueTrack, bypassCache: Boolean): LtUpstream {
        if (track.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID) {
            val offline = TrackDownloader.resolvePlayableOffline(track.trackId)
            return LtUpstream(ContentDataSource(svc), offline.uri, offline.mimeType ?: "audio/mpeg", treeUri = offline.treeUri)
        }
        val stream = svc.loader.resolveStreamForListen(track)
        if (stream.adaptive) {
            stream.relayInstanceId?.let { VirtualSpawnManager.releaseRelay(it) }
            throw IllegalStateException("HLS/DASH unsupported in Listen Together Phase 1")
        }
        val factory = StreamDataSources.upstreamFactory(svc, stream, bypassCache = bypassCache)
        return LtUpstream(
            ds = factory.createDataSource(),
            uri = Uri.parse(stream.url),
            mime = stream.mimeType ?: "audio/mpeg",
            relayInstanceId = stream.relayInstanceId,
        )
    }

    /** Guest reconnect: re-send a source.ready / source.replaceBlob the host may have missed. */
    fun resendActiveSource(snap: LtWireSnapshot) {
        val meta = activeSourceMeta ?: return
        if (activeSourceItemId != snap.currentItemId || activeSourcePlayRev != snap.playRev) return
        val repOld = activeSourceReplacingOld
        if (snap.phase == LtPhase.PREPARING) onSourceReady(snap.currentItemId, snap.playRev, meta, null)
        else if (snap.phase == LtPhase.PLAYING && repOld != null && snap.blob?.blobId == repOld) onSourceReady(snap.currentItemId, snap.playRev, meta, repOld)
    }

    fun startPlayback(
        track: QueueTrack,
        handle: LtBlobHandle,
        mimeType: String,
        startPositionMs: Long,
        playWhenReady: Boolean,
        isSourcePeer: Boolean,
    ) {
        val item = MediaItem.Builder()
            .setMediaId(track.itemId)
            .setUri("lt://${handle.blobId}")
            .apply { if (mimeType.isNotBlank()) setMimeType(mimeType) }
            .setMediaMetadata(trackMetadata(track, ""))
            .build()
        val source = ProgressiveMediaSource.Factory(LtBlobDataSource.Factory(handle)).createMediaSource(item)
        svc.loader.applyLtPrepared(track, source, startPositionMs, playWhenReady, isSourcePeer)
        // Seeded room item: reuse the private cover at once so it never flashes to a placeholder.
        svc.listen.handoffArtworkFor(track.itemId).takeIf { it.isNotEmpty() }?.let { svc.loader.updateLtArtwork(track.itemId, it) }
    }

    fun startReceiverPullAndPlay(
        roomId: String,
        roomCacheDir: File,
        wireItem: LtWireItem,
        meta: LtBlobMeta,
        startPositionMs: Long,
        playWhenReady: Boolean,
        preloaded: LtBlobHandle? = null,
    ): Boolean {
        cancelReceiver(roomId)
        if (!LtBlobMeta.isValidBlobId(meta.blobId)) return false
        if (preloaded != null && preloaded.blobId == meta.blobId && isInsideRoomDir(roomCacheDir, preloaded.file)) {
            // Next-track preload: its pull is already running (or done) into the room dir.
            activeRecvBlobId = meta.blobId; activeRecvHandle = preloaded; activeRecvRoomDir = roomCacheDir
            startPlayback(wireItem.toDisplayQueueTrack(), preloaded, meta.mime, startPositionMs, playWhenReady, isSourcePeer = false)
            return true
        }
        val pullEnv = runCatching {
            JSONObject(
                NativeBridge.ltCall(
                    "blob_pull",
                    JSONObject().put("roomId", roomId).put("blobId", meta.blobId).put("expectedLength", meta.length).toString(),
                ),
            )
        }.getOrNull()
        if (pullEnv == null || !pullEnv.optBoolean("ok")) {
            onReceiverTransportAbort(meta.blobId, "transport")
            return false
        }
        val destPath = pullEnv.optJSONObject("data")?.optString("path").orEmpty()
        val destFile = File(destPath)
        if (destPath.isEmpty() || !isInsideRoomDir(roomCacheDir, destFile)) {
            runCatching { NativeBridge.ltCall("blob_cancel_pull", JSONObject().put("roomId", roomId).put("blobId", meta.blobId).toString()) }
            onReceiverTransportAbort(meta.blobId, "invalid_path")
            return false
        }
        val expectedLen = if (meta.length > 0L) meta.length else C.LENGTH_UNSET.toLong()
        val handle = LtBlobHandle(meta.blobId, destFile, expectedLength = expectedLen)
        activeRecvBlobId = meta.blobId
        activeRecvHandle = handle
        activeRecvRoomDir = roomCacheDir
        startPlayback(wireItem.toDisplayQueueTrack(), handle, meta.mime, startPositionMs, playWhenReady, isSourcePeer = false)
        return true
    }

    fun onRecvBlobProgress(ev: JSONObject) {
        val handle = activeRecvHandle ?: return
        val bid = ev.optString("blobId")
        if (bid != activeRecvBlobId) return
        val written = ev.optLong("writtenBytes", 0L)
        when (ev.optString("state")) {
            "filling" -> handle.updateProgress(written)
            "done" -> handle.markDone(written)
            "aborted" -> {
                val code = ev.optString("errorCode", "aborted")
                handle.markAborted(code)
                if (code != "gone") onReceiverTransportAbort(bid, code)
            }
        }
    }

    fun cancelSource(@Suppress("UNUSED_PARAMETER") roomId: String) {
        val fill = activeFill
        activeFill = null; activeCtx = null
        fill?.kill()
    }

    fun cancelReceiver(roomId: String) {
        val oldId = activeRecvBlobId
        val roomDir = activeRecvRoomDir
        activeRecvBlobId = ""
        activeRecvHandle?.markAborted("superseded")
        val oldFile = activeRecvHandle?.file
        activeRecvHandle = null
        activeRecvRoomDir = null
        if (oldId.isNotEmpty() && roomId.isNotEmpty()) {
            runCatching { NativeBridge.ltCall("blob_cancel_pull", JSONObject().put("roomId", roomId).put("blobId", oldId).toString()) }
        }
        if (oldFile != null && roomDir != null && isInsideRoomDir(roomDir, oldFile)) {
            oldFile.delete()
        }
    }
}

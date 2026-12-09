package mygo_core.listen

import android.net.Uri
import android.os.Handler
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ContentDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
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
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns source-peer LtBlob filling and receiving-peer LtBlob pull-on-demand + Media3 handoff.
 * Guarantees file creation + Go registration before source.ready, strict room-dir confinement
 * for received blobs, generation-scoped cleanup, and one-shot 403/410 bypassCache replacement.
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
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sourceGen = AtomicLong(0L)

    @Volatile var activeSourceBlobId: String = ""; private set
    @Volatile var activeSourceHandle: LtBlobHandle? = null; private set
    @Volatile var activeSourceMeta: LtBlobMeta? = null; private set
    @Volatile var activeSourcePluginId: String = ""; private set
    @Volatile var activeSourceItemId: String = ""; private set
    @Volatile var activeSourcePlayRev: Long = -1L; private set
    @Volatile var activeSourceReplacingOld: String? = null; private set
    private var activeSourceFillerJob: Job? = null

    @Volatile var activeRecvBlobId: String = ""; private set
    @Volatile var activeRecvHandle: LtBlobHandle? = null; private set
    @Volatile private var activeRecvRoomDir: File? = null

    private fun newBlobId(): String = "b_" + UUID.randomUUID().toString().replace("-", "").take(12)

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

        val myGen = sourceGen.incrementAndGet()
        val blobId = newBlobId()
        val blobFile = File(roomCacheDir, blobId)
        val handle = LtBlobHandle(blobId, blobFile)
        activeSourceBlobId = blobId
        activeSourceHandle = handle
        activeSourceMeta = null
        activeSourcePluginId = realTrack.pluginId
        activeSourceItemId = wireItem.itemId
        activeSourcePlayRev = forPlayRev
        activeSourceReplacingOld = replacingOldBlobId

        val stillCurrent = { sourceGen.get() == myGen && isRoomActive(roomId) && activeSourceBlobId == blobId }
        activeSourceFillerJob = ioScope.launch {
            var localTreeUri: String? = null
            var localRelayId: Long? = null
            var registeredInGo = false
            var readyEmitted = false
            try {
                val up = resolveUpstream(realTrack, bypassCache)
                localTreeUri = up.treeUri
                localRelayId = up.relayInstanceId
                if (!stillCurrent()) {
                    runCatching { up.ds.close() }
                    return@launch
                }
                LtBlobFiller.fillFromDataSource(
                    dataSource = up.ds,
                    uri = up.uri,
                    handle = handle,
                    isCancelled = { !stillCurrent() },
                    onReadyForRegister = { openedLen, _ ->
                        if (!stillCurrent()) throw IOException("superseded before register")
                        val regEnv = JSONObject(
                            NativeBridge.ltCall(
                                "blob_register",
                                JSONObject().put("roomId", roomId).put("blobId", blobId)
                                    .put("path", blobFile.absolutePath).put("mime", up.mime).toString(),
                            ),
                        )
                        if (!regEnv.optBoolean("ok")) {
                            throw IOException("blob_register failed: ${regEnv.optString("error")}")
                        }
                        registeredInGo = true
                        val meta = LtBlobMeta(blobId = blobId, length = openedLen, mime = up.mime)
                        activeSourceMeta = meta
                        readyEmitted = true
                        mainHandler.post {
                            if (stillCurrent()) onSourceReady(wireItem.itemId, forPlayRev, meta, replacingOldBlobId)
                        }
                    },
                    onProgress = { written, state ->
                        if (registeredInGo && isRoomActive(roomId)) {
                            NativeBridge.ltCall(
                                "blob_progress",
                                JSONObject().put("roomId", roomId).put("blobId", blobId)
                                    .put("writtenBytes", written).put("state", state.name.lowercase()).toString(),
                            )
                        }
                    },
                )
            } catch (t: Throwable) {
                Log.w("MyGoListen", "source LtBlob fill failed: ${BridgeCoordinator.describeSanitized(t)}")
                handle.markAborted(t.message ?: "fill_failed")
                if (!stillCurrent()) return@launch
                // One-shot 403/410 expired-URL recovery: bypass cache and issue source.replaceBlob if already playing.
                if (!bypassCache && LtBlobFiller.isHttpExpiredError(t)) {
                    val oldToReplace = if (readyEmitted) blobId else replacingOldBlobId
                    mainHandler.post {
                        if (stillCurrent()) {
                            startSourcePreparation(roomId, roomCacheDir, wireItem, realTrack, forPlayRev, true, oldToReplace)
                        }
                    }
                    return@launch
                }
                mainHandler.post {
                    if (stillCurrent()) onSourceFailed(wireItem.itemId, forPlayRev, BridgeCoordinator.codeOf(t))
                }
            } finally {
                if (registeredInGo && !stillCurrent() && isRoomActive(roomId)) {
                    runCatching {
                        NativeBridge.ltCall("blob_revoke", JSONObject().put("roomId", roomId).put("blobId", blobId).toString())
                    }
                }
                if (!stillCurrent()) runCatching { blobFile.delete() }
                localTreeUri?.let { TrackDownloader.releaseTreeRef(it) }
                localRelayId?.let { VirtualSpawnManager.releaseRelay(it) }
            }
        }
    }

    private data class Upstream(
        val ds: DataSource,
        val uri: Uri,
        val mime: String,
        val treeUri: String? = null,
        val relayInstanceId: Long? = null,
    )

    private fun resolveUpstream(track: QueueTrack, bypassCache: Boolean): Upstream {
        if (track.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID) {
            val offline = TrackDownloader.resolvePlayableOffline(track.trackId)
            return Upstream(ContentDataSource(svc), offline.uri, offline.mimeType ?: "audio/mpeg", treeUri = offline.treeUri)
        }
        val stream = svc.loader.resolveStreamForListen(track)
        if (stream.adaptive) {
            stream.relayInstanceId?.let { VirtualSpawnManager.releaseRelay(it) }
            throw IllegalStateException("HLS/DASH unsupported in Listen Together Phase 1")
        }
        val factory = StreamDataSources.upstreamFactory(svc, stream, bypassCache = bypassCache)
        return Upstream(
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
    ): Boolean {
        cancelReceiver(roomId)
        if (!LtBlobMeta.isValidBlobId(meta.blobId)) return false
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

    fun cancelSource(roomId: String) {
        sourceGen.incrementAndGet()
        val oldId = activeSourceBlobId
        activeSourceBlobId = ""
        activeSourcePluginId = ""
        activeSourceItemId = ""
        activeSourcePlayRev = -1L
        activeSourceReplacingOld = null
        activeSourceMeta = null
        activeSourceFillerJob?.cancel()
        activeSourceFillerJob = null
        activeSourceHandle?.markAborted("superseded")
        val oldFile = activeSourceHandle?.file
        activeSourceHandle = null
        if (oldId.isNotEmpty() && roomId.isNotEmpty()) {
            runCatching { NativeBridge.ltCall("blob_revoke", JSONObject().put("roomId", roomId).put("blobId", oldId).toString()) }
        }
        oldFile?.delete()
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

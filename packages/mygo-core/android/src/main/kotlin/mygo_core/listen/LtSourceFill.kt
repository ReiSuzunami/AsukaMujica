package mygo_core.listen

import android.net.Uri
import android.os.Handler
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.NativeBridge
import mygo_core.runtime.TrackDownloader
import mygo_core.runtime.VirtualSpawnManager
import org.json.JSONObject
import java.io.IOException

/** A resolved private upstream for one source fill (never leaves this device). */
@OptIn(UnstableApi::class)
internal data class LtUpstream(
    val ds: DataSource,
    val uri: Uri,
    val mime: String,
    val treeUri: String? = null,
    val relayInstanceId: Long? = null,
)

/**
 * One source-peer LtBlob fill (spec §4.1): private upstream -> append-only room file ->
 * Go `blob_register` on the first chunk -> progress. Its owner can change without restarting
 * the fill: a next-track preload ([LtNextPreloader]) hands it to [ListenBlobTransfer] when its
 * item becomes current, so [listener] is swapped on promotion. [kill] is the single teardown
 * (abort readers, revoke in Go, delete the file); the job cleans up after itself once dead.
 */
@OptIn(UnstableApi::class)
internal class LtSourceFill(
    val roomId: String,
    val itemId: String,
    val pluginId: String,
    val handle: LtBlobHandle,
) {
    /** Main-thread callbacks of whoever currently owns this fill. */
    interface Listener {
        fun onReady(fill: LtSourceFill, meta: LtBlobMeta)
        fun onFailed(fill: LtSourceFill, error: Throwable)
    }

    val blobId: String get() = handle.blobId
    @Volatile var alive = true; private set
    /** Set once registered in Go (first chunk on disk); null before. */
    @Volatile var meta: LtBlobMeta? = null; private set
    @Volatile private var registered = false
    @Volatile var listener: Listener? = null
    private var job: Job? = null

    fun start(scope: CoroutineScope, mainHandler: Handler, isRoomActive: (String) -> Boolean, resolve: () -> LtUpstream) {
        val live = { alive && isRoomActive(roomId) }
        job = scope.launch {
            var treeUri: String? = null
            var relayId: Long? = null
            try {
                val up = resolve()
                treeUri = up.treeUri; relayId = up.relayInstanceId
                if (!live()) { runCatching { up.ds.close() }; return@launch }
                LtBlobFiller.fillFromDataSource(
                    dataSource = up.ds,
                    uri = up.uri,
                    handle = handle,
                    isCancelled = { !live() },
                    onReadyForRegister = { openedLen, _ ->
                        if (!live()) throw IOException("superseded before register")
                        val reg = JSONObject(
                            NativeBridge.ltCall(
                                "blob_register",
                                JSONObject().put("roomId", roomId).put("blobId", blobId)
                                    .put("path", handle.file.absolutePath).put("mime", up.mime).toString(),
                            ),
                        )
                        if (!reg.optBoolean("ok")) throw IOException("blob_register failed: ${reg.optString("error")}")
                        registered = true
                        val m = LtBlobMeta(blobId = blobId, length = openedLen, mime = up.mime)
                        meta = m
                        mainHandler.post { if (live()) listener?.onReady(this@LtSourceFill, m) }
                    },
                    onProgress = { written, state ->
                        if (registered && isRoomActive(roomId)) {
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
                if (live()) mainHandler.post { if (live()) listener?.onFailed(this@LtSourceFill, t) }
            } finally {
                if (!live()) cleanup(isRoomActive(roomId))
                treeUri?.let { TrackDownloader.releaseTreeRef(it) }
                relayId?.let { VirtualSpawnManager.releaseRelay(it) }
            }
        }
    }

    /** Stops the fill for good: aborts readers, revokes the blob in Go and deletes its file. */
    fun kill(reason: String = "superseded") {
        if (!alive) return
        alive = false
        listener = null
        job?.cancel()
        handle.markAborted(reason)
        cleanup(roomId.isNotEmpty())
    }

    private fun cleanup(revoke: Boolean) {
        if (revoke) runCatching { NativeBridge.ltCall("blob_revoke", JSONObject().put("roomId", roomId).put("blobId", blobId).toString()) }
        runCatching { handle.file.delete() }
    }
}

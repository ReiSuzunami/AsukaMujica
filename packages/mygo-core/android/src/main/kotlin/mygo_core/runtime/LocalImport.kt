package mygo_core.runtime

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import dev.asuka.AsukaModules
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import mygo_core.CallResult

/**
 * MyGoMarket.pickLocalPlugin: the system document picker (SAF: no storage
 * permission), the picked .zip copied into a private, randomly named file
 * (its ZIP signature checked, its size counted while reading, never trusted
 * from the provider), staged with openLocal, and the copy deleted whatever
 * happens.
 */
object LocalImport {
    const val MAX_BYTES = 256L * 1024L * 1024L
    val MIME_TYPES = arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")

    class TooLarge : IOException("the plugin archive is larger than 256 MiB")
    class NotZip : IOException("the picked file is not a .zip archive")

    suspend fun pick(): CallResult {
        val uri: Uri = try {
            launchContract(ActivityResultContracts.OpenDocument(), MIME_TYPES)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            return BridgeCoordinator.failure("unsupported", "the document picker is not available")
        } ?: return BridgeCoordinator.CANCELLED
        if (uri.scheme != "content") return BridgeCoordinator.failure("unsupported", "only documents can be imported")

        val dir = File(BridgeCoordinator.context.cacheDir, "local-import")
        val temp = File(dir, UUID.randomUUID().toString() + ".zip")
        try {
            withContext(Dispatchers.IO) {
                dir.mkdirs()
                val input = BridgeCoordinator.context.contentResolver.openInputStream(uri)
                    ?: throw IOException("the document could not be opened")
                input.use { copyValidated(it, temp, MAX_BYTES) }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { temp.delete() }
            throw e
        } catch (e: TooLarge) {
            temp.delete()
            return BridgeCoordinator.failure("unsupported", e.message.orEmpty())
        } catch (e: NotZip) {
            temp.delete()
            return BridgeCoordinator.failure("unsupported", e.message.orEmpty())
        } catch (t: Throwable) {
            temp.delete()
            return BridgeCoordinator.failure(BridgeCoordinator.CODE_INTERNAL, "the document could not be read")
        }
        return try {
            BridgeCoordinator.openLocal(temp.absolutePath)
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { temp.delete() }
        }
    }

    private val pickerResults = AtomicLong()

    /**
     * Launches an ActivityResultContract synchronously on the main thread
     * without a secondary Handler.post hop, checking [cont.isActive] right
     * before calling `launcher.launch(input)` so a cancellation never pops up
     * an orphaned system picker. requireResumed fails (without registering)
     * unless the Activity is at least RESUMED; onLaunched runs on the main
     * thread only once `launcher.launch(input)` returned without throwing
     * (its own failure is ignored).
     */
    suspend fun <I, O> launchContract(
        contract: ActivityResultContract<I, O>,
        input: I,
        requireResumed: Boolean = false,
        onLaunched: () -> Unit = {},
    ): O =
        withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { cont ->
                if (!cont.isActive) return@suspendCancellableCoroutine
                val act = AsukaModules.activity as? ComponentActivity
                if (act == null) {
                    cont.resumeWith(Result.failure(IllegalStateException("no activity shows the app")))
                    return@suspendCancellableCoroutine
                }
                if (requireResumed && !act.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    cont.resumeWith(Result.failure(IllegalStateException("the activity is not resumed")))
                    return@suspendCancellableCoroutine
                }
                var launcher: ActivityResultLauncher<I>? = null
                launcher = act.activityResultRegistry.register(
                    "mygo.picker.${pickerResults.incrementAndGet()}",
                    contract,
                ) { out ->
                    launcher?.unregister()
                    if (cont.isActive) cont.resumeWith(Result.success(out))
                }
                cont.invokeOnCancellation { launcher?.unregister() }
                try {
                    if (!cont.isActive) {
                        launcher.unregister()
                        return@suspendCancellableCoroutine
                    }
                    launcher.launch(input)
                } catch (t: Throwable) {
                    launcher.unregister()
                    if (cont.isActive) cont.resumeWith(Result.failure(t))
                    return@suspendCancellableCoroutine
                }
                runCatching { onLaunched() }
            }
        }

    /**
     * Runs launch (a system picker) on the main thread, right after checking
     * there that the caller is still active: a call cancelled while it waited
     * (a dismissed sheet, a superseded request) throws CancellationException
     * instead of popping a picker up nobody waits for.
     */
    suspend fun <T> launchIfActive(launch: suspend () -> T): T = withContext(Dispatchers.Main.immediate) {
        coroutineContext.ensureActive()
        launch()
    }

    /**
     * Copies input to dest, failing with [NotZip] unless it starts with a ZIP
     * signature (PK\u0003\u0004, or PK\u0005\u0006 for an empty archive) and
     * with [TooLarge] as soon as more than maxBytes were read. dest is deleted
     * on any failure.
     */
    fun copyValidated(input: InputStream, dest: File, maxBytes: Long) {
        try {
            dest.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                val head = ByteArray(4)
                var headLen = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    total += n
                    if (total > maxBytes) throw TooLarge()
                    var i = 0
                    while (headLen < 4 && i < n) head[headLen++] = buf[i++]
                    if (headLen == 4 && total - n < 4 && !isZipSignature(head)) throw NotZip()
                    out.write(buf, 0, n)
                }
                if (headLen < 4 || !isZipSignature(head)) throw NotZip()
            }
        } catch (t: Throwable) {
            dest.delete()
            throw t
        }
    }

    fun isZipSignature(head: ByteArray): Boolean {
        if (head.size < 4 || head[0] != 'P'.code.toByte() || head[1] != 'K'.code.toByte()) return false
        return (head[2] == 3.toByte() && head[3] == 4.toByte()) || (head[2] == 5.toByte() && head[3] == 6.toByte())
    }
}

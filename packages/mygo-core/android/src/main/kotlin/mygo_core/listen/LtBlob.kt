package mygo_core.listen

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Explicit 3-state lifecycle of an LtBlob; file length is a watermark, never EOF. */
enum class LtBlobState {
    FILLING,
    DONE,
    ABORTED,
}

/**
 * Shared handle for an append-only temporary blob file under cacheDir/lt/<roomId>/<blobId>.
 * Written sequentially by either the local upstream filler (source peer) or Go's QUIC
 * PullBlob writer (receiving peer), and read by ExoPlayer via [LtBlobDataSource].
 */
class LtBlobHandle(
    val blobId: String,
    val file: File,
    val expectedLength: Long = C.LENGTH_UNSET.toLong(),
) {
    private val lock = ReentrantLock()
    private val updated = lock.newCondition()

    @Volatile var writtenBytes: Long = 0L
        private set

    @Volatile var state: LtBlobState = LtBlobState.FILLING
        private set

    @Volatile var abortReason: String? = null
        private set

    fun updateProgress(bytes: Long) {
        lock.withLock {
            if (bytes > writtenBytes) {
                writtenBytes = bytes
            }
            updated.signalAll()
        }
    }

    fun markDone(finalBytes: Long) {
        lock.withLock {
            if (state == LtBlobState.FILLING) {
                if (finalBytes > writtenBytes) {
                    writtenBytes = finalBytes
                }
                state = LtBlobState.DONE
            }
            updated.signalAll()
        }
    }

    fun markAborted(reason: String = "aborted") {
        lock.withLock {
            if (state != LtBlobState.ABORTED) {
                state = LtBlobState.ABORTED
                abortReason = reason
            }
            updated.signalAll()
        }
    }

    /**
     * Blocks until at least 1 byte is readable at [offset], or the blob reaches
     * DONE/ABORTED, or [isClosed] returns true.
     *
     * Returns available readable byte count (> 0), 0 on clean EOF (DONE),
     * or throws a non-retryable [FileNotFoundException] on ABORTED so Media3's
     * DefaultLoadErrorHandlingPolicy does not stall in retry backoff.
     */
    @Throws(IOException::class)
    fun awaitAvailable(offset: Long, isClosed: () -> Boolean): Long {
        lock.withLock {
            while (true) {
                if (isClosed()) throw IOException("LtBlobDataSource closed")
                if (state == LtBlobState.ABORTED) {
                    throw FileNotFoundException("LtBlob $blobId aborted: ${abortReason ?: "unknown"}")
                }
                val avail = writtenBytes - offset
                if (avail > 0L) return avail
                if (state == LtBlobState.DONE) return 0L
                try {
                    updated.await()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Interrupted waiting for LtBlob $blobId", e)
                }
            }
        }
    }

    fun wakeAll() {
        lock.withLock {
            updated.signalAll()
        }
    }
}

/**
 * Tailing Media3 DataSource reading directly from an append-only [LtBlobHandle].
 * Never touches [mygo_core.player.AudioCache] / SimpleCache.
 */
@OptIn(UnstableApi::class)
class LtBlobDataSource(
    private val handle: LtBlobHandle,
) : BaseDataSource(/* isNetwork= */ false) {

    class Factory(private val handle: LtBlobHandle) : DataSource.Factory {
        override fun createDataSource(): DataSource = LtBlobDataSource(handle)
    }

    private val ioLock = Any()
    private var uri: Uri? = null
    private var raf: RandomAccessFile? = null
    private var position: Long = 0L
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()
    @Volatile private var opened = false
    @Volatile private var closed = false

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val remaining = openRange(dataSpec.position, dataSpec.length)
        transferStarted(dataSpec)
        return remaining
    }

    /** Pure-JVM-testable core of [open], shared identically with [open(DataSpec)]. */
    @Throws(IOException::class)
    internal fun openRange(startPos: Long = 0L, reqLength: Long = C.LENGTH_UNSET.toLong()): Long {
        if (startPos < 0L) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        closed = false

        val initialAvail = handle.awaitAvailable(0L) { closed }
        if (startPos > 0L && startPos > initialAvail) {
            val atTarget = handle.awaitAvailable(startPos - 1L) { closed }
            if (atTarget == 0L && handle.state == LtBlobState.DONE && startPos > handle.writtenBytes) {
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }
        }
        if (handle.state == LtBlobState.DONE && startPos > handle.writtenBytes) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        if (!handle.file.exists()) {
            throw FileNotFoundException("LtBlob file missing: ${handle.file.name}")
        }

        val fileRaf = RandomAccessFile(handle.file, "r")
        synchronized(ioLock) {
            if (closed) {
                runCatching { fileRaf.close() }
                throw IOException("LtBlobDataSource closed during open")
            }
            raf = fileRaf
            if (startPos > 0L) {
                fileRaf.seek(startPos)
            }
            position = startPos
            bytesRemaining = when {
                reqLength != C.LENGTH_UNSET.toLong() -> reqLength
                handle.expectedLength > 0L -> (handle.expectedLength - startPos).coerceAtLeast(0L)
                handle.state == LtBlobState.DONE -> (handle.writtenBytes - startPos).coerceAtLeast(0L)
                else -> C.LENGTH_UNSET.toLong()
            }
            opened = true
        }
        return bytesRemaining
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val fileRaf = synchronized(ioLock) { raf } ?: throw IOException("LtBlobDataSource not open")

        val avail = handle.awaitAvailable(position) { closed }
        if (avail == 0L) return C.RESULT_END_OF_INPUT

        var toRead = length.toLong().coerceAtMost(avail)
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            toRead = toRead.coerceAtMost(bytesRemaining)
        }
        if (toRead <= 0L) return C.RESULT_END_OF_INPUT

        val n = synchronized(ioLock) {
            if (closed || raf == null) throw IOException("LtBlobDataSource closed")
            fileRaf.seek(position)
            fileRaf.read(buffer, offset, toRead.toInt())
        }
        if (n < 0) {
            // Physical file ended below published watermark -> abort, never mask as clean EOF.
            throw FileNotFoundException("LtBlob ${handle.blobId} truncated below watermark at $position")
        }

        position += n
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining -= n
        }
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        closed = true
        handle.wakeAll()
        uri = null
        val toClose: RandomAccessFile?
        val wasOpened: Boolean
        synchronized(ioLock) {
            toClose = raf
            raf = null
            wasOpened = opened
            opened = false
        }
        try {
            toClose?.close()
        } catch (_: IOException) {
            // Ignore close errors.
        } finally {
            if (wasOpened) {
                transferEnded()
            }
        }
    }
}

/**
 * Source-side single sequential filler copying bytes from an upstream Media3 [DataSource]
 * into an append-only [LtBlobHandle] file (spec §4.1). Runs completely decoupled from any
 * remote QUIC reader so slow remote receivers never backpressure local playback.
 */
@OptIn(UnstableApi::class)
object LtBlobFiller {
    const val MAX_AUDIO_BLOB_BYTES = 100L shl 20 // 100 MiB
    private const val PROGRESS_EMIT_BYTES = 32 * 1024L

    fun isHttpExpiredError(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is HttpDataSource.InvalidResponseCodeException && (cur.responseCode == 403 || cur.responseCode == 410)) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    fun fillFromDataSource(
        dataSource: DataSource,
        uri: Uri,
        handle: LtBlobHandle,
        isCancelled: () -> Boolean,
        onProgress: (writtenBytes: Long, state: LtBlobState) -> Unit,
        onReadyForRegister: ((openedLength: Long, initialWritten: Long) -> Unit)? = null,
    ): Long {
        handle.file.parentFile?.mkdirs()
        var total = 0L
        var lastEmitted = 0L
        var registered = false
        try {
            val openedLen = dataSource.open(DataSpec(uri))
            if (openedLen > MAX_AUDIO_BLOB_BYTES) {
                throw IOException("upstream stream exceeds 100 MiB cap ($openedLen)")
            }
            val buf = ByteArray(32 * 1024)
            FileOutputStream(handle.file).use { out ->
                // Create file and wait for first upstream chunk before registering/emitting source.ready
                // so remote pulls never race file creation and the room clock starts when bytes exist.
                while (!isCancelled()) {
                    val n = dataSource.read(buf, 0, buf.size)
                    if (n == C.RESULT_END_OF_INPUT) break
                    if (n <= 0) continue
                    if (total + n > MAX_AUDIO_BLOB_BYTES) {
                        throw IOException("blob exceeded 100 MiB cap")
                    }
                    out.write(buf, 0, n)
                    out.flush()
                    total += n
                    handle.updateProgress(total)
                    if (!registered) {
                        registered = true
                        onReadyForRegister?.invoke(if (openedLen >= 0L) openedLen else -1L, total)
                        lastEmitted = total
                        onProgress(total, LtBlobState.FILLING)
                    } else if (total - lastEmitted >= PROGRESS_EMIT_BYTES) {
                        lastEmitted = total
                        onProgress(total, LtBlobState.FILLING)
                    }
                }
                out.flush()
                if (!registered && !isCancelled()) {
                    registered = true
                    onReadyForRegister?.invoke(if (openedLen >= 0L) openedLen else total, total)
                }
            }
            if (isCancelled()) {
                handle.markAborted("cancelled")
                onProgress(total, LtBlobState.ABORTED)
                return total
            }
            if (openedLen >= 0L && total != openedLen) {
                throw IOException("upstream truncated: got $total bytes, expected $openedLen")
            }
            handle.markDone(total)
            onProgress(total, LtBlobState.DONE)
            return total
        } catch (t: Throwable) {
            handle.markAborted(t.message ?: t.javaClass.simpleName)
            onProgress(total, LtBlobState.ABORTED)
            throw t
        } finally {
            runCatching { dataSource.close() }
        }
    }
}

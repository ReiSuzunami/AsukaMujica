package mygo_core

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSourceException
import mygo_core.listen.LtBlobDataSource
import mygo_core.listen.LtBlobHandle
import mygo_core.listen.LtBlobState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import kotlin.concurrent.thread

class LtBlobTest {

    @Test
    fun tailingReadWaitsForWatermarkAndFinishesOnlyOnDone() {
        val dir = Files.createTempDirectory("lt-blob-test").toFile()
        try {
            val file = File(dir, "b_tail.bin")
            val payload = ByteArray(128 * 1024) { (it * 31 + 7).toByte() }
            val handle = LtBlobHandle("b_tail", file, expectedLength = payload.size.toLong())

            val writer = thread(name = "lt-blob-writer") {
                FileOutputStream(file).use { out ->
                    var off = 0
                    val chunk = 16 * 1024
                    while (off < payload.size) {
                        val n = minOf(chunk, payload.size - off)
                        out.write(payload, off, n)
                        out.flush()
                        off += n
                        handle.updateProgress(off.toLong())
                        Thread.sleep(10)
                    }
                }
                handle.markDone(payload.size.toLong())
            }

            val ds = LtBlobDataSource(handle)
            val got = ByteArrayOutputStream()
            try {
                val len = ds.openRange()
                assertEquals(payload.size.toLong(), len)
                val buf = ByteArray(8192)
                while (true) {
                    val r = ds.read(buf, 0, buf.size)
                    if (r == C.RESULT_END_OF_INPUT) break
                    assertTrue(r > 0)
                    got.write(buf, 0, r)
                }
            } finally {
                ds.close()
            }
            writer.join(5000)

            assertEquals(LtBlobState.DONE, handle.state)
            assertArrayEquals(payload, got.toByteArray())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun abortWakesBlockedReaderWithNonRetryableFileNotFoundException() {
        val dir = Files.createTempDirectory("lt-blob-abort").toFile()
        try {
            val file = File(dir, "b_abort.bin")
            file.writeBytes(ByteArray(1024) { 1 })
            val handle = LtBlobHandle("b_abort", file)
            handle.updateProgress(1024L)

            val ds = LtBlobDataSource(handle)
            ds.openRange()
            val first = ByteArray(1024)
            assertEquals(1024, ds.read(first, 0, first.size))

            thread(name = "lt-blob-aborter") {
                Thread.sleep(40)
                handle.markAborted("revoked")
            }
            try {
                ds.read(first, 0, first.size)
                fail("expected FileNotFoundException on aborted LtBlob")
            } catch (e: FileNotFoundException) {
                assertTrue(e.message!!.contains("aborted"))
            } finally {
                ds.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun seekWithinDownloadedBytesIsInstantAndPastDoneEofThrowsOutOfRange() {
        val dir = Files.createTempDirectory("lt-blob-seek").toFile()
        try {
            val file = File(dir, "b_seek.bin")
            val payload = ByteArray(4096) { (it and 0xff).toByte() }
            file.writeBytes(payload)
            val handle = LtBlobHandle("b_seek", file, expectedLength = payload.size.toLong())
            handle.markDone(payload.size.toLong())

            val ds = LtBlobDataSource(handle)
            try {
                ds.openRange(startPos = 2048L, reqLength = 512L)
                val out = ByteArray(512)
                var readTotal = 0
                while (readTotal < out.size) {
                    val n = ds.read(out, readTotal, out.size - readTotal)
                    if (n == C.RESULT_END_OF_INPUT) break
                    readTotal += n
                }
                assertEquals(512, readTotal)
                assertArrayEquals(payload.copyOfRange(2048, 2560), out)
            } finally {
                ds.close()
            }

            // Opening past a finished blob's length must report POSITION_OUT_OF_RANGE.
            val dsPast = LtBlobDataSource(handle)
            try {
                dsPast.openRange(startPos = 8192L)
                fail("expected DataSourceException POSITION_OUT_OF_RANGE")
            } catch (e: DataSourceException) {
                assertEquals(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE, e.reason)
            } finally {
                dsPast.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun physicalTruncationBelowWatermarkThrowsInsteadOfCleanEof() {
        val dir = Files.createTempDirectory("lt-blob-trunc").toFile()
        try {
            val file = File(dir, "b_trunc.bin")
            file.writeBytes(ByteArray(512) { 7 })
            val handle = LtBlobHandle("b_trunc", file)
            // Watermark claims 2048 bytes, physical file only has 512.
            handle.updateProgress(2048L)

            val ds = LtBlobDataSource(handle)
            try {
                ds.openRange()
                val buf = ByteArray(512)
                assertEquals(512, ds.read(buf, 0, buf.size))
                try {
                    ds.read(buf, 0, buf.size)
                    fail("expected FileNotFoundException on physical truncation below watermark")
                } catch (e: FileNotFoundException) {
                    assertTrue(e.message!!.contains("truncated"))
                }
            } finally {
                ds.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun closeUnblocksPendingOpenCleanly() {
        val dir = Files.createTempDirectory("lt-blob-close-open").toFile()
        try {
            val file = File(dir, "b_never_written.bin")
            val handle = LtBlobHandle("b_never", file)
            val ds = LtBlobDataSource(handle)
            thread(name = "lt-blob-closer") {
                Thread.sleep(40)
                ds.close()
            }
            try {
                ds.openRange()
                fail("expected IOException when closed during openRange")
            } catch (_: IOException) {
                // Expected.
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}

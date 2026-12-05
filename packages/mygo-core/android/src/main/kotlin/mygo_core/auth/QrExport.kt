package mygo_core.auth

import android.content.ContentValues
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.activity.result.contract.ActivityResultContracts
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mygo_core.CallResult
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.LocalImport

/**
 * The pure part of a QR export: validation and the crisp pixel layout of a
 * module matrix (row-major, true = dark), with a 4-module white quiet zone,
 * an integer number of pixels per module (no scaling blur), at most
 * [MAX_PX] pixels square.
 */
object QrRender {
    const val QUIET = 4
    const val MAX_PX = 1024
    const val DARK = 0xFF000000.toInt()
    const val LIGHT = 0xFFFFFFFF.toInt()

    /** null when (size, modules) is a QR matrix (21..177 modules square), else why not. */
    fun validate(size: Long, modules: List<Boolean>): String? {
        if (size !in 21L..177L) return "QR size must be 21..177 modules"
        if (modules.size.toLong() != size * size) return "QR matrix must have size * size modules"
        return null
    }

    /** Pixels per module: the largest integer that keeps the image within [MAX_PX]. */
    fun scale(size: Int): Int = maxOf(1, MAX_PX / (size + 2 * QUIET))

    /** The image's side in pixels. */
    fun sidePx(size: Int): Int = scale(size) * (size + 2 * QUIET)

    /** ARGB pixels, row-major, sidePx * sidePx: black modules on white, nearest-neighbour. */
    fun pixels(size: Int, modules: List<Boolean>): IntArray {
        val s = scale(size)
        val side = sidePx(size)
        val out = IntArray(side * side) { LIGHT }
        for (my in 0 until size) {
            for (mx in 0 until size) {
                if (!modules[my * size + mx]) continue
                val x0 = (mx + QUIET) * s
                val y0 = (my + QUIET) * s
                for (y in y0 until y0 + s) {
                    val row = y * side
                    for (x in x0 until x0 + s) out[row + x] = DARK
                }
            }
        }
        return out
    }

    /** The app's own name for an export (never the caller's). */
    fun fileName(now: Date = Date()): String =
        "AsukaMujica-QR-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now) + ".png"
}

/** MyGoHost.exportQrPng: Pictures/AsukaMujica (Android 10+) or a Save As document (7-9). */
object QrExport {
    private const val TAG = "MyGoQrExport"

    suspend fun export(size: Long, modules: List<Boolean>): CallResult {
        QrRender.validate(size, modules)?.let {
            return CallResult(ok = false, code = "unsupported", message = it, data = "")
        }
        return BridgeCoordinator.callResult {
            val png = withContext(Dispatchers.Default) { encodePng(size.toInt(), modules) }
            val name = QrRender.fileName()
            if (Build.VERSION.SDK_INT >= 29) {
                withContext(Dispatchers.IO) { saveToGallery(name, png) }
                "gallery"
            } else {
                // ACTION_CREATE_DOCUMENT: the user picks where; no storage permission.
                val uri: Uri = LocalImport.launchContract(
                    ActivityResultContracts.CreateDocument("image/png"),
                    name,
                ) ?: throw kotlinx.coroutines.CancellationException("save dismissed")
                withContext(Dispatchers.IO) { writeDocument(uri, png) }
                "document"
            }
        }
    }

    private fun encodePng(size: Int, modules: List<Boolean>): ByteArray {
        val side = QrRender.sidePx(size)
        val bitmap = Bitmap.createBitmap(QrRender.pixels(size, modules), side, side, Bitmap.Config.ARGB_8888)
        try {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("PNG encoding failed")
            return out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    @RequiresApi(29)
    private fun saveToGallery(name: String, png: ByteArray) {
        val resolver = BridgeCoordinator.context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/AsukaMujica")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("the gallery refused a new image")
        try {
            val stream = resolver.openOutputStream(uri) ?: throw IOException("the gallery image could not be opened")
            stream.use { it.write(png) }
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            if (resolver.update(uri, done, null, null) < 1) throw IOException("the gallery image could not be published")
        } catch (t: Throwable) {
            try {
                resolver.delete(uri, null, null)
            } catch (e: Exception) {
                Log.w(TAG, "removing a partial gallery image failed: ${e.javaClass.simpleName}")
            }
            throw t
        }
    }

    /**
     * Writes png into the document the user just created; when that fails the
     * document is deleted again, so no empty or truncated .png is left behind.
     */
    private fun writeDocument(uri: Uri, png: ByteArray) {
        if (uri.scheme != "content") throw IOException("not a document")
        val resolver = BridgeCoordinator.context.contentResolver
        try {
            val stream = resolver.openOutputStream(uri, "wt") ?: throw IOException("the document could not be opened")
            stream.use { it.write(png) }
        } catch (t: Throwable) {
            try {
                DocumentsContract.deleteDocument(resolver, uri)
            } catch (e: Exception) {
                Log.w(TAG, "removing a partial document failed: ${e.javaClass.simpleName}")
            }
            throw t
        }
    }
}

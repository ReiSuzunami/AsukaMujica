package mygo_core.ui

import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import mygo_core.CallResult
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.LocalImport

/**
 * Saves a lyric card [LyricsShareCard] made: on Android 10+ into
 * Pictures/AsukaMujica through MediaStore (no permission), before that into
 * a document the user creates (ACTION_CREATE_DOCUMENT, no permission either).
 * Only the app's own cards (in its cache's card folder) are saved.
 */
internal object ImageGallerySave {
    private const val TAG = "MyGoImageSave"

    suspend fun save(path: String): CallResult = BridgeCoordinator.callResult {
        val png = withContext(Dispatchers.IO) { readCard(path) }
        val name = fileName()
        if (Build.VERSION.SDK_INT >= 29) {
            withContext(Dispatchers.IO) { insertIntoGallery(name, png) }
            "gallery"
        } else {
            currentCoroutineContext().ensureActive()
            // Once the picker is up the save outlives its sheet (a track change closes that): the
            // document the user then creates must get the image, not stay empty.
            withContext(NonCancellable) {
                val uri: Uri = LocalImport.launchContract(ActivityResultContracts.CreateDocument("image/png"), name)
                    ?: throw CancellationException("save dismissed")
                withContext(Dispatchers.IO) { writeDocument(uri, png) }
            }
            "document"
        }
    }

    fun fileName(now: Date = Date()): String =
        "AsukaMujica-lyrics-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now) + ".png"

    private fun readCard(path: String): ByteArray {
        val dir = File(BridgeCoordinator.context.cacheDir, LyricsShareLayout.DIR)
        val file = ThemePalette.validArtwork(path, listOf(dir)) ?: throw IOException("not a lyric card")
        return file.readBytes()
    }

    @RequiresApi(29)
    private fun insertIntoGallery(name: String, png: ByteArray) {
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

    /** Writes png into the document the user just created; on failure the document is deleted again. */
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

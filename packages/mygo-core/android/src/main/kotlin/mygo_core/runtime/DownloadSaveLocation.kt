package mygo_core.runtime

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mygo_core.CallResult
import mygo_core.MyGoError
import mygo_core.QueueTrack
import mygo_core.runtime.TrackDownloader.SUBDIR
import mygo_core.runtime.TrackDownloader.TAG

private const val KEY_TREE_URI = "treeUri"
private const val KEY_TREE_LABEL = "treeLabel"
private const val GRANT = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

/**
 * Where downloads are saved (the default Music/AsukaMujica, or a picked SAF
 * tree with its persisted grant and the references held on it) and the
 * destinations a download writes through. Owns dirLock (never nested with
 * [DownloadLedger]'s listLock); the grant seams come in as lambdas read at
 * call time.
 */
internal class DownloadSaveLocation(
    private val prefsOf: () -> SharedPreferences,
    private val contextOf: () -> Context,
    private val treeGrantChecker: (String) -> Boolean,
    private val grantReleaser: (String) -> Unit,
    private val treeReadGrantChecker: (String) -> Boolean,
) {
    private val context: Context get() = contextOf()
    private val prefs: SharedPreferences get() = prefsOf()

    /**
     * Names chosen but not yet visible in their folder (two downloads of one
     * track at once); the folder listing and the reservation happen under
     * this one lock.
     */
    private val reservedNames = HashSet<String>()

    /** Guards the configured tree URI and [treeGrants] (a picked folder's grant outlives its active downloads). */
    private val dirLock = Any()
    private val treeGrants = TreeGrantLedger()

    /** The default folder's label: Music/AsukaMujica (MediaStore), or the app's own music folder before Android 10. */
    private fun defaultDirLabel(): String =
        if (Build.VERSION.SDK_INT >= 29) {
            DownloadNaming.DEFAULT_DIR_LABEL
        } else {
            "Android/data/${context.packageName}/files/${Environment.DIRECTORY_MUSIC}/$SUBDIR"
        }

    fun downloadDirLabel(): String = try {
        val p = prefs
        if (p.getString(KEY_TREE_URI, null).isNullOrEmpty()) {
            defaultDirLabel()
        } else {
            p.getString(KEY_TREE_LABEL, null)?.takeIf { it.isNotBlank() }
                ?: DownloadNaming.formatTreeUriLabel(p.getString(KEY_TREE_URI, null).orEmpty())
        }
    } catch (t: Throwable) {
        DownloadNaming.DEFAULT_DIR_LABEL
    }

    fun isCustomDownloadDir(): Boolean = try {
        !prefs.getString(KEY_TREE_URI, null).isNullOrEmpty()
    } catch (t: Throwable) {
        false
    }

    /** OpenDocumentTree; the picked folder's read/write grant persisted (a previous one released). */
    suspend fun pickDownloadDir(): CallResult {
        val uri: Uri = try {
            LocalImport.launchContract(ActivityResultContracts.OpenDocumentTree(), null)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return BridgeCoordinator.failure("unsupported", "the folder picker is not available")
        } ?: return BridgeCoordinator.CANCELLED
        if (uri.scheme != "content") return BridgeCoordinator.failure("unsupported", "only document folders can be chosen")
        return withContext(Dispatchers.IO) {
            try {
                context.contentResolver.takePersistableUriPermission(uri, GRANT)
                val picked = uri.toString()
                val label = DownloadNaming.formatTreeUriLabel(picked)
                synchronized(dirLock) {
                    treeGrants.reclaim(picked)
                    val previous = prefs.getString(KEY_TREE_URI, null)
                    prefs.edit {
                        putString(KEY_TREE_URI, picked)
                        putString(KEY_TREE_LABEL, label)
                    }
                    // A folder downloads still write to keeps its grant until the last one ends.
                    if (!previous.isNullOrEmpty() && previous != picked && treeGrants.retire(previous)) {
                        releaseGrant(previous)
                    }
                }
                CallResult(ok = true, code = "", message = "", data = label)
            } catch (e: SecurityException) {
                BridgeCoordinator.failure("setup", "the chosen folder can't stay accessible; choose another one")
            } catch (t: Throwable) {
                Log.w(TAG, "pickDownloadDir: ${BridgeCoordinator.describeSanitized(t)}")
                BridgeCoordinator.failure(BridgeCoordinator.CODE_INTERNAL, BridgeCoordinator.describeSanitized(t))
            }
        }
    }

    fun resetDownloadDir(): String {
        try {
            synchronized(dirLock) {
                val previous = prefs.getString(KEY_TREE_URI, null)?.takeIf { it.isNotEmpty() }
                prefs.edit {
                    remove(KEY_TREE_URI)
                    remove(KEY_TREE_LABEL)
                }
                if (previous != null && treeGrants.retire(previous)) releaseGrant(previous)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "resetDownloadDir: ${BridgeCoordinator.describeSanitized(t)}")
        }
        return try {
            defaultDirLabel()
        } catch (t: Throwable) {
            DownloadNaming.DEFAULT_DIR_LABEL
        }
    }

    private fun releaseGrant(treeUri: String) {
        try {
            grantReleaser(treeUri)
        } catch (t: Throwable) {
            // Not held any more (revoked, the provider is gone): nothing to release.
        }
    }

    fun releaseSystemGrant(treeUri: String) {
        try {
            context.contentResolver.releasePersistableUriPermission(Uri.parse(treeUri), GRANT)
        } catch (t: Throwable) {
            // Not held any more (revoked, the provider is gone): nothing to release.
        }
    }

    /** Whether this app still holds a persisted write grant on the SAF tree treeUri. */
    fun hasTreeWriteGrant(treeUri: String): Boolean = try {
        treeGrantChecker(treeUri)
    } catch (t: Throwable) {
        false
    }

    fun systemHasTreeWriteGrant(treeUri: String): Boolean = try {
        context.contentResolver.persistedUriPermissions.any {
            it.uri.toString() == treeUri && it.isWritePermission
        }
    } catch (t: Throwable) {
        false
    }

    fun systemHasTreeReadGrant(treeUri: String): Boolean = try {
        context.contentResolver.persistedUriPermissions.any {
            it.uri.toString() == treeUri && it.isReadPermission
        }
    } catch (t: Throwable) {
        false
    }

    /** Whether this app still holds a persisted read grant on the SAF tree treeUri. */
    private fun hasTreeReadGrant(treeUri: String): Boolean = try {
        treeReadGrantChecker(treeUri)
    } catch (t: Throwable) {
        false
    }

    /** The configured target, with a Tree's active-download reference taken atomically with reading it. */
    fun acquireTarget(): Target = synchronized(dirLock) {
        currentTarget().also { if (it is Tree) treeGrants.acquire(it.treeUri) }
    }

    /**
     * Drops a reference to treeUri (a download's, a delete's, or offline playback's from
     * [resolvePlayableOffline]); a replaced folder's deferred grant is released with its last one.
     */
    fun releaseTreeRef(treeUri: String) {
        try {
            synchronized(dirLock) {
                val current = runCatching { prefs.getString(KEY_TREE_URI, null) }.getOrNull()
                if (treeGrants.release(treeUri, current)) releaseGrant(treeUri)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "releaseTreeRef: ${t.javaClass.simpleName}")
        }
    }

    /** A reference on treeUri's grant, taken under dirLock together with checking that its write grant is held. */
    fun acquireIfWritable(treeUri: String): Boolean = synchronized(dirLock) {
        if (hasTreeWriteGrant(treeUri)) {
            treeGrants.acquire(treeUri)
            true
        } else {
            false
        }
    }

    /** A reference on treeUri's grant, taken under dirLock together with checking that its read grant is held. */
    fun acquireIfReadable(treeUri: String): Boolean = synchronized(dirLock) {
        if (hasTreeReadGrant(treeUri)) {
            treeGrants.acquire(treeUri)
            true
        } else {
            false
        }
    }

    /** Active references held on a SAF tree's grant (a test seam's). */
    fun treeRefs(treeUri: String): Int = synchronized(dirLock) { treeGrants.refs(treeUri) }

    /** Whether a replaced tree's grant release waits for its references (a test seam's). */
    fun treeGrantPending(treeUri: String): Boolean = synchronized(dirLock) { treeGrants.isPending(treeUri) }

    // ---- destinations ---------------------------------------------------------------

    /** An open destination: write [stream], then [commit] (its final name and handle) or [abort] (deleted). */
    class Output(val stream: OutputStream, val commit: () -> Committed, val abort: () -> Unit)

    /** A published file: its final display name and where it lives. */
    class Committed(val fileName: String, val handle: FileHandle)

    sealed class Target {
        abstract val label: String
        abstract fun open(base: String, format: AudioFormatSniffer.AudioFormat, track: QueueTrack): Output
    }

    /** A user-picked SAF tree (its persisted write grant checked first). */
    inner class Tree(val treeUri: String, override val label: String) : Target() {
        private val tree: Uri get() = Uri.parse(treeUri)

        fun verifyAccess() {
            if (!hasTreeWriteGrant(treeUri)) throw lostFolder()
        }

        override fun open(base: String, format: AudioFormatSniffer.AudioFormat, track: QueueTrack): Output {
            val resolver = context.contentResolver
            val treeDocId = DocumentsContract.getTreeDocumentId(tree)
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, treeDocId)
            val doc: Uri = try {
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDocId)
                val name = reserve(treeUri, base, format.ext) { childNames(children) }
                try {
                    DocumentsContract.createDocument(resolver, parent, format.mimeType, name)
                } finally {
                    unreserve(treeUri, name)
                }
            } catch (e: SecurityException) {
                throw lostFolder()
            } catch (e: IllegalArgumentException) {
                throw lostFolder() // the folder was deleted or its provider is gone
            } ?: throw IOException("the download folder refused a new file")
            val stream = try {
                resolver.openOutputStream(doc, "w") ?: throw IOException("the new file could not be opened")
            } catch (t: Throwable) {
                deleteDoc(doc)
                throw t
            }
            return Output(
                stream,
                commit = {
                    Committed(
                        displayName(doc) ?: "${base}.${format.ext}",
                        FileHandle(FileHandle.TREE, doc.toString(), treeUri),
                    )
                },
                abort = { deleteDoc(doc) },
            )
        }

        private fun deleteDoc(doc: Uri) {
            try {
                DocumentsContract.deleteDocument(context.contentResolver, doc)
            } catch (t: Throwable) {
                Log.w(TAG, "partial download not deleted: ${t.javaClass.simpleName}")
            }
        }

        private fun childNames(children: Uri): Set<String> {
            val out = HashSet<String>()
            context.contentResolver.query(
                children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null,
            )?.use { c -> while (c.moveToNext()) c.getString(0)?.let { out += it.lowercase() } }
            return out
        }

        private fun displayName(doc: Uri): String? = try {
            context.contentResolver.query(
                doc, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null,
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (t: Throwable) {
            null
        }
    }

    /** Android 10+: MediaStore Music/AsukaMujica, pending until complete. */
    @RequiresApi(29)
    inner class Media(override val label: String) : Target() {
        private val relativePath = "${Environment.DIRECTORY_MUSIC}/$SUBDIR"

        override fun open(base: String, format: AudioFormatSniffer.AudioFormat, track: QueueTrack): Output {
            val resolver = context.contentResolver
            val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val name = reserve(relativePath, base, format.ext) { ownNames(collection) }
            val uri = try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, format.mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                    if (track.title.isNotBlank()) put(MediaStore.Audio.AudioColumns.TITLE, track.title)
                    if (track.artist.isNotBlank()) put(MediaStore.Audio.AudioColumns.ARTIST, track.artist)
                    if (track.album.isNotBlank()) put(MediaStore.Audio.AudioColumns.ALBUM, track.album)
                }
                resolver.insert(collection, values) ?: throw IOException("MediaStore refused a new file")
            } catch (t: Throwable) {
                unreserve(relativePath, name)
                throw t
            }
            // Pending rows are hidden from queries: the name stays reserved until committed or deleted.
            val stream = try {
                resolver.openOutputStream(uri, "w") ?: throw IOException("the new file could not be opened")
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                unreserve(relativePath, name)
                throw t
            }
            return Output(
                stream,
                commit = {
                    try {
                        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                        if (resolver.update(uri, done, null, null) < 1) {
                            throw IOException("MediaStore publish updated 0 rows")
                        }
                        Committed(displayName(uri) ?: name, FileHandle(FileHandle.MEDIA, uri.toString()))
                    } finally {
                        unreserve(relativePath, name)
                    }
                },
                abort = {
                    runCatching { resolver.delete(uri, null, null) }
                    unreserve(relativePath, name)
                },
            )
        }

        /** The names this app already saved there (MediaStore lets an app see its own files). */
        private fun ownNames(collection: Uri): Set<String> {
            val out = HashSet<String>()
            try {
                context.contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                    "${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                    arrayOf("$relativePath/"),
                    null,
                )?.use { c -> while (c.moveToNext()) c.getString(0)?.let { out += it.lowercase() } }
            } catch (t: Throwable) {
                // MediaStore renames a clash itself; the read-back name is what is reported.
            }
            return out
        }

        private fun displayName(uri: Uri): String? = try {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (t: Throwable) {
            null
        }
    }

    /** Android 7–9: the app's external Music/AsukaMujica, written as .part and renamed. */
    inner class AppDir(override val label: String) : Target() {
        override fun open(base: String, format: AudioFormatSniffer.AudioFormat, track: QueueTrack): Output {
            val root = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
                ?: throw BridgeCoordinator.bridgeError(MyGoError.SETUP, "external storage is not available")
            val dir = File(root, SUBDIR)
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("the download folder could not be created")
            // Listed and reserved atomically; released only after the .part rename or its deletion.
            val name = reserve(dir.absolutePath, base, format.ext) {
                dir.list()?.mapTo(HashSet()) { it.lowercase() } ?: HashSet()
            }
            val part = File(dir, "$name.part")
            val stream = try {
                FileOutputStream(part)
            } catch (t: Throwable) {
                unreserve(dir.absolutePath, name)
                throw t
            }
            return Output(
                stream,
                commit = {
                    try {
                        val dest = File(dir, name)
                        if (!part.renameTo(dest)) throw IOException("the download could not be finished")
                        Committed(name, FileHandle(FileHandle.FILE, dest.absolutePath))
                    } finally {
                        unreserve(dir.absolutePath, name)
                    }
                },
                abort = {
                    part.delete()
                    unreserve(dir.absolutePath, name)
                },
            )
        }
    }


    private fun lostFolder() = BridgeCoordinator.bridgeError(
        MyGoError.SETUP,
        "Download folder is no longer accessible; please re-select it in App Settings",
    )

    private fun currentTarget(): Target {
        val p = prefs
        val tree = p.getString(KEY_TREE_URI, null)
        if (!tree.isNullOrEmpty()) {
            val label = p.getString(KEY_TREE_LABEL, null)?.takeIf { it.isNotBlank() }
                ?: DownloadNaming.formatTreeUriLabel(tree)
            return Tree(tree, label)
        }
        return if (Build.VERSION.SDK_INT >= 29) Media(defaultDirLabel()) else AppDir(defaultDirLabel())
    }

    /**
     * A deduplicated name in folderKey, reserved until [unreserve]: the
     * folder is listed (listLower, lower-case names) and the name reserved in
     * one critical section, so concurrent downloads never collide.
     */
    private fun reserve(folderKey: String, base: String, ext: String, listLower: () -> Set<String>): String =
        synchronized(reservedNames) {
            val taken = HashSet(listLower())
            val prefix = "$folderKey\u0000"
            for (r in reservedNames) if (r.startsWith(prefix)) taken += r.substring(prefix.length)
            val name = DownloadNaming.deduplicateFileName(base, ext, taken)
            reservedNames += prefix + name.lowercase()
            name
        }

    private fun unreserve(folderKey: String, name: String) {
        synchronized(reservedNames) { reservedNames -= "$folderKey\u0000${name.lowercase()}" }
    }
}

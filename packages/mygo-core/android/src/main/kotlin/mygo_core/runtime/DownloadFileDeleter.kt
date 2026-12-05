package mygo_core.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mygo_core.CallResult
import mygo_core.runtime.TrackDownloader.SUBDIR
import mygo_core.runtime.TrackDownloader.TAG

/**
 * Deleting a finished download: its record, and with it (on request) the
 * saved file in MediaStore, a picked SAF folder or the app's own folder,
 * each checked to still be the file written. The list's and the folder's
 * state stay with their owners ([DownloadLedger], [DownloadSaveLocation]);
 * the facade's seams come in as lambdas read at call time.
 */
internal class DownloadFileDeleter(
    private val contextOf: () -> Context,
    private val ledger: DownloadLedger,
    private val saveLocation: DownloadSaveLocation,
    private val ensureHydrated: () -> Unit,
    private val hasTask: (String) -> Boolean,
    private val fileDeleter: (FileHandle) -> DeleteOutcome,
    private val stopOfflinePlayback: suspend (String) -> Unit,
    private val deleteSidecars: (Collection<String>) -> Unit,
) {
    private val context: Context get() = contextOf()

    private fun hasTreeWriteGrant(treeUri: String): Boolean = saveLocation.hasTreeWriteGrant(treeUri)

    private fun removed() = CallResult(ok = true, code = "", message = "", data = "removed")

    /**
     * Removes a finished download's entry; with deleteFile, a completed
     * one's saved file is deleted first (MediaStore, SAF or the app's own
     * folder), and the entry is kept when that fails. Active downloads and
     * a delete already in progress are refused with "busy".
     */
    suspend fun deleteDownload(downloadId: String, deleteFile: Boolean): CallResult {
        ensureHydrated()
        val id = downloadId.trim()
        if (id.isEmpty()) return BridgeCoordinator.failure("not_found", "download id is empty")
        val handle: FileHandle? = when (val start = ledger.beginDelete(id, deleteFile, hasTask)) {
            DownloadLedger.DeleteStart.Absent -> return removed()
            DownloadLedger.DeleteStart.Busy ->
                return BridgeCoordinator.failure("busy", "cancel the active download before deleting it")
            DownloadLedger.DeleteStart.InProgress ->
                return BridgeCoordinator.failure("busy", "deletion is already in progress")
            DownloadLedger.DeleteStart.RecordRemoved -> {
                deleteSidecars(listOf(id))
                return removed()
            }
            is DownloadLedger.DeleteStart.Deleting -> start.handle
        }
        return try {
            withContext(Dispatchers.IO) {
                if (handle == null) {
                    return@withContext BridgeCoordinator.failure(
                        "not_found",
                        "saved file handle is unavailable; you can remove the record instead",
                    )
                }
                val outcome = try {
                    deleteHoldingTreeRef(id, handle)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "deleteDownload: ${t.javaClass.simpleName}")
                    DeleteOutcome.Failed("internal", MSG_NOT_DELETED)
                }
                when (outcome) {
                    is DeleteOutcome.Failed -> BridgeCoordinator.failure(outcome.code, outcome.message)
                    else -> {
                        // Inside the IO block: a caller cancelled after the deletion still gets the record removed.
                        ledger.remove(id)
                        deleteSidecars(listOf(id))
                        val data = if (outcome is DeleteOutcome.AlreadyGone) "missing" else "deleted"
                        CallResult(ok = true, code = "", message = "", data = data)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            BridgeCoordinator.failure("internal", BridgeCoordinator.describeSanitized(t))
        } finally {
            ledger.endDelete(id)
        }
    }

    /**
     * Stops offline playback of id, then runs [fileDeleter] on handle. A
     * SAF one takes a reference on its folder's grant first (under dirLock
     * with the grant check) and holds it across both: playback letting go of
     * its own reference then never drops a replaced or reset folder's last
     * one (which would release the grant before the delete), and the grant
     * outlives the delete. A folder whose grant is gone is refused before
     * playback is touched.
     */
    private suspend fun deleteHoldingTreeRef(id: String, handle: FileHandle): DeleteOutcome {
        val treeUri = handle.treeUri
        if (handle.kind != FileHandle.TREE || treeUri.isBlank()) {
            stopPlaybackBeforeDelete(id)
            return fileDeleter(handle)
        }
        val acquired = saveLocation.acquireIfWritable(treeUri)
        if (!acquired) return DeleteOutcome.Failed("permission", MSG_FOLDER_REVOKED)
        try {
            stopPlaybackBeforeDelete(id)
            return fileDeleter(handle)
        } finally {
            saveLocation.releaseTreeRef(treeUri)
        }
    }

    /** Playback of this very file stops first: the player closes it and drops its own folder reference. */
    private suspend fun stopPlaybackBeforeDelete(id: String) {
        try {
            stopOfflinePlayback(id)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "offline playback not stopped before deleting: ${t.javaClass.simpleName}")
        }
    }

    /** The production [fileDeleter]: never throws. */
    fun deleteHandle(handle: FileHandle): DeleteOutcome {
        return try {
            when (handle.kind) {
                FileHandle.MEDIA -> deleteMedia(handle)
                FileHandle.TREE -> deleteTreeDocument(handle)
                FileHandle.FILE -> {
                    val root = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
                        ?: return DeleteOutcome.Failed("internal", "external storage is not available")
                    deleteAppFile(handle.uriOrPath, File(root, SUBDIR), handle.sizeBytes)
                }
                else -> DeleteOutcome.Failed("internal", MSG_BAD_LOCATION)
            }
        } catch (e: SecurityException) {
            DeleteOutcome.Failed("permission", MSG_NO_PERMISSION)
        } catch (t: Throwable) {
            Log.w(TAG, "delete failed: ${t.javaClass.simpleName}")
            DeleteOutcome.Failed("internal", MSG_NOT_DELETED)
        }
    }

    /** A MediaStore row this app inserted (Android 10+), checked to still be the saved file first. */
    private fun deleteMedia(handle: FileHandle): DeleteOutcome {
        val uri = Uri.parse(handle.uriOrPath)
        if (uri.scheme != "content" || uri.authority != MediaStore.AUTHORITY) {
            return DeleteOutcome.Failed("internal", MSG_BAD_LOCATION)
        }
        val resolver = context.contentResolver
        return try {
            val cursor = resolver.query(
                uri, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE), null, null, null,
            ) ?: return DeleteOutcome.Failed("internal", MSG_UNVERIFIED)
            val queriedSize = cursor.use { c ->
                if (!c.moveToFirst()) return DeleteOutcome.AlreadyGone
                val i = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                if (i < 0 || c.isNull(i)) -1L else c.getLong(i)
            }
            verifyMediaTarget(handle, queriedSize)?.let { return it }
            if (resolver.delete(uri, null, null) >= 1) {
                DeleteOutcome.Deleted
            } else {
                // 0 rows: gone already, or kept by the provider. A null cursor confirms nothing.
                val exists = resolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)
                    ?.use { it.count > 0 } ?: true
                if (exists) DeleteOutcome.Failed("internal", MSG_NOT_DELETED) else DeleteOutcome.AlreadyGone
            }
        } catch (e: FileNotFoundException) {
            DeleteOutcome.AlreadyGone
        } catch (e: SecurityException) {
            // Includes RecoverableSecurityException: a row no longer owned (e.g. after a reinstall).
            DeleteOutcome.Failed("permission", MSG_NO_PERMISSION)
        }
    }

    /** A SAF document's MIME type ("" when unknown) and size (-1 when unknown). */
    internal class DocInfo(val mimeType: String, val size: Long)

    /**
     * The document's row, null when the provider has none; a provider that
     * answers no cursor at all can't be verified (IOException), and an
     * unknown document may throw FileNotFoundException or IllegalArgumentException.
     */
    fun queryTreeDocument(uri: Uri): DocInfo? {
        val cursor = context.contentResolver.query(
            uri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
            ),
            null, null, null,
        ) ?: throw IOException("the folder's provider did not answer")
        return cursor.use { c ->
            if (!c.moveToFirst()) return null
            val m = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val s = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            DocInfo(
                mimeType = if (m < 0 || c.isNull(m)) "" else c.getString(m).orEmpty(),
                size = if (s < 0 || c.isNull(s)) -1L else c.getLong(s),
            )
        }
    }

    /** Whether the picked folder (the tree's root document) is mounted and answers a query. */
    private fun treeRootReachable(handle: FileHandle, doc: Uri): Boolean = try {
        val tree = if (handle.treeUri.isNotBlank()) Uri.parse(handle.treeUri) else doc
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        context.contentResolver.query(
            root, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null,
        )?.use { it.moveToFirst() } ?: false
    } catch (t: Throwable) {
        false
    }

    /**
     * A SAF document in a picked folder, while that folder's persisted write
     * grant is still held, and only once it is checked to still be the saved
     * audio file (never a folder: deleteDocument would remove it recursively).
     */
    private fun deleteTreeDocument(handle: FileHandle): DeleteOutcome {
        val uri = Uri.parse(handle.uriOrPath)
        if (uri.scheme != "content") return DeleteOutcome.Failed("internal", MSG_BAD_LOCATION)
        if (handle.treeUri.isNotBlank() && !hasTreeWriteGrant(handle.treeUri)) {
            return DeleteOutcome.Failed("permission", MSG_FOLDER_REVOKED)
        }
        val resolver = context.contentResolver
        // Not found (no row, FileNotFoundException, a provider's IllegalArgumentException):
        // gone only while access is held and the folder itself is still there.
        fun missing(): DeleteOutcome = treeDocumentMissing(
            grantHeld = handle.treeUri.isBlank() || hasTreeWriteGrant(handle.treeUri),
            treeRootReachable = treeRootReachable(handle, uri),
        )
        return try {
            val info = try {
                queryTreeDocument(uri)
            } catch (e: FileNotFoundException) {
                null
            } catch (e: IllegalArgumentException) {
                null
            } ?: return missing()
            verifyTreeTarget(handle, info.mimeType, info.size)?.let { return it }
            if (DocumentsContract.deleteDocument(resolver, uri)) {
                DeleteOutcome.Deleted
            } else {
                // false (before Android 10 any failure): see whether the document is still there.
                val still = try {
                    queryTreeDocument(uri)
                } catch (e: FileNotFoundException) {
                    null
                } catch (e: IllegalArgumentException) {
                    null
                }
                if (still != null) DeleteOutcome.Failed("internal", MSG_NOT_DELETED) else missing()
            }
        } catch (e: SecurityException) {
            DeleteOutcome.Failed("permission", MSG_FOLDER_REVOKED)
        } catch (e: FileNotFoundException) {
            missing()
        } catch (e: IllegalArgumentException) {
            missing()
        } catch (e: IOException) {
            DeleteOutcome.Failed("internal", MSG_UNVERIFIED)
        }
    }

    /** The production [mediaRowQuerier]: (ID, SIZE) of this app's MediaStore row. */
    fun queryMediaRow(handle: FileHandle): Long? {
        val uri = Uri.parse(handle.uriOrPath)
        if (uri.scheme != "content" || uri.authority != MediaStore.AUTHORITY) {
            throw IllegalArgumentException(MSG_BAD_LOCATION)
        }
        val cursor = context.contentResolver.query(
            uri, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE), null, null, null,
        ) ?: throw IOException(MSG_UNVERIFIED)
        return cursor.use { c ->
            if (!c.moveToFirst()) return null
            val i = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
            if (i < 0 || c.isNull(i)) -1L else c.getLong(i)
        }
    }

    /** What [confinedRegularFile] found. */
    internal sealed class ConfinedFile {
        /** The canonical regular file (never a link, a folder, or outside the allowed folder). */
        data class Ok(val file: File) : ConfinedFile()

        /** Nothing there (and no dangling link under that name). */
        object Missing : ConfinedFile()

        /** Not a file this app may touch there (code "permission"), or no longer the one written ("internal"). */
        data class Refused(val code: String, val message: String) : ConfinedFile()
    }

    companion object {
        private const val MSG_NO_PERMISSION = "AsukaMujica no longer has permission to delete this file"
        private const val MSG_FOLDER_REVOKED = "folder access was revoked; re-select that folder or delete the file in Files"
        private const val MSG_NOT_DELETED = "the audio file could not be deleted"
        private const val MSG_BAD_LOCATION = "the saved file location is not valid"
        private const val MSG_REPLACED =
            "the file at this location was modified or replaced; remove only the record or delete it in Files"
        private const val MSG_IS_FOLDER = "target is a folder, not the saved audio file"
        private const val MSG_FOLDER_UNAVAILABLE =
            "the download folder is currently unavailable; reconnect storage or remove only the record"
        private const val MSG_UNVERIFIED = "the saved file could not be checked before deleting it"

        /**
         * Whether a SAF document about to be deleted is still the saved audio
         * file (pure JVM): null to go on, else why it is refused. A folder is
         * always refused; a known size that differs, or a non-audio MIME type
         * other than the one written, means the file was replaced.
         */
        internal fun verifyTreeTarget(handle: FileHandle, queriedMime: String, queriedSize: Long): DeleteOutcome.Failed? {
            if (queriedMime == DocumentsContract.Document.MIME_TYPE_DIR) {
                return DeleteOutcome.Failed("internal", MSG_IS_FOLDER)
            }
            if (handle.sizeBytes > 0 && queriedSize >= 0 && queriedSize != handle.sizeBytes) {
                return DeleteOutcome.Failed("internal", MSG_REPLACED)
            }
            if (queriedMime.isNotBlank() &&
                !queriedMime.startsWith("audio/", ignoreCase = true) &&
                !queriedMime.equals("application/ogg", ignoreCase = true) &&
                !queriedMime.equals("video/mp4", ignoreCase = true) &&
                !queriedMime.equals("video/webm", ignoreCase = true) &&
                handle.mimeType.isNotBlank() &&
                !queriedMime.equals(handle.mimeType, ignoreCase = true)
            ) {
                return DeleteOutcome.Failed("internal", MSG_REPLACED)
            }
            return null
        }

        /** Whether a MediaStore row about to be deleted is still the saved file (pure JVM): null to go on. */
        internal fun verifyMediaTarget(handle: FileHandle, queriedSize: Long): DeleteOutcome.Failed? =
            if (handle.sizeBytes > 0 && queriedSize >= 0 && queriedSize != handle.sizeBytes) {
                DeleteOutcome.Failed("internal", MSG_REPLACED)
            } else {
                null
            }

        /**
         * A SAF document that can't be found (pure JVM): gone only while the
         * folder's write grant is held and the folder itself still answers; an
         * unmounted or unreachable folder keeps the record ("unavailable").
         */
        internal fun treeDocumentMissing(grantHeld: Boolean, treeRootReachable: Boolean): DeleteOutcome = when {
            !grantHeld -> DeleteOutcome.Failed("permission", MSG_FOLDER_REVOKED)
            !treeRootReachable -> DeleteOutcome.Failed("unavailable", MSG_FOLDER_UNAVAILABLE)
            else -> DeleteOutcome.AlreadyGone
        }

        /** Whether f itself (not what it points to) is a symbolic link, when java.nio can tell (API 26+, the JVM). */
        @SuppressLint("NewApi")
        private fun isSymlinkNio(f: File): Boolean = try {
            if (Build.VERSION.SDK_INT in 1..25) false else java.nio.file.Files.isSymbolicLink(f.toPath())
        } catch (t: Throwable) {
            false
        }

        /**
         * Deletes path only when it is a regular file strictly inside
         * allowedDir's canonical directory (pure JVM): `..`, any other location,
         * a directory and a symbolic link (dangling, pointing out, or pointing at
         * another file inside; never followed) are refused with "permission"; a
         * file whose length is no longer expectedSizeBytes (when known) with
         * "internal".
         */
        internal fun deleteAppFile(path: String, allowedDir: File, expectedSizeBytes: Long = -1L): DeleteOutcome =
            when (val c = confinedRegularFile(path, allowedDir, expectedSizeBytes)) {
                is ConfinedFile.Ok ->
                    if (c.file.delete()) DeleteOutcome.Deleted else DeleteOutcome.Failed("internal", MSG_NOT_DELETED)
                ConfinedFile.Missing -> DeleteOutcome.AlreadyGone
                is ConfinedFile.Refused -> DeleteOutcome.Failed(c.code, c.message)
            }

        /**
         * Whether path is a regular file strictly inside allowedDir's canonical
         * directory (pure JVM; shared by deleting and playing an app-folder
         * download and reading the offline cache): `..`, any other location, a
         * directory and a symbolic link (dangling, pointing out, or pointing at
         * another file inside; never followed) are refused with "permission"; a
         * file whose length is no longer expectedSizeBytes (when known) with
         * "internal".
         */
        internal fun confinedRegularFile(path: String, allowedDir: File, expectedSizeBytes: Long = -1L): ConfinedFile {
            if (path.isBlank() || path.indexOf('\u0000') >= 0 || !File(path).isAbsolute) {
                return ConfinedFile.Refused("permission", MSG_NO_PERMISSION)
            }
            val raw = File(path)
            val name = raw.name
            val dir: File
            val file: File
            val lexical: File
            try {
                dir = allowedDir.canonicalFile
                file = raw.canonicalFile
                val parent = raw.parentFile?.canonicalFile ?: return ConfinedFile.Refused("permission", MSG_NO_PERMISSION)
                lexical = File(parent, name)
            } catch (e: IOException) {
                return ConfinedFile.Refused("internal", MSG_NOT_DELETED)
            }
            // Symlinks first, before exists()/isFile (both follow them): with the parent resolved, a
            // last component that is a link canonicalizes to its target, not to parent/name.
            if (name.isEmpty() || name == "." || name == ".." || lexical.path != file.path || isSymlinkNio(lexical)) {
                return ConfinedFile.Refused("permission", MSG_NO_PERMISSION)
            }
            var ancestor = file.parentFile
            while (ancestor != null && ancestor != dir) ancestor = ancestor.parentFile
            if (ancestor == null) return ConfinedFile.Refused("permission", MSG_NO_PERMISSION)
            if (!file.exists()) {
                // exists() follows links: an entry still listed under that name is a dangling link (API 24-25).
                val listed = file.parentFile?.list()?.contains(name) ?: false
                return if (listed) ConfinedFile.Refused("permission", MSG_NO_PERMISSION) else ConfinedFile.Missing
            }
            if (!file.isFile) return ConfinedFile.Refused("permission", MSG_NO_PERMISSION)
            if (expectedSizeBytes > 0 && file.length() != expectedSizeBytes) {
                return ConfinedFile.Refused("internal", MSG_REPLACED)
            }
            return ConfinedFile.Ok(file)
        }
    }
}

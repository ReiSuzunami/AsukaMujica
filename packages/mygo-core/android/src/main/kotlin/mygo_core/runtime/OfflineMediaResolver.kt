package mygo_core.runtime

import android.net.Uri
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mygo_core.DownloadItem
import mygo_core.MyGoError
import mygo_core.QueueTrack
import mygo_core.runtime.DownloadFileDeleter.Companion.confinedRegularFile
import mygo_core.runtime.DownloadFileDeleter.Companion.verifyMediaTarget
import mygo_core.runtime.DownloadFileDeleter.Companion.verifyTreeTarget
import mygo_core.runtime.DownloadFileDeleter.ConfinedFile
import mygo_core.runtime.DownloadFileDeleter.DocInfo
import mygo_core.runtime.TrackDownloader.MAX_OFFLINE_ARTWORK_BYTES
import mygo_core.runtime.TrackDownloader.MAX_OFFLINE_LYRICS_BYTES
import mygo_core.runtime.TrackDownloader.OfflineMedia
import mygo_core.runtime.TrackDownloader.TAG
import org.json.JSONObject

/**
 * Offline playback of completed downloads: their cached covers and lyrics
 * (written after a download, swept with its record) and the verified
 * playable target of a saved file. Holds no state of its own: the list,
 * the folder references and the facade's seams come in as lambdas read at
 * call time.
 */
internal class OfflineMediaResolver(
    private val scope: CoroutineScope,
    private val dispatchCacheCleanup: (() -> Unit) -> Unit,
    private val sessionRetainer: (String) -> Unit,
    private val sessionReleaser: (String) -> Unit,
    private val trackExtraJob: (String, Job) -> Unit,
    private val ensureHydrated: () -> Unit,
    private val completedEntry: (String) -> Pair<DownloadItem, FileHandle>?,
    private val isTracked: (String) -> Boolean,
    private val acquireReadableTree: (String) -> Boolean,
    private val releaseTreeRef: (String) -> Unit,
    private val appDownloadDir: () -> File?,
    private val mediaRowQuerier: (FileHandle) -> Long?,
    private val treeDocQuerier: (FileHandle) -> DocInfo?,
) {
    /** Hands block to [dispatchCacheCleanup]; never throws. Callers never hold listLock. */
    fun cleanupCache(block: () -> Unit) {
        try {
            dispatchCacheCleanup(block)
        } catch (t: Throwable) {
            Log.d(TAG, "offline cache cleanup not dispatched: ${t.javaClass.simpleName}")
        }
    }

    /** Drops the cached covers / lyrics of ids (no longer listed), off listLock. */
    fun deleteSidecars(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val snapshot = ids.toList()
        cleanupCache { for (id in snapshot) deleteOfflineCache(id) }
    }

    /** App-private covers of completed downloads (`<id>.art`): an artwork root ([BridgeCoordinator.artworkRoots]). */
    fun offlineArtworkDir(): File = File(File(BridgeCoordinator.filesDir, OFFLINE_CACHE_DIR), "artwork")

    /** App-private lyrics of completed downloads (`<id>.lyrics.json`): never an artwork root. */
    fun offlineLyricsDir(): File = File(File(BridgeCoordinator.filesDir, OFFLINE_CACHE_DIR), "lyrics")

    private fun offlineArtworkFile(id: String): File? = if (isSafeId(id)) File(offlineArtworkDir(), id + ART_SUFFIX) else null

    private fun offlineLyricsFile(id: String): File? = if (isSafeId(id)) File(offlineLyricsDir(), id + LYRICS_SUFFIX) else null

    /** Deletes id's cached cover and lyrics (and any leftover temp files); never throws. */
    fun deleteOfflineCache(id: String) {
        if (!isSafeId(id)) return
        try {
            for (f in listOfNotNull(offlineArtworkFile(id), offlineLyricsFile(id))) {
                f.delete()
                File(f.path + TMP_SUFFIX).delete()
            }
        } catch (t: Throwable) {
            Log.d(TAG, "offline cache not deleted: ${t.javaClass.simpleName}")
        }
    }

    /**
     * Deletes cache files of downloads neither in keepIds (listed at hydration) nor listed now (one
     * enqueued since writes its cover meanwhile); runs off listLock (see [dispatchCacheCleanup]). Never throws.
     */
    fun sweepOrphanCache(keepIds: Set<String>) {
        try {
            for (dir in listOf(offlineArtworkDir(), offlineLyricsDir())) {
                dir.listFiles()?.forEach { f ->
                    val id = offlineCacheIdOf(f.name)
                    if (id == null || (id !in keepIds && !isTracked(id))) {
                        f.delete()
                    }
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "offline cache not swept: ${t.javaClass.simpleName}")
        }
    }

    /** path's canonical form when it is a cached cover of ours (a non-link regular file of sane size), else "". */
    internal fun validOfflineArtworkPath(path: String): String {
        if (path.isBlank()) return ""
        return try {
            val c = confinedRegularFile(path, offlineArtworkDir()) as? ConfinedFile.Ok ?: return ""
            if (c.file.canRead() && c.file.length() in 1..MAX_OFFLINE_ARTWORK_BYTES) c.file.path else ""
        } catch (t: Throwable) {
            ""
        }
    }

    /** Up to maxBytes of f, or null when it is (or grew) larger. */
    private fun readBounded(f: File, maxBytes: Long): ByteArray? {
        f.inputStream().use { input ->
            val out = ByteArrayOutputStream(minOf(f.length(), maxBytes).toInt().coerceAtLeast(0))
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    /** Writes dest through dest.tmp renamed over it; false (nothing left behind) on any failure. Never throws. */
    private fun writeAtomically(dest: File, write: (OutputStream) -> Unit): Boolean {
        val tmp = File(dest.path + TMP_SUFFIX)
        return try {
            val dir = dest.parentFile ?: return false
            if (!dir.isDirectory && !dir.mkdirs()) return false
            FileOutputStream(tmp).use { out ->
                write(out)
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (tmp.renameTo(dest)) {
                true
            } else {
                tmp.delete()
                false
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            false
        }
    }

    /** The cached lyrics JSON of downloadId (the plugin's lyrics() payload), or "" (never throws). */
    suspend fun offlineLyrics(downloadId: String): String = withContext(Dispatchers.IO) { readOfflineLyrics(downloadId) }

    /**
     * [offlineLyrics]' read (pure JVM): only `<id>.lyrics.json` of a safe id,
     * a regular non-link file canonically inside [offlineLyricsDir], at most
     * [MAX_OFFLINE_LYRICS_BYTES] of a JSON object; else "".
     */
    internal fun readOfflineLyrics(downloadId: String): String {
        val id = downloadId.trim()
        if (!isSafeId(id)) return ""
        return try {
            val dir = offlineLyricsDir()
            val f = (confinedRegularFile(File(dir, id + LYRICS_SUFFIX).path, dir) as? ConfinedFile.Ok)?.file
                ?: return ""
            if (f.length() !in 1..MAX_OFFLINE_LYRICS_BYTES) return ""
            val bytes = readBounded(f, MAX_OFFLINE_LYRICS_BYTES) ?: return ""
            val text = String(bytes, Charsets.UTF_8)
            JSONObject(text) // what was written was an object; anything else isn't ours
            text
        } catch (t: Throwable) {
            ""
        }
    }

    /**
     * After a download's file is committed (its engine session still held):
     * its cover and lyrics, cached for offline playback, in parallel and each
     * bounded by [OFFLINE_EXTRAS_TIMEOUT_MS]. Strictly best-effort: never
     * throws, never fails the download. The cached cover's path, or "".
     */
    suspend fun cacheOfflineExtras(id: String, pluginId: String, track: QueueTrack, sessionGen: Long): String {
        if (!isSafeId(id)) return ""
        return try {
            coroutineScope {
                val lyrics = async { cacheOfflineLyrics(id, pluginId, track.trackId) }
                val art = if (track.artworkUrl.isBlank()) "" else cacheOfflineArtwork(id, pluginId, track.artworkUrl, sessionGen)
                lyrics.await()
                art
            }
        } catch (t: Throwable) {
            Log.d(TAG, "offline cover/lyrics not cached: ${t.javaClass.simpleName}")
            ""
        }
    }

    /**
     * block on IO holding its own engine session of pluginId (so one that
     * outlives the wait still runs against a retained VM); its answer when it
     * came within timeoutMs, else null (it finishes alone, its answer dropped).
     */
    suspend fun <T : Any> boundedEngineCall(pluginId: String, timeoutMs: Long, block: suspend () -> T?): T? {
        val call = scope.async(start = CoroutineStart.LAZY) {
            val retained = runCatching { sessionRetainer(pluginId) }.isSuccess
            try {
                block()
            } catch (t: Throwable) {
                null
            } finally {
                if (retained) runCatching { sessionReleaser(pluginId) }
            }
        }
        // Tracked before it starts: a drain of pluginId ([cancelAndDrainPlugin]) never misses it.
        trackExtraJob(pluginId, call)
        call.start()
        return try {
            withTimeoutOrNull(timeoutMs) { call.await() }
        } catch (t: Throwable) {
            null
        }
    }

    private suspend fun cacheOfflineArtwork(id: String, pluginId: String, artworkUrl: String, sessionGen: Long): String {
        val dest = offlineArtworkFile(id) ?: return ""
        val resolved = boundedEngineCall(pluginId, OFFLINE_EXTRAS_TIMEOUT_MS) {
            BridgeCoordinator.resolveArtworkFor(pluginId, artworkUrl, 600L, sessionGen).takeIf { it.isNotEmpty() }
        } ?: return ""
        return withContext(Dispatchers.IO) {
            try {
                val src = File(resolved)
                if (!src.isFile || !src.canRead() || src.length() !in 1..MAX_OFFLINE_ARTWORK_BYTES) return@withContext ""
                val bytes = readBounded(src, MAX_OFFLINE_ARTWORK_BYTES) ?: return@withContext ""
                if (bytes.isEmpty() || !writeAtomically(dest) { it.write(bytes) }) return@withContext ""
                validOfflineArtworkPath(dest.path)
            } catch (t: Throwable) {
                ""
            }
        }
    }

    private suspend fun cacheOfflineLyrics(id: String, pluginId: String, trackId: String) {
        val dest = offlineLyricsFile(id) ?: return
        val data = boundedEngineCall(pluginId, OFFLINE_EXTRAS_TIMEOUT_MS) {
            BridgeCoordinator.callBlocking(pluginId, "lyrics", JSONObject().put("id", trackId).toString())
        } ?: return
        withContext(Dispatchers.IO) {
            try {
                val text = data.trim()
                if (text.isEmpty() || text == "null") return@withContext
                JSONObject(text) // throws unless an object
                val bytes = text.toByteArray(Charsets.UTF_8)
                if (bytes.size > MAX_OFFLINE_LYRICS_BYTES) return@withContext
                writeAtomically(dest) { it.write(bytes) }
            } catch (t: Throwable) {
                // Not lyrics we can keep.
            }
        }
    }

    /**
     * What [resolveOfflineTarget] verified (pure JVM): kind is a [FileHandle]
     * kind, location its content URI or absolute path; treeUri is set when a
     * folder reference is held for the caller (released with [releaseTreeRef]).
     */
    internal data class OfflineTarget(
        val kind: String,
        val location: String,
        val mimeType: String?,
        val artworkPath: String,
        val treeUri: String?,
    )

    private fun offlineGone() =
        BridgeCoordinator.bridgeError(MyGoError.UNAVAILABLE, "downloaded audio file is no longer available")

    private fun offlineFolderLost() = BridgeCoordinator.bridgeError(
        MyGoError.SETUP,
        "access to the download folder was lost; re-select it in App Settings to play this download",
    )

    /**
     * The completed download downloadId as a playable URI, checked first to
     * still be the file it saved (as strictly as before deleting it); a SAF
     * one comes with a reference held on its folder's grant (treeUri), which
     * the player releases ([releaseTreeRef]) once it moves off the track.
     * Throws MyGoException (unavailable, or setup for a lost folder grant). Blocking: call on IO.
     */
    fun resolvePlayableOffline(downloadId: String): OfflineMedia {
        val t = resolveOfflineTarget(downloadId)
        try {
            val uri = if (t.kind == FileHandle.FILE) Uri.fromFile(File(t.location)) else Uri.parse(t.location)
            return OfflineMedia(uri, t.mimeType, t.artworkPath, t.treeUri)
        } catch (e: Throwable) {
            t.treeUri?.let { releaseTreeRef(it) }
            throw offlineGone()
        }
    }

    /** [resolvePlayableOffline]'s checks, without building a Uri (JVM-testable through the seams above). */
    internal fun resolveOfflineTarget(downloadId: String): OfflineTarget {
        ensureHydrated()
        val id = downloadId.trim()
        val (item, handle) = completedEntry(id) ?: throw offlineGone()
        val mime = handle.mimeType.ifBlank { null }
        val art = validOfflineArtworkPath(item.artworkPath)
        return when (handle.kind) {
            FileHandle.MEDIA -> {
                verifyOfflineMedia(handle)
                OfflineTarget(FileHandle.MEDIA, handle.uriOrPath, mime, art, null)
            }
            FileHandle.TREE -> {
                val treeUri = acquireOfflineTree(handle)
                try {
                    verifyOfflineTreeDocument(handle)
                } catch (t: Throwable) {
                    treeUri?.let { releaseTreeRef(it) }
                    throw t
                }
                OfflineTarget(FileHandle.TREE, handle.uriOrPath, mime, art, treeUri)
            }
            FileHandle.FILE -> {
                val dir = try {
                    appDownloadDir()
                } catch (t: Throwable) {
                    null
                } ?: throw BridgeCoordinator.bridgeError(MyGoError.UNAVAILABLE, "external storage is not available")
                val file = when (val c = confinedRegularFile(handle.uriOrPath, dir, handle.sizeBytes)) {
                    is ConfinedFile.Ok -> c.file
                    else -> throw offlineGone()
                }
                OfflineTarget(FileHandle.FILE, file.path, mime, art, null)
            }
            else -> throw offlineGone()
        }
    }

    /** The MediaStore row still exists with the size written. */
    private fun verifyOfflineMedia(handle: FileHandle) {
        val size = try {
            mediaRowQuerier(handle)
        } catch (e: FileNotFoundException) {
            null
        } catch (t: Throwable) {
            Log.w(TAG, "offline MediaStore row not verified: ${t.javaClass.simpleName}")
            throw offlineGone()
        } ?: throw offlineGone()
        if (verifyMediaTarget(handle, size) != null) throw offlineGone()
    }

    /**
     * A reference on handle's folder grant, taken under dirLock together with
     * checking that the persisted read grant is still held (null for an old
     * handle without its tree); SETUP when it isn't.
     */
    private fun acquireOfflineTree(handle: FileHandle): String? {
        val treeUri = handle.treeUri.takeIf { it.isNotBlank() } ?: return null
        val acquired = acquireReadableTree(treeUri)
        if (!acquired) throw offlineFolderLost()
        return treeUri
    }

    /** The SAF document is still the saved audio file (never a folder, the size written). */
    private fun verifyOfflineTreeDocument(handle: FileHandle) {
        val info = try {
            treeDocQuerier(handle)
        } catch (e: SecurityException) {
            throw offlineFolderLost()
        } catch (e: FileNotFoundException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } catch (t: Throwable) {
            Log.w(TAG, "offline document not verified: ${t.javaClass.simpleName}")
            throw offlineGone()
        } ?: throw offlineGone()
        if (verifyTreeTarget(handle, info.mimeType, info.size) != null) throw offlineGone()
    }

    companion object {
        /** How long a finished download waits for its cover / lyrics (each, in parallel) before giving up on them. */
        private const val OFFLINE_EXTRAS_TIMEOUT_MS = 4_000L
        private const val OFFLINE_CACHE_DIR = "offline-cache"
        private const val ART_SUFFIX = ".art"
        private const val LYRICS_SUFFIX = ".lyrics.json"
        private const val TMP_SUFFIX = ".tmp"
        private val SAFE_ID = Regex("^[A-Za-z0-9_-]{1,64}$")

        /** Whether id may name a cache file: 1-64 of `A-Z a-z 0-9 _ -` (download ids are UUIDs). */
        internal fun isSafeId(id: String): Boolean = SAFE_ID.matches(id)

        /** The download id a cache file name belongs to, or null for a name that isn't one of ours. */
        internal fun offlineCacheIdOf(name: String): String? {
            val base = name.removeSuffix(TMP_SUFFIX)
            val id = when {
                base.endsWith(ART_SUFFIX) -> base.removeSuffix(ART_SUFFIX)
                base.endsWith(LYRICS_SUFFIX) -> base.removeSuffix(LYRICS_SUFFIX)
                else -> return null
            }
            return id.takeIf { isSafeId(it) }
        }
    }
}

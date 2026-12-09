package mygo_core.runtime

import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import mygo_core.DownloadItem
import mygo_core.QueueTrack
import mygo_core.runtime.DownloadHistoryCodec.decodeHistory
import mygo_core.runtime.DownloadHistoryCodec.encodeHistory
import mygo_core.runtime.DownloadHistoryCodec.isActive
import mygo_core.runtime.DownloadHistoryCodec.trimHistory
import mygo_core.runtime.DownloadHistoryCodec.validHandle
import mygo_core.runtime.TrackDownloader.CANCELLED
import mygo_core.runtime.TrackDownloader.COMPLETED
import mygo_core.runtime.TrackDownloader.Completed
import mygo_core.runtime.TrackDownloader.FAILED
import mygo_core.runtime.TrackDownloader.QUEUED
import mygo_core.runtime.TrackDownloader.TAG

private const val KEY_HISTORY = "history"

/**
 * The download list, the completed downloads' file handles, the deletes in
 * flight and the persisted history, all guarded by one private listLock
 * (never nested with [DownloadSaveLocation]'s dirLock). What another owner
 * holds (the facade's tasks) comes in as lambdas evaluated inside the lock.
 */
internal class DownloadLedger(
    private val prefsOf: () -> SharedPreferences,
    private val validOfflineArtworkPath: (String) -> String,
    private val onHydrated: (keepIds: Set<String>) -> Unit,
) {
    private val prefs: SharedPreferences get() = prefsOf()

    private val state = MutableStateFlow<List<DownloadItem>>(emptyList())
    private val listLock = Any()

    /** Completed downloads' committed files by download id (native only; guarded by listLock). */
    private val handles = HashMap<String, FileHandle>()

    /** Ids whose saved file is being deleted right now (guarded by listLock). */
    private val deletingIds = HashSet<String>()

    /**
     * Whether the persisted history was merged into the list (set under
     * listLock, and only once the preferences could be read: until then
     * nothing is persisted either, so an unreadable store is never overwritten).
     */
    @Volatile private var hydrated = false
    /** Whether the persisted ledger was already loaded (reading it never triggers the load). */
    val isHydrated: Boolean get() = hydrated

    /** The list, newest first. */
    val items: StateFlow<List<DownloadItem>> get() = state

    fun update(id: String, change: (DownloadItem) -> DownloadItem) {
        state.update { list -> list.map { if (it.id == id) change(it) else it } }
    }

    /** [TrackDownloader.clearFinished]'s critical section: every finished entry dropped; their ids. */
    fun clearFinished(): List<String> = synchronized(listLock) {
        val before = state.value.mapTo(HashSet()) { it.id }
        state.update { list -> list.filter { isActive(it.status) } }
        persistHistoryLocked() // prunes the dropped entries' handles too
        droppedIdsLocked(before)
    }

    /** The ids in before that are no longer listed; the caller holds listLock. */
    private fun droppedIdsLocked(before: Set<String>): List<String> {
        val now = state.value.mapTo(HashSet()) { it.id }
        return before.filter { it !in now }
    }

    /**
     * Merges the persisted history behind this process's entries, once,
     * when the preferences can be read (without an Android Context, as in
     * JVM tests, it stays unhydrated and nothing is persisted).
     */
    fun ensureHydrated() {
        if (hydrated) return
        val keepIds = hydrateOnce() ?: return
        // Covers / lyrics of entries no longer listed (trimmed, or never persisted before a crash) go, off listLock.
        onHydrated(keepIds)
    }

    /** [ensureHydrated]'s merge: the ids listed right after this call hydrated, else null (already, or not yet, hydrated). */
    private fun hydrateOnce(): Set<String>? {
        synchronized(listLock) {
            if (hydrated) return null
            val p = runCatching { prefs }.getOrNull() ?: return null
            // An unreadable store is not an empty one: stay unhydrated so nothing ever overwrites it.
            val raw = try {
                p.getString(KEY_HISTORY, null)
            } catch (t: Throwable) {
                Log.w(TAG, "download history unreadable: ${t.javaClass.simpleName}")
                return null
            }
            val history = decodeHistory(raw)
            val present = state.value.mapTo(HashSet()) { it.id }
            // A persisted cover path is only kept while it is still a cached cover of ours.
            val restored = history.items.filter { it.id !in present }.map {
                if (it.artworkPath.isEmpty()) it else it.copy(artworkPath = validOfflineArtworkPath(it.artworkPath))
            }
            if (restored.isNotEmpty()) state.update { trimHistory(it + restored) }
            for ((id, h) in history.handles) if (id !in present) handles.putIfAbsent(id, h)
            hydrated = true
            // What this process finished before the store was readable is written back now.
            persistHistoryLocked()
            return state.value.mapTo(HashSet()) { it.id }
        }
    }

    /** Persists the terminal entries and their handles; the caller holds listLock. A no-op until hydrated. */
    private fun persistHistoryLocked() {
        val items = state.value
        val ids = items.mapTo(HashSet()) { it.id }
        handles.keys.retainAll(ids)
        if (!hydrated) return
        try {
            val json = encodeHistory(items, handles)
            prefs.edit { putString(KEY_HISTORY, json) }
        } catch (t: Throwable) {
            Log.w(TAG, "download history not saved: ${t.javaClass.simpleName}")
        }
    }

    /** [TrackDownloader.resetForTest]'s critical section: finished entries, handles, in-flight deletes and hydration forgotten. */
    fun resetForTest() {
        synchronized(listLock) {
            state.update { list -> list.filter { isActive(it.status) } }
            handles.clear()
            deletingIds.clear()
            hydrated = false
        }
    }

    fun handleOf(downloadId: String): FileHandle? = synchronized(listLock) { handles[downloadId] }

    /**
     * Drops id from the list and the handles and persists; the caller holds listLock and then
     * drops its offline cache with [deleteSidecars] once out of it.
     */
    private fun removeLocked(id: String) {
        state.update { list -> list.filterNot { it.id == id } }
        handles -= id
        persistHistoryLocked()
    }

    /** What [enqueue] did: the listed id, whether it was already there, and the entries the trim evicted. */
    class Enqueued(val id: String, val existing: Boolean, val evicted: List<String>)

    /**
     * [TrackDownloader.enqueue]'s critical section: an active entry of track (normalized) that is not being
     * cancelled (isCancelling) is answered as is; otherwise its queued entry is listed first, the history trimmed
     * (and persisted when that dropped entries), and start(id) creates, tracks and starts its task, all
     * under listLock.
     */
    fun enqueue(
        track: QueueTrack,
        effectiveQuality: String,
        isCancelling: (String) -> Boolean,
        start: (String) -> Unit,
    ): Enqueued {
        val pluginId = track.pluginId
        val trackId = track.trackId
        var evicted: List<String> = emptyList()
        val id = synchronized(listLock) {
            state.value.firstOrNull {
                it.pluginId == pluginId && it.trackId == trackId && isActive(it.status) &&
                    !isCancelling(it.id)
            }?.let { return Enqueued(it.id, existing = true, evicted = emptyList()) }
            val id = UUID.randomUUID().toString()
            val item = DownloadItem(
                id = id,
                pluginId = pluginId,
                trackId = trackId,
                title = track.title,
                artist = track.artist,
                quality = effectiveQuality,
                status = QUEUED,
                album = track.album,
                durationMs = track.durationMs.coerceAtLeast(0L),
            )
            val beforeIds = state.value.mapTo(HashSet()) { it.id }
            state.update { trimHistory(listOf(item) + it) }
            // Finished entries trimmed off the end leave the persisted history (and their offline cache) too.
            if (state.value.size <= beforeIds.size) {
                persistHistoryLocked()
                evicted = droppedIdsLocked(beforeIds)
            }
            start(id)
            id
        }
        return Enqueued(id, existing = false, evicted = evicted)
    }

    /**
     * [TrackDownloader.runDownload]'s end, recorded in one critical section: done's file and handle (the
     * handle lands with the COMPLETED status), else cancelled (it ended cancelling, or a queued one was
     * dropped), else failed; the history persisted.
     */
    fun recordEnd(id: String, done: Completed?, error: Throwable?, cancelling: Boolean) {
        val result = done
        synchronized(listLock) {
            when {
                result != null && error == null -> {
                    // The handle lands with the COMPLETED status: a delete never sees one without the other.
                    result.handle?.let { handles[id] = it }
                    update(id) {
                        it.copy(
                            status = COMPLETED,
                            fileName = result.fileName,
                            savedPath = result.savedPath,
                            bytesRead = result.bytes,
                            totalBytes = maxOf(result.total, result.bytes),
                            errorCode = "",
                            error = "",
                            artworkPath = result.artworkPath,
                        )
                    }
                }
                cancelling || error is CancellationException ->
                    update(id) { it.copy(status = CANCELLED, errorCode = "", error = "") }
                else -> {
                    val t = error ?: IOException("the download produced no file")
                    val message = BridgeCoordinator.describeSanitized(t)
                    Log.w(TAG, "download failed: $message")
                    update(id) { it.copy(status = FAILED, errorCode = BridgeCoordinator.codeOf(t), error = message) }
                }
            }
            persistHistoryLocked()
        }
    }

    /** What [beginDelete] found. */
    sealed class DeleteStart {
        /** Not listed (already removed). */
        object Absent : DeleteStart()

        /** Active, or still a task. */
        object Busy : DeleteStart()

        /** Another delete of it is running. */
        object InProgress : DeleteStart()

        /** Only the record went (nothing to delete on disk, or the file is kept). */
        object RecordRemoved : DeleteStart()

        /** Marked as deleting; its saved file goes next (handle null when none is known). */
        class Deleting(val handle: FileHandle?) : DeleteStart()
    }

    /** [TrackDownloader.deleteDownload]'s first critical section; hasTask is evaluated inside it. */
    fun beginDelete(id: String, deleteFile: Boolean, hasTask: (String) -> Boolean): DeleteStart =
        synchronized(listLock) {
            val item = state.value.firstOrNull { it.id == id } ?: return DeleteStart.Absent
            if (isActive(item.status) || hasTask(id)) return DeleteStart.Busy
            if (id in deletingIds) return DeleteStart.InProgress
            if (!deleteFile || item.status != COMPLETED) {
                // Nothing to delete on disk (or the user keeps the file): only the record goes.
                removeLocked(id)
                DeleteStart.RecordRemoved
            } else {
                deletingIds += id
                DeleteStart.Deleting(handles[id])
            }
        }

    /** A deleted (or already gone) file's record removed and persisted. */
    fun remove(id: String) {
        synchronized(listLock) { removeLocked(id) }
    }

    /** The delete of id ended (either way). */
    fun endDelete(id: String) {
        synchronized(listLock) { deletingIds -= id }
    }

    /** [OfflineMediaResolver.resolveOfflineTarget]'s critical section: id's completed entry and valid handle, unless being deleted. */
    fun completedEntry(id: String): Pair<DownloadItem, FileHandle>? = synchronized(listLock) {
        val item = state.value.firstOrNull { it.id == id && it.status == COMPLETED }
        val handle = handles[id]
        if (item == null || handle == null || !validHandle(handle) || id in deletingIds) null else item to handle
    }
}

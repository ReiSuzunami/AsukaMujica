package mygo_core.runtime

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Environment
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import mygo_core.CallResult
import mygo_core.DownloadItem
import mygo_core.MyGoError
import mygo_core.QueueTrack
import mygo_core.player.PlayerController
import mygo_core.player.StreamDataSources
import mygo_core.player.StreamRegistry
import mygo_core.runtime.DownloadFileDeleter.DocInfo
import mygo_core.runtime.DownloadHttpPipeline.adaptiveError
import mygo_core.runtime.DownloadHttpPipeline.downloadStreamToSink
import org.json.JSONObject

/**
 * MyGoDownload: tracks saved through their plugin's stream(), in the
 * background of the app process, to the default Music/AsukaMujica (MediaStore
 * on Android 10+, the app's external music folder before) or a folder the
 * user picked (SAF tree, persisted grant).
 *
 * Like playback, a download holds the plugin's engine session and the
 * virtual ffmpeg relay stream() went through until it ends, sends the
 * stream's merged headers through [HeadersStay.client] (credentials stay on
 * their site), and refuses HLS/DASH. A failed or cancelled download leaves no
 * partial file behind.
 */
object TrackDownloader {
    internal const val TAG = "MyGoDownload"
    private const val PREFS = "mygo_core.downloads"

    const val MAX_BYTES = 512L * 1024L * 1024L
    const val MAX_HISTORY = 100
    const val PROGRESS_BYTES = 128L * 1024L
    const val PROGRESS_MS = 150L

    /** The pluginId of a queued downloaded track (its trackId is the download id): played from disk, no engine. */
    const val OFFLINE_PLUGIN_ID = "__offline__"

    /** Upper bounds of a download's cached offline cover and lyrics. */
    const val MAX_OFFLINE_ARTWORK_BYTES = 10L * 1024L * 1024L
    const val MAX_OFFLINE_LYRICS_BYTES = 512L * 1024L

    const val QUEUED = "queued"
    const val DOWNLOADING = "downloading"
    const val COMPLETED = "completed"
    const val FAILED = "failed"
    const val CANCELLED = "cancelled"

    internal const val SUBDIR = "AsukaMujica"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val permits = Semaphore(2)

    /** Queued and running downloads by id (removed once terminal). */
    private val tasks = ConcurrentHashMap<String, Task>()

    /**
     * Detached offline-extras engine calls (cover / lyrics, see [boundedEngineCall]) by plugin id,
     * each holding its own engine session until it ends (guarded by itself).
     */
    private val extraJobs = HashMap<String, MutableSet<Job>>()

    // The collaborators each own their state and lock; what they need of the facade comes in as lambdas.
    private val ledger: DownloadLedger = DownloadLedger(
        { prefs }, validOfflineArtworkPath = { offline.validOfflineArtworkPath(it) },
        // Covers / lyrics of entries no longer listed at hydration go, off listLock.
        onHydrated = { keepIds -> offline.cleanupCache { offline.sweepOrphanCache(keepIds) } },
    )
    private val saveLocation: DownloadSaveLocation = DownloadSaveLocation(
        { prefs }, { context }, treeGrantChecker = { treeGrantChecker(it) }, grantReleaser = { grantReleaser(it) },
        treeReadGrantChecker = { treeReadGrantChecker(it) },
    )
    private val deleter: DownloadFileDeleter = DownloadFileDeleter(
        { context }, ledger, saveLocation, ensureHydrated = { ensureHydrated() }, hasTask = { tasks.containsKey(it) },
        fileDeleter = { fileDeleter(it) }, stopOfflinePlayback = { stopOfflinePlayback(it) },
        deleteSidecars = { deleteSidecars(it) },
    )
    private val offline: OfflineMediaResolver = OfflineMediaResolver(
        scope, dispatchCacheCleanup = { dispatchCacheCleanup(it) },
        sessionRetainer = { sessionRetainer(it) }, sessionReleaser = { sessionReleaser(it) },
        trackExtraJob = { p, j -> trackExtraJob(p, j) }, ensureHydrated = { ensureHydrated() },
        completedEntry = { ledger.completedEntry(it) },
        isTracked = { id -> ledger.items.value.any { it.id == id } || tasks.containsKey(id) },
        acquireReadableTree = { saveLocation.acquireIfReadable(it) }, releaseTreeRef = { releaseTreeRef(it) },
        appDownloadDir = { appDownloadDir() }, mediaRowQuerier = { mediaRowQuerier(it) },
        treeDocQuerier = { treeDocQuerier(it) },
    )

    /** Retains / releases a plugin's engine session for an extras call (tests substitute fakes; production never sets them). */
    @Volatile internal lateinit var sessionRetainer: (String) -> Unit
    @Volatile internal lateinit var sessionReleaser: (String) -> Unit

    /** The download body (tests substitute a fake; production never sets it). */
    @Volatile internal var downloadImpl: suspend (String, QueueTrack, String, DownloadLifecycle) -> Completed =
        { id, track, quality, life -> download(id, track, quality, life) }

    /** Deletes a saved file (tests substitute a fake; production never sets it). */
    @Volatile internal lateinit var fileDeleter: (FileHandle) -> DeleteOutcome

    /** The preferences (tests substitute an in-memory one; production never sets it). */
    @Volatile internal var testPrefs: SharedPreferences? = null

    /** Whether a persisted write grant on a SAF tree is held (tests substitute a fake; production never sets it). */
    @Volatile internal lateinit var treeGrantChecker: (String) -> Boolean

    /** Releases a SAF tree's persisted grant (tests substitute a fake; production never sets it). */
    @Volatile internal lateinit var grantReleaser: (String) -> Unit

    /** Whether a persisted read grant on a SAF tree is held (tests substitute a fake; production never sets it). */
    @Volatile internal lateinit var treeReadGrantChecker: (String) -> Boolean

    /**
     * A SAF document's row, null when the provider has none (tests substitute a fake; production never
     * sets it). May throw FileNotFoundException / IllegalArgumentException (unknown), SecurityException,
     * IOException (no answer).
     */
    @Volatile internal lateinit var treeDocQuerier: (FileHandle) -> DocInfo?

    /**
     * A MediaStore row's size (-1 when unknown), null when the row is gone (tests substitute a fake;
     * production never sets it). Throws for a location that is not this app's MediaStore row.
     */
    @Volatile internal lateinit var mediaRowQuerier: (FileHandle) -> Long?

    /** The app's own download folder (Android 7–9 target; tests substitute a temp dir; production never sets it). */
    @Volatile internal lateinit var appDownloadDir: () -> File?

    /**
     * Stops playback of a downloaded track (its download id) and lets go of its file and folder
     * reference before that file is deleted (tests substitute a fake; production never sets it).
     */
    @Volatile internal lateinit var stopOfflinePlayback: suspend (String) -> Unit

    /**
     * Runs offline-cache disk cleanup (sidecar deletes, the orphan sweep) off the caller's thread and
     * outside listLock (tests may substitute a synchronous one; production never sets it).
     */
    @Volatile internal var dispatchCacheCleanup: (() -> Unit) -> Unit = { block ->
        scope.launch(Dispatchers.IO) { runCatching { block() } }
    }

    init {
        restoreDefaultSeams()
    }

    /** The production seams: set at init and restored by [resetForTest] (the one place they are defined). */
    private fun restoreDefaultSeams() {
        sessionRetainer = { BridgeCoordinator.retainSession(it) }
        sessionReleaser = { BridgeCoordinator.releaseSession(it) }
        fileDeleter = { deleter.deleteHandle(it) }
        treeGrantChecker = { saveLocation.systemHasTreeWriteGrant(it) }
        grantReleaser = { saveLocation.releaseSystemGrant(it) }
        treeReadGrantChecker = { saveLocation.systemHasTreeReadGrant(it) }
        treeDocQuerier = { deleter.queryTreeDocument(Uri.parse(it.uriOrPath)) }
        mediaRowQuerier = { deleter.queryMediaRow(it) }
        appDownloadDir = { context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)?.let { File(it, SUBDIR) } }
        stopOfflinePlayback = { PlayerController.stopIfPlayingOffline(it) }
    }

    private fun deleteSidecars(ids: Collection<String>): Unit = offline.deleteSidecars(ids)

    private val context: Context get() = BridgeCoordinator.context
    private val prefs: SharedPreferences
        get() = testPrefs ?: context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- save location ([DownloadSaveLocation]) ----------------------------------------

    fun downloadDirLabel(): String = saveLocation.downloadDirLabel()

    fun isCustomDownloadDir(): Boolean = saveLocation.isCustomDownloadDir()

    suspend fun pickDownloadDir(): CallResult = saveLocation.pickDownloadDir()

    fun resetDownloadDir(): String = saveLocation.resetDownloadDir()

    internal fun releaseTreeRef(treeUri: String): Unit = saveLocation.releaseTreeRef(treeUri)

    // ---- the list ([DownloadLedger]) ---------------------------------------------------

    fun listDownloads(): List<DownloadItem> {
        ensureHydrated()
        return ledger.items.value
    }

    suspend fun watchDownloads(onItems: (List<DownloadItem>) -> Unit) {
        ensureHydrated()
        withContext(Dispatchers.Main) {
            ledger.items.collect { onItems(it) }
        }
    }

    /** Drops every finished entry (and its file handle and offline cache) from the list and the persisted history; saved files stay. */
    fun clearFinished() {
        ensureHydrated()
        val removed = ledger.clearFinished()
        deleteSidecars(removed)
    }

    private fun ensureHydrated(): Unit = ledger.ensureHydrated()

    /** Test seam: forgets finished entries, handles, in-flight deletes and hydration; restores the deleter and grant seams. */
    internal fun resetForTest() {
        ledger.resetForTest()
        testPrefs = null
        restoreDefaultSeams()
    }

    /** Test seam: active references held on a SAF tree's grant. */
    internal fun treeRefsForTest(treeUri: String): Int = saveLocation.treeRefs(treeUri)

    /** Test seam: whether a replaced tree's grant release waits for its references. */
    internal fun treeGrantPendingForTest(treeUri: String): Boolean = saveLocation.treeGrantPending(treeUri)

    /** Test seam: the native handle of a download, if any. */
    internal fun handleOf(downloadId: String): FileHandle? = ledger.handleOf(downloadId)

    // ---- deleting ([DownloadFileDeleter]) ----------------------------------------------

    suspend fun deleteDownload(downloadId: String, deleteFile: Boolean): CallResult =
        deleter.deleteDownload(downloadId, deleteFile)

    // ---- offline playback ([OfflineMediaResolver]) -------------------------------------

    fun offlineArtworkDir(): File = offline.offlineArtworkDir()

    fun offlineLyricsDir(): File = offline.offlineLyricsDir()

    suspend fun offlineLyrics(downloadId: String): String = offline.offlineLyrics(downloadId)

    /** A downloaded track ready for the player: a `content://` (MediaStore, SAF) or `file://` URI. */
    data class OfflineMedia(val uri: Uri, val mimeType: String?, val artworkPath: String, val treeUri: String?)

    /** A finished download's validated cover path, or "" (one file check, no SAF); never cold-loads the ledger on main. */
    fun offlineArtworkFor(downloadId: String): String =
        if (!ledger.isHydrated) "" else runCatching { ledger.items.value.firstOrNull { it.id == downloadId }?.artworkPath?.let(offline::validOfflineArtworkPath) }.getOrNull().orEmpty()

    fun resolvePlayableOffline(downloadId: String): OfflineMedia = offline.resolvePlayableOffline(downloadId)

    internal fun resolveOfflineTarget(downloadId: String): OfflineMediaResolver.OfflineTarget =
        offline.resolveOfflineTarget(downloadId)

    /** Holds job in [extraJobs] under pluginId until it completes. */
    private fun trackExtraJob(pluginId: String, job: Job) {
        synchronized(extraJobs) { extraJobs.getOrPut(pluginId) { HashSet() } += job }
        job.invokeOnCompletion {
            synchronized(extraJobs) {
                val set = extraJobs[pluginId] ?: return@synchronized
                set -= job
                if (set.isEmpty()) extraJobs -= pluginId
            }
        }
    }

    /** Test seam: detached offline-extras engine calls of pluginId still running. */
    internal fun extraJobsForTest(pluginId: String): Int = synchronized(extraJobs) { extraJobs[pluginId]?.size ?: 0 }

    /** Test seam: [boundedEngineCall] (production calls it only for offline covers / lyrics). */
    internal suspend fun <T : Any> boundedEngineCallForTest(pluginId: String, timeoutMs: Long, block: suspend () -> T?): T? =
        offline.boundedEngineCall(pluginId, timeoutMs, block)

    private class Task(val id: String, val pluginId: String) {
        val life = DownloadLifecycle()
        @Volatile var job: Job? = null
        @Volatile var canceller: (() -> Unit)? = null
    }

    fun cancel(downloadId: String) {
        val task = tasks[downloadId] ?: return
        when (task.life.requestCancel()) {
            DownloadLifecycle.CancelAction.NONE -> Unit
            DownloadLifecycle.CancelAction.DROPPED -> {
                tasks.remove(downloadId, task)
                task.job?.cancel()
                ledger.recordEnd(downloadId, null, null, cancelling = true)
            }
            DownloadLifecycle.CancelAction.INTERRUPT -> {
                task.job?.cancel()
                task.canceller?.let { runCatching { it() } }
            }
        }
    }

    /**
     * Cancels every queued or running download of pluginId (its HTTP call
     * interrupted) and waits for each to end, so the plugin's retained
     * sessions and virtual relays are released (a download already
     * publishing finishes first).
     */
    suspend fun cancelAndDrainPlugin(pluginId: String) {
        val mine = tasks.values.filter { it.pluginId == pluginId }
        for (t in mine) cancel(t.id)
        for (t in mine) t.job?.join()
        // A cover / lyrics call that outlived its download's wait still holds its own session of the
        // plugin: cancelled (a blocking engine call finishes first) and waited for, so its session ref
        // is released before a Clean Reset / sign-out / removal goes on.
        val extras = synchronized(extraJobs) { extraJobs[pluginId]?.toList().orEmpty() }
        for (j in extras) j.cancel()
        for (j in extras) j.join()
    }

    // ---- downloading ----------------------------------------------------------------

    suspend fun enqueue(track: QueueTrack, quality: String): CallResult {
        ensureHydrated()
        val pluginId = track.pluginId.trim()
        val trackId = track.trackId.trim()
        if (pluginId.isEmpty() || trackId.isEmpty()) {
            return BridgeCoordinator.failure("unsupported", "the track has no plugin or track id")
        }
        val effectiveQuality = quality.trim().ifEmpty {
            runCatching { PlayerController.currentState().quality }.getOrNull().orEmpty().trim()
        }
        val normalized = track.copy(pluginId = pluginId, trackId = trackId)
        val enqueued = ledger.enqueue(
            normalized,
            effectiveQuality,
            isCancelling = { tasks[it]?.life?.current == DownloadLifecycle.Phase.CANCELLING },
            // Under the ledger's listLock, with the entry's listing: the task created, tracked and started.
            start = { id ->
                val task = Task(id, pluginId)
                val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    runDownload(task, normalized, effectiveQuality)
                }
                task.job = job
                tasks[id] = task
                job.start()
            },
        )
        if (enqueued.existing) return CallResult(ok = true, code = "", message = "", data = enqueued.id)
        deleteSidecars(enqueued.evicted)
        return CallResult(ok = true, code = "", message = "", data = enqueued.id)
    }

    internal class Completed(
        val fileName: String,
        val savedPath: String,
        val bytes: Long,
        val total: Long,
        /** Where the file was committed (null only from test fakes). */
        val handle: FileHandle? = null,
        /** The cover cached for offline playback, or "". */
        val artworkPath: String = "",
    )

    private suspend fun runDownload(task: Task, track: QueueTrack, quality: String) {
        val id = task.id
        var done: Completed? = null
        var error: Throwable? = null
        try {
            permits.withPermit {
                currentCoroutineContext().ensureActive()
                if (!task.life.start()) throw CancellationException("cancelled before it started")
                ledger.update(id) { it.copy(status = DOWNLOADING) }
                done = downloadImpl(id, track, quality, task.life)
            }
        } catch (t: Throwable) {
            error = t
        }
        // Reached only after the partial file was published or deleted (and the folder reference dropped).
        val from = task.life.finish()
        tasks.remove(id, task)
        task.canceller = null
        if (from == null) return // a queued download already reported cancelled
        ledger.recordEnd(id, done, error, cancelling = from == DownloadLifecycle.Phase.CANCELLING)
    }

    private suspend fun download(id: String, track: QueueTrack, quality: String, life: DownloadLifecycle): Completed {
        val job = currentCoroutineContext()[Job]
        val target = saveLocation.acquireTarget()
        try {
            if (target is DownloadSaveLocation.Tree) target.verifyAccess()
            return downloadTo(target, id, track, quality, life, job)
        } finally {
            // After publish or abort: a replaced folder's grant may be released now.
            if (target is DownloadSaveLocation.Tree) releaseTreeRef(target.treeUri)
        }
    }

    private suspend fun downloadTo(
        target: DownloadSaveLocation.Target,
        id: String,
        track: QueueTrack,
        quality: String,
        life: DownloadLifecycle,
        job: Job?,
    ): Completed {
        BridgeCoordinator.ensureInitialized()
        val pluginId = track.pluginId
        BridgeCoordinator.retainSession(pluginId)
        var relayId: Long? = null
        var output: DownloadSaveLocation.Output? = null
        try {
            // Captured before stream(): a relay resolves only under the generation it registered with.
            val sessionGen = BridgeCoordinator.sessionGen(pluginId)
            val params = JSONObject().put("id", track.trackId).put("quality", quality).toString()
            val data = BridgeCoordinator.callBlocking(pluginId, "stream", params)
            val s = if (data == "null") JSONObject() else JSONObject(data)
            val raw = s.optString("url")
            if (raw.isBlank()) throw BridgeCoordinator.bridgeError(MyGoError.UNAVAILABLE, "stream() returned no URL")
            val relay = StreamRegistry.resolve(pluginId, sessionGen, raw)
            relayId = relay?.instanceId
            if (relay == null && StreamRegistry.loopbackPort(raw) != null) {
                throw BridgeCoordinator.bridgeError(
                    MyGoError.UNSUPPORTED,
                    "stream() returned a loopback URL that no virtual ffmpeg relay of this plugin registered",
                )
            }
            val url = relay?.spec?.url ?: raw
            val headers = StreamDataSources.mergeHeaders(
                BridgeCoordinator.headersMap(pluginId, url, "audio"),
                BridgeCoordinator.jsonToMap(s.optJSONObject("headers")),
                relay?.spec?.headers ?: emptyMap(),
            )
            val streamType = s.optString("type")
            if (StreamDataSources.adaptiveMimeType(
                    streamType, relay?.spec?.contentType.orEmpty(), url, relay?.spec?.finalUrl.orEmpty(),
                ) != null
            ) {
                throw adaptiveError()
            }
            currentCoroutineContext().ensureActive()

            val base = DownloadNaming.baseName(track.artist, track.title, track.trackId)
            var lastBytes = -1L
            var lastAt = 0L
            val result = downloadStreamToSink(
                client = HeadersStay.client,
                url = url,
                headers = headers,
                requestChunkBytes = relay?.spec?.requestChunkBytes ?: 0L,
                streamType = streamType,
                sinkOpener = { format, _ -> target.open(base, format, track).also { output = it }.stream },
                // A server that dropped Range mid-way: the prefix written so far is deleted, then rewritten from byte 0.
                discardSink = { output?.let { o -> output = null; o.abort() } },
                onProgress = { read, total ->
                    val now = System.nanoTime() / 1_000_000L
                    if (lastBytes < 0 || read - lastBytes >= PROGRESS_BYTES || now - lastAt >= PROGRESS_MS) {
                        lastBytes = read
                        lastAt = now
                        ledger.update(id) { it.copy(bytesRead = read, totalBytes = maxOf(total, 0L)) }
                    }
                },
                checkCancelled = { job?.ensureActive() },
                registerCanceller = { c ->
                    tasks[id]?.canceller = c
                    if (job?.isCancelled == true) c()
                },
            )
            currentCoroutineContext().ensureActive()
            val out = output ?: throw IOException("the download produced no file")
            // From here a cancel is refused; one that came first throws and the partial file is deleted.
            life.beginPublish()
            val committed = withContext(NonCancellable) { out.commit() }
            output = null
            // The stream is read: its relay goes now, not after the offline extras.
            relayId?.let { VirtualSpawnManager.releaseRelay(it) }
            relayId = null
            // Strictly best-effort (bounded, never throws): the cover and lyrics for offline playback,
            // while this download still holds the plugin's session.
            val artworkPath = offline.cacheOfflineExtras(id, pluginId, track, sessionGen)
            return Completed(
                committed.fileName,
                "${target.label}/${committed.fileName}",
                result.bytesRead,
                result.totalBytes,
                // What was written (every target: Media, Tree, AppDir), so a later delete can tell it is still that file.
                committed.handle.copy(sizeBytes = result.bytesRead, mimeType = result.format.mimeType),
                artworkPath,
            )
        } catch (t: Throwable) {
            output?.let { o -> withContext(NonCancellable) { runCatching { o.abort() } } }
            throw t
        } finally {
            relayId?.let { VirtualSpawnManager.releaseRelay(it) }
            BridgeCoordinator.releaseSession(pluginId)
        }
    }
}

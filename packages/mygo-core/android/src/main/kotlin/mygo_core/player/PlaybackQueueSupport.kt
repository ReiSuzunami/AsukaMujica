package mygo_core.player

import java.io.File
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mygo_core.runtime.BridgeCoordinator

/**
 * The queue's file (`mygo_queue_state.json`): written whole to a temp file
 * and renamed over the old one, so a crash mid-write leaves the previous
 * state, never half of one.
 */
class QueueStore(val file: File) {
    fun read(): String? = try {
        if (file.isFile) file.readText(Charsets.UTF_8) else null
    } catch (_: IOException) {
        null
    }

    fun write(json: String) {
        val dir = file.absoluteFile.parentFile ?: throw IOException("no directory for ${file.name}")
        dir.mkdirs()
        val tmp = File(dir, "${file.name}.tmp")
        java.io.FileOutputStream(tmp).use { out ->
            out.write(json.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            // (rename over an existing file works on Android's filesystems; a copy is the fallback.)
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    /** Strict atomic replacement only (pre-room preservation barrier): never overwrites in place on rename failure. */
    fun writeAtomicStrict(json: String) {
        val dir = file.absoluteFile.parentFile ?: throw IOException("no directory for ${file.name}")
        dir.mkdirs()
        val tmp = File(dir, "${file.name}.tmp")
        try {
            java.io.FileOutputStream(tmp).use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                throw IOException("atomic rename failed for ${file.name}")
            }
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
    }

    fun delete() {
        file.delete()
    }
}

/**
 * Writes the latest submitted state on [scope] (IO), at most once per
 * debounce window: a submission with a shorter delay (a queue change)
 * reschedules a pending longer one (a position update), never the reverse.
 *
 * One writer at a time drains the pending state: it takes the newest
 * snapshot under [lock], writes it, and looks again under the lock; it only
 * stops being the writer (`writing = false`) once nothing is pending, so a
 * submission that arrives while a write is in progress is always written
 * after it (never dropped because a write "was already running").
 */
class DebouncedWriter(
    private val scope: CoroutineScope,
    private val write: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = ReentrantLock()
    private val idle = lock.newCondition()
    private var pending: String? = null
    private var writing = false
    private var job: Job? = null
    /** The scheduled drain's token and due time (token 0: none scheduled). */
    private var scheduled = 0L
    private var nextToken = 0L
    private var dueAt = 0L

    fun submit(json: String, delayMs: Long) {
        lock.withLock {
            pending = json
            // The writer's drain loop picks it up after its current write.
            if (writing) return
            val due = now() + delayMs
            if (scheduled != 0L && dueAt <= due) return
            job?.cancel()
            val token = ++nextToken
            scheduled = token
            dueAt = due
            job = scope.launch {
                if (delayMs > 0) delay(delayMs)
                drain(token)
            }
        }
    }

    /** Writes the pending state now, if any; waits for a write in progress elsewhere. */
    fun flush() {
        lock.withLock {
            job?.cancel()
            job = null
            scheduled = 0L
        }
        drain(0L)
        lock.withLock {
            while (writing) idle.await()
        }
    }

    /**
     * The drain loop: becomes the writer (unless another one is), then writes
     * the newest pending state until none is left. token: the scheduled drain
     * this is (0: [flush]).
     */
    private fun drain(token: Long) {
        lock.withLock {
            if (token != 0L && scheduled == token) scheduled = 0L
            if (writing) return
            writing = true
        }
        try {
            while (true) {
                val json = lock.withLock {
                    val p = pending
                    if (p == null) {
                        writing = false
                        idle.signalAll()
                        return
                    }
                    pending = null
                    p
                }
                try {
                    write(json)
                } catch (e: Exception) {
                    // A failed write keeps the previous file; the next submission retries.
                    android.util.Log.w("MyGoQueueStore", "queue state not saved: ${e.javaClass.simpleName}")
                }
            }
        } catch (t: Throwable) {
            lock.withLock {
                writing = false
                idle.signalAll()
            }
            throw t
        }
    }
}

/**
 * Everything one track load uses, captured once when it starts: stream(),
 * its relay, the audio cache key and the cover all use this snapshot, and its
 * result is applied only while [loadGen] is still the service's and
 * [sessionGen] still the plugin's.
 */
data class LoadContext(
    val pluginId: String,
    val trackId: String,
    val itemId: String,
    val quality: String,
    val sessionGen: Long,
    val loadGen: Long,
) {
    /**
     * The only key its audio is cached under (never a URL, never a loopback
     * port): [AudioCache.pluginPrefix] (so a plugin's entries are evicted by
     * prefix, without its raw id) + SHA-256 of the length-prefixed
     * (pluginId, trackId, quality, sessionGen), so no opaque trackId (which may
     * carry a token) is stored in the cache index, and no two tuples collide.
     */
    val cacheKey: String get() = audioCacheKey(pluginId, trackId, quality, sessionGen)

    /** Whether a result of this load may still be applied. */
    fun isCurrent(currentLoadGen: Long, currentSessionGen: Long): Boolean =
        loadGen == currentLoadGen && sessionGen == currentSessionGen
}

/**
 * Media3's playback resumption vs. the user's pause (main thread only): a
 * media button with nothing loaded makes the session ask
 * onPlaybackResumption, which resolves the track asynchronously, and then
 * calls play() itself for EACH returned future. A pause the user made while
 * one or more overlapping resumptions resolved must win over ALL of those
 * post-resumption play() callbacks, without eating a subsequent explicit play().
 */
class ResumptionGate {
    private var inFlight = 0
    private var pausedDuring = false
    private var swallowCount = 0
    private var swallowEpoch = 0L

    /** onPlaybackResumption started resolving (may overlap with an active one). */
    fun begin() {
        inFlight += 1
        pausedDuring = false
        swallowCount = 0
    }

    /** The user paused (any controller, the app included). */
    fun onPause() {
        if (inFlight > 0) pausedDuring = true
    }

    /** The user played (the app, or a session play that was let through): the latest wish is to play. */
    fun onUserPlay() {
        pausedDuring = false
        swallowCount = 0
    }

    /**
     * One resumption future is about to be handed to Media3.
     * Returns a positive swallow epoch when Media3's post-resumption play()
     * must be swallowed (pass that epoch to [expire] after the window), or 0L.
     */
    fun finish(): Long {
        if (inFlight > 0) inFlight -= 1
        val swallow = pausedDuring
        if (inFlight == 0) pausedDuring = false
        if (!swallow) return 0L
        swallowCount += 1
        swallowEpoch += 1L
        return swallowEpoch
    }

    /** A session (controller) play(): false when it is one of the post-resumption plays a pause overrides. */
    fun allowSessionPlay(): Boolean {
        if (swallowCount <= 0) return true
        swallowCount -= 1
        return false
    }

    /** The window for Media3's post-resumption play() of [epoch] is over. */
    fun expire(epoch: Long = swallowEpoch) {
        if (epoch == swallowEpoch) swallowCount = 0
    }
}

/**
 * Resolves the new slice index when polling PlaybackRemote state:
 * - If [reportedTrackId] differs from [currentTrackId], searches forward from
 *   `currentIndex + 1` (wrapping around), matching the exact entry even when a
 *   trackId appears multiple times in the slice.
 * - If [reportedTrackId] equals [currentTrackId] AND the very next entry in
 *   [trackIds] is an adjacent duplicate (`A₁ -> A₂`), detects an end-to-start
 *   playback wrap (when not caused by a recent user seek) and advances by 1.
 * Returns -1 when the device is still on [currentIndex] or not in the slice.
 */
fun remoteAdvanceIndex(
    trackIds: List<String>,
    currentIndex: Int,
    currentTrackId: String,
    reportedTrackId: String,
    prevPosMs: Long,
    newPosMs: Long,
    durationMs: Long,
    recentlySeeked: Boolean,
): Int {
    if (reportedTrackId.isEmpty() || trackIds.isEmpty()) return -1
    if (reportedTrackId != currentTrackId) {
        val from = (currentIndex + 1).coerceIn(0, trackIds.size)
        for (i in from until trackIds.size) if (trackIds[i] == reportedTrackId) return i
        for (i in 0 until from) if (trackIds[i] == reportedTrackId) return i
        return -1
    }
    val nextIdx = currentIndex + 1
    if (nextIdx >= trackIds.size || trackIds[nextIdx] != reportedTrackId || recentlySeeked) return -1
    // Adjacent duplicate (A₁ -> A₂): detect end-of-track position wrap back to start.
    val nearEndThreshold = if (durationMs > 0L) {
        (durationMs - 10_000L).coerceAtLeast(durationMs / 2L).coerceAtLeast(3_000L)
    } else {
        15_000L
    }
    val wrapped = prevPosMs >= nearEndThreshold && newPosMs <= 5_000L && newPosMs + 3_000L < prevPosMs
    return if (wrapped) nextIdx else -1
}

/** See [LoadContext.cacheKey]. */
fun audioCacheKey(pluginId: String, trackId: String, quality: String, sessionGen: Long): String =
    AudioCache.pluginPrefix(pluginId) +
        BridgeCoordinator.sha256("${pluginId.length}:$pluginId|${trackId.length}:$trackId|${quality.length}:$quality|$sessionGen")

/**
 * Resolves the cold-start resume position from the structural queue file and
 * the lightweight position checkpoint: prefers [savedPosMs] only when it
 * matches the restored [queueItemId] and [queueVersion] (never a stale track).
 */
fun resolveHydratedPosition(
    queueItemId: String,
    queueVersion: Long,
    filePosMs: Long,
    savedItemId: String?,
    savedVersion: Long,
    savedPosMs: Long,
): Long {
    if (queueItemId.isNotEmpty() && savedItemId == queueItemId && savedVersion == queueVersion && savedPosMs >= 0L) {
        return savedPosMs
    }
    return filePosMs.coerceAtLeast(0L)
}

/**
 * Polling cadence for [PlaybackRemoteController]: 1 s while playing on screen,
 * 5 s in background (or paused on screen), 30 s when paused in background, and
 * auto-stops after [MAX_BG_PAUSED_MS] continuously paused in background.
 */
object RemotePollPolicy {
    const val FG_PLAYING_MS = 1_000L
    const val BG_PLAYING_MS = 5_000L
    const val FG_PAUSED_MS = 5_000L
    const val BG_PAUSED_MS = 30_000L
    const val MAX_BG_PAUSED_MS = 10L * 60_000L

    fun nextDelayMs(playing: Boolean, foreground: Boolean, bgPausedElapsedMs: Long): Long? = when {
        playing && foreground -> FG_PLAYING_MS
        playing -> BG_PLAYING_MS
        foreground -> FG_PAUSED_MS
        bgPausedElapsedMs >= MAX_BG_PAUSED_MS -> null
        else -> BG_PAUSED_MS
    }
}

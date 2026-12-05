package mygo_core.player

import android.content.Context
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mygo_core.runtime.BridgeCoordinator

private const val TAG = "MyGoPlayer"

/** Safety ceiling of the wake lock held while a track's stream() resolves. */
private const val RESOLVE_WAKE_LOCK_MS = 60_000L
private const val RESOLVE_WAKE_LOCK_TAG = "AsukaMujica:streamResolve"

/**
 * The engine session [MyGoMediaSessionService] holds for the playing plugin,
 * and the wake lock held while a track's stream() resolves.
 *
 * Engine session balance: [switchSession] and [releaseHeldSession] take
 * [sessionMutex] and act only while their load generation ([loadGen], the
 * loader's, @Volatile) is still the current one, so a superseded load never
 * releases (or retains over) the session the current track holds. Every way
 * playback ends (a stream() failure, a player error, stop, the queue's end,
 * destroy) goes through [releaseHeldSession].
 *
 * Sole owner of [retainedPlugin] (guarded by [sessionMutex], touched on IO),
 * [lastReleaseJob] and [resolveWakeLock] (main thread).
 */
internal class PlaybackSessionHolder(
    private val context: Context,
    private val loadGen: () -> Long,
) {
    /** The plugin whose engine session this service holds (hot updates wait for its release). Guarded by [sessionMutex]. */
    private var retainedPlugin: String? = null
    private val sessionMutex = Mutex()

    /** The last [releaseHeldSession] (stopPluginPlayback waits for one already under way). */
    var lastReleaseJob: Job? = null
        private set

    /** Held (bounded) while a track's stream() resolves, so a background auto-next is not frozen midway. */
    private var resolveWakeLock: PowerManager.WakeLock? = null

    fun acquireResolveWakeLock() {
        try {
            val lock = resolveWakeLock ?: (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, RESOLVE_WAKE_LOCK_TAG)
                ?.apply { setReferenceCounted(false) }
                ?.also { resolveWakeLock = it }
            // Not reference counted: each load re-arms the one lock (with its timeout).
            lock?.acquire(RESOLVE_WAKE_LOCK_MS)
        } catch (e: Exception) {
            Log.w(TAG, "stream() wake lock not acquired: ${e.javaClass.simpleName}")
        }
    }

    fun releaseResolveWakeLock() {
        try {
            resolveWakeLock?.takeIf { it.isHeld }?.release()
        } catch (e: Exception) {
            Log.d(TAG, "stream() wake lock not released: ${e.javaClass.simpleName}")
        }
    }

    /**
     * A track boundary is the safe point for a deferred hot update: the held
     * session is released (letting a staged update swap the VM) before the
     * next track's plugin is retained. A load superseded meanwhile touches
     * nothing: the current load (or stop) owns the held session.
     */
    suspend fun switchSession(pluginId: String, gen: Long) {
        withContext(NonCancellable + Dispatchers.IO) {
            BridgeCoordinator.ensureInitialized()
            sessionMutex.withLock {
                if (gen != loadGen()) return@withLock
                retainedPlugin?.let { BridgeCoordinator.releaseSession(it) }
                retainedPlugin = null
                BridgeCoordinator.retainSession(pluginId)
                retainedPlugin = pluginId
            }
        }
        currentCoroutineContext().ensureActive()
    }

    /**
     * The one way the held session is released (idempotent): only while no
     * newer load has started since it was asked for, which then owns it.
     */
    fun releaseHeldSession(): Job {
        val gen = loadGen()
        return PlayerController.background.launch {
            sessionMutex.withLock {
                if (gen != loadGen()) return@withLock
                retainedPlugin?.let { BridgeCoordinator.releaseSession(it) }
                retainedPlugin = null
            }
        }.also { lastReleaseJob = it }
    }
}

package mygo_core.auth

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import mygo_core.CallResult
import mygo_core.SignInSessionState
import org.json.JSONObject

/**
 * The native-owned sign-in session state machine, one session per plugin:
 *
 *     idle --start--> running <--> prompting --+--> succeeded
 *       ^                                     +--> failed
 *       +----------- clear -------------------+--> cancelled
 *
 * - single-flight per plugin: [start] answers code "busy" while the plugin's
 *   session is running / prompting;
 * - every transition is fenced by attemptId: a late result, prompt or window
 *   of an older attempt never touches a newer one;
 * - [cancel] first checks that attemptId is pluginId's (an attempt of
 *   another plugin, or an unknown one, is left alone: no tombstone, no window
 *   closed), then tombstones it, so a webSignIn that only reaches the host
 *   after the cancel (Go's cancelWebSignIn and webSignIn race) is answered
 *   "cancelled" without ever opening a window;
 * - each attempt has its own engine phase, moved atomically:
 *
 *       PRE_ENGINE --(just before signIn)--> IN_ENGINE --> DONE
 *            \--(cancel)--> CANCELLED      \--(cancel: cancelEngine)--> CANCELLED
 *
 *   [ensureEngine] runs in PRE_ENGINE; a cancel then (or while the previous
 *   attempt unwinds) means [signIn] is never called at all. A cancel once it
 *   is IN_ENGINE cancels it in the engine;
 * - the attempt is registered (with its runner) before its "running" state is
 *   visible, so a cancel racing a start never misses it;
 * - the attempt runs on [scope] (the process's, not a screen's), and a new
 *   attempt of a plugin waits until the previous attempt's engine call has
 *   returned (Go frees its own single-flight slot only then).
 *
 * The engine calls are injected ([ensureEngine], [signIn], [cancelEngine]) so
 * this is plain, JVM-testable Kotlin; AuthManager wires the real ones.
 */
class SignInSessions(
    private val scope: CoroutineScope,
    /**
     * Blocking: makes the engine usable (initialized, plugins discovered).
     * Null when it is, else the failure as an envelope {"ok":false,"code",...}.
     */
    private val ensureEngine: () -> String? = { null },
    /** Blocking engine sign-in: an envelope {"ok":true,"data":SignInResult} or {"ok":false,"code",...}. */
    private val signIn: (pluginId: String, attemptId: String) -> String,
    /** Engine-side cancel (blocking, any thread but a Go callback's). */
    private val cancelEngine: (pluginId: String, attemptId: String) -> Unit,
    /** Just before the engine call: the write-ahead mark of a possible identity change. */
    private val onBeforeSignIn: (pluginId: String) -> Unit = {},
    /**
     * The identity changed: once after a successful sign-in (whether or not Go
     * reported storageMutated: a plugin may hold its session in memory only),
     * and after a failed or cancelled one only when its storage was mutated.
     */
    private val onSignedIn: (pluginId: String) -> Unit = {},
    /** A failed or cancelled sign-in that changed nothing: the mark is cleared, nothing else. */
    private val onSignInUnchanged: (pluginId: String) -> Unit = {},
    /** Closes any live sign-in window of (pluginId, attemptId) (and fails its wait as cancelled). */
    private val closeWindows: (pluginId: String, attemptId: String) -> Unit = { _, _ -> },
    /**
     * Notifies when whether ANY plugin has an active (running/prompting)
     * sign-in changes, and on every new attempt (so a keep-alive that already
     * ended, e.g. on its timeout, starts again). Always called outside the
     * session lock (it may do binder IPC); calls from racing threads may
     * arrive out of order, so a receiver re-reads [hasAnyActive].
     */
    private val onActiveChanged: (hasActive: Boolean) -> Unit = {},
    private val sanitize: (String) -> String = { it },
    private val newAttemptId: () -> String = { UUID.randomUUID().toString() },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val IDLE = "idle"
        const val RUNNING = "running"
        const val PROMPTING = "prompting"
        const val SUCCEEDED = "succeeded"
        const val FAILED = "failed"
        const val CANCELLED = "cancelled"

        /** How long a cancelled attemptId keeps refusing late webSignIn / prompt callbacks. */
        const val TOMBSTONE_MS = 10L * 60L * 1000L

        fun isActive(status: String) = status == RUNNING || status == PROMPTING
        fun isTerminal(status: String) = status == SUCCEEDED || status == FAILED || status == CANCELLED

        fun idle(pluginId: String) = SignInSessionState(pluginId = pluginId, status = IDLE)
    }

    /** Where an attempt's engine call is (see the class comment). */
    enum class Phase { PRE_ENGINE, IN_ENGINE, CANCELLED, DONE }

    private class Attempt(val pluginId: String, val attemptId: String) {
        val phase = AtomicReference(Phase.PRE_ENGINE)
    }

    private val lock = Any()
    private val sessions = ConcurrentHashMap<String, MutableStateFlow<SignInSessionState>>()
    private val runners = ConcurrentHashMap<String, Job>()
    private val tombstones = ConcurrentHashMap<String, Long>()
    private var lastHasActive = false
    /** The [onActiveChanged] owed once [lock] is released (guarded by [lock]). */
    private var pendingActive: Boolean? = null

    /** Attempts whose runner hasn't finished, by attemptId. */
    private val attempts = ConcurrentHashMap<String, Attempt>()

    /** attemptId's engine phase (null once its runner finished, or for an unknown attempt). */
    fun phase(attemptId: String): Phase? = attempts[attemptId]?.phase?.get()

    private val broadcast = MutableSharedFlow<SignInSessionState>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Every transition of every plugin's session, as it happens. */
    val transitions: SharedFlow<SignInSessionState> get() = broadcast

    private fun flow(pluginId: String): MutableStateFlow<SignInSessionState> =
        sessions.computeIfAbsent(pluginId) { MutableStateFlow(idle(it)) }

    fun current(pluginId: String): SignInSessionState = sessions[pluginId]?.value ?: idle(pluginId)

    /** The sessions a new subscriber must see first (everything not idle). */
    fun nonIdle(): List<SignInSessionState> =
        sessions.values.map { it.value }.filter { it.status != IDLE }.sortedBy { it.pluginId }

    /** Whether any plugin currently has an active (running/prompting) sign-in session. */
    fun hasAnyActive(): Boolean = synchronized(lock) {
        sessions.values.any { isActive(it.value.status) }
    }

    /**
     * Sets pluginId's state (under [lock]) and broadcasts it; a change of
     * whether any session is active is owed to [onActiveChanged], which
     * [locked] delivers once the lock is released.
     */
    private fun set(state: SignInSessionState, notifyActive: Boolean = false) {
        flow(state.pluginId).value = state
        broadcast.tryEmit(state)
        val nowActive = sessions.values.any { isActive(it.value.status) }
        if (nowActive != lastHasActive || notifyActive) {
            lastHasActive = nowActive
            pendingActive = nowActive
        }
    }

    /**
     * Runs block under [lock], then (outside it, so no binder IPC ever runs
     * under the session lock) delivers the [onActiveChanged] it left owed.
     * block must not return non-locally (that would skip the delivery).
     */
    private fun <T> locked(block: () -> T): T {
        val result: T
        val owed: Boolean?
        synchronized(lock) {
            result = block()
            owed = pendingActive
            pendingActive = null
        }
        if (owed != null) {
            try {
                onActiveChanged(owed)
            } catch (_: Throwable) {
            }
        }
        return result
    }

    /** Applies change only while attemptId is still pluginId's attempt and the session is active. */
    private fun updateActive(pluginId: String, attemptId: String, change: (SignInSessionState) -> SignInSessionState): Boolean =
        locked {
            val cur = current(pluginId)
            if (attemptId.isEmpty() || cur.attemptId != attemptId || !isActive(cur.status)) {
                false
            } else {
                set(change(cur))
                true
            }
        }

    // ---- tombstones -------------------------------------------------------------

    fun isTombstoned(attemptId: String): Boolean {
        if (attemptId.isEmpty()) return false
        val until = tombstones[attemptId] ?: return false
        if (until < clock()) {
            tombstones.remove(attemptId, until)
            return false
        }
        return true
    }

    private fun tombstone(attemptId: String) {
        if (attemptId.isEmpty()) return
        val now = clock()
        tombstones.entries.removeIf { it.value < now }
        tombstones[attemptId] = now + TOMBSTONE_MS
    }

    // ---- start ---------------------------------------------------------------------

    /** Starts an attempt; data = its attemptId, or code "busy" while one is active. */
    fun start(pluginId: String): CallResult {
        if (pluginId.isBlank()) return CallResult(ok = false, code = "notFound", message = "no plugin id", data = "")
        // (attemptId, its runner), or (the active attemptId, null) while busy.
        val (attemptId, job) = locked {
            val cur = current(pluginId)
            if (isActive(cur.status)) return@locked cur.attemptId to null
            val attemptId = newAttemptId()
            val attempt = Attempt(pluginId, attemptId)
            val previous = runners[pluginId]
            val job = scope.launch(start = CoroutineStart.LAZY) { run(attempt, previous) }
            // Registered (attempt and runner) before "running" is visible to anyone.
            attempts[attemptId] = attempt
            runners[pluginId] = job
            job.invokeOnCompletion {
                runners.remove(pluginId, job)
                attempts.remove(attemptId, attempt)
            }
            set(SignInSessionState(pluginId = pluginId, attemptId = attemptId, status = RUNNING), notifyActive = true)
            attemptId to job
        }
        if (job == null) {
            return CallResult(ok = false, code = "busy", message = "a sign-in is already in progress", data = attemptId)
        }
        job.start()
        return CallResult(ok = true, code = "", message = "", data = attemptId)
    }

    private suspend fun run(attempt: Attempt, previous: Job?) {
        val pluginId = attempt.pluginId
        val attemptId = attempt.attemptId
        try {
            // The previous attempt's engine call must have returned: Go frees its
            // single-flight slot only after the attempt's teardown.
            previous?.join()
            if (attempt.phase.get() == Phase.CANCELLED || isTombstoned(attemptId)) {
                finishCancelled(pluginId, attemptId)
                return
            }
            val engineFailure = try {
                ensureEngine()
            } catch (t: Throwable) {
                JSONObject().put("ok", false).put("code", "internalError")
                    .put("error", t.message ?: t.javaClass.simpleName).toString()
            }
            if (engineFailure != null) {
                if (attempt.phase.compareAndSet(Phase.PRE_ENGINE, Phase.DONE)) {
                    complete(pluginId, attemptId, engineFailure)
                } else {
                    finishCancelled(pluginId, attemptId)
                }
                return
            }
            // The one transition into the engine: a cancel that came first wins.
            if (isTombstoned(attemptId) || !attempt.phase.compareAndSet(Phase.PRE_ENGINE, Phase.IN_ENGINE)) {
                attempt.phase.compareAndSet(Phase.PRE_ENGINE, Phase.CANCELLED)
                finishCancelled(pluginId, attemptId)
                return
            }
            val markFailure = try {
                onBeforeSignIn(pluginId)
                null
            } catch (t: Throwable) {
                // The write-ahead mark wasn't persisted: the engine is never called.
                JSONObject().put("ok", false).put("code", "internalError")
                    .put("error", t.message ?: t.javaClass.simpleName).toString()
            }
            if (markFailure != null) {
                attempt.phase.compareAndSet(Phase.IN_ENGINE, Phase.DONE)
                complete(pluginId, attemptId, markFailure)
                return
            }
            val envelope = try {
                signIn(pluginId, attemptId)
            } catch (t: Throwable) {
                JSONObject().put("ok", false).put("code", "internalError")
                    .put("error", t.message ?: t.javaClass.simpleName).toString()
            }
            attempt.phase.compareAndSet(Phase.IN_ENGINE, Phase.DONE)
            // A tap on Sign In then Cancel changes nothing: no new generation, no purge.
            if (identityChanged(envelope)) onSignedIn(pluginId) else onSignInUnchanged(pluginId)
            complete(pluginId, attemptId, envelope)
        } finally {
            attempt.phase.compareAndSet(Phase.PRE_ENGINE, Phase.DONE)
        }
    }

    /** The engine's answer for attemptId, as the session's terminal state. */
    internal fun complete(pluginId: String, attemptId: String, envelope: String) {
        val obj = try {
            JSONObject(envelope)
        } catch (_: Exception) {
            JSONObject().put("ok", false).put("code", "internalError").put("error", "malformed engine response")
        }
        // Reported on failed and cancelled attempts too, so the app refreshes what the plugin wrote.
        val mutated = storageMutatedOf(obj) == true
        if (isTombstoned(attemptId)) {
            finishCancelled(pluginId, attemptId, storageMutated = mutated)
            return
        }
        if (obj.optBoolean("ok")) {
            val account = obj.optJSONObject("data")?.optJSONObject("account")?.toString().orEmpty()
            updateActive(pluginId, attemptId) {
                it.copy(status = SUCCEEDED, qr = "", text = "", hasWebWindow = false, accountJson = account, storageMutated = mutated)
            }
            return
        }
        val code = obj.optString("code").ifEmpty { "internalError" }.let { if (it == "error") "internalError" else it }
        if (code == "cancelled") {
            finishCancelled(pluginId, attemptId, storageMutated = mutated)
            return
        }
        val message = sanitize(obj.optString("error").ifEmpty { "sign-in failed" })
        val updated = updateActive(pluginId, attemptId) {
            it.copy(
                status = FAILED, qr = "", text = "", hasWebWindow = false, errorCode = code, errorMessage = message,
                storageMutated = it.storageMutated || mutated,
            )
        }
        if (!updated && mutated && attemptId.isNotEmpty()) {
            broadcast.tryEmit(idle(pluginId).copy(attemptId = attemptId, storageMutated = true))
        }
    }

    private fun storageMutatedOf(obj: JSONObject): Boolean? =
        (obj.optJSONObject("data")?.takeIf { it.has("storageMutated") } ?: obj.takeIf { it.has("storageMutated") })
            ?.optBoolean("storageMutated")

    /** Whether the engine's answer changed the plugin's identity: success, or storage mutated anyway. */
    internal fun identityChanged(envelope: String): Boolean {
        val obj = try {
            JSONObject(envelope)
        } catch (_: Exception) {
            return false
        }
        return obj.optBoolean("ok") || storageMutatedOf(obj) == true
    }

    /**
     * attemptId's session as cancelled. storageMutated (the engine wrote the
     * plugin's storage anyway) also reaches a session cancel() already ended,
     * and if the dismissed sheet already cleared native state to idle, emits a
     * non-reviving idle invalidation event so the UI refreshes its caches.
     */
    private fun finishCancelled(pluginId: String, attemptId: String, storageMutated: Boolean = false) {
        val ended = updateActive(pluginId, attemptId) {
            it.copy(
                status = CANCELLED, qr = "", text = "", hasWebWindow = false, errorCode = "cancelled", errorMessage = "",
                storageMutated = it.storageMutated || storageMutated,
            )
        }
        if (ended || !storageMutated) return
        var emitted = false
        locked {
            val cur = current(pluginId)
            if (attemptId.isNotEmpty() && cur.attemptId == attemptId && cur.status == CANCELLED && !cur.storageMutated) {
                set(cur.copy(storageMutated = true))
                emitted = true
            }
        }
        if (!emitted && attemptId.isNotEmpty()) {
            broadcast.tryEmit(idle(pluginId).copy(attemptId = attemptId, storageMutated = true))
        }
    }

    // ---- cancel ------------------------------------------------------------------------

    /**
     * Cancels pluginId's attempt (attemptId, or the active one when empty).
     * Ownership first: an attempt that isn't pluginId's (another plugin's, an
     * unknown or finished one) is left untouched (false). Then: tombstone it,
     * close its window, mark the session cancelled at once, and move its
     * engine phase to CANCELLED: before the engine call (PRE_ENGINE) the call
     * never happens; during it (IN_ENGINE) it is cancelled in the engine
     * (blocking; call it off Go threads). Whether attemptId was the plugin's
     * live attempt.
     */
    fun cancel(pluginId: String, attemptId: String): Boolean {
        val attempt: Attempt
        val wasLive: Boolean
        synchronized(lock) {
            val cur = current(pluginId)
            val target = attemptId.ifEmpty { cur.takeIf { isActive(it.status) }?.attemptId.orEmpty() }
            if (target.isEmpty()) return false
            attempt = attempts[target]?.takeIf { it.pluginId == pluginId } ?: return false
            wasLive = cur.attemptId == target && isActive(cur.status)
            tombstone(target)
        }
        val target = attempt.attemptId
        val before = attempt.phase.getAndUpdate { p ->
            if (p == Phase.PRE_ENGINE || p == Phase.IN_ENGINE) Phase.CANCELLED else p
        }
        closeWindows(pluginId, target)
        finishCancelled(pluginId, target)
        if (before == Phase.IN_ENGINE) {
            try {
                cancelEngine(pluginId, target)
            } catch (_: Throwable) {
                // The engine's own attempt ends with ErrCancelled (or already ended).
            }
        }
        return wasLive
    }

    /**
     * Go's cancelWebSignIn (its own cancel, which may arrive before the
     * webSignIn it targets): tombstone the attempt and close its window.
     * Never blocks and never calls the engine.
     */
    fun onEngineCancelledWeb(pluginId: String, attemptId: String) {
        if (attemptId.isEmpty()) return
        tombstone(attemptId)
        closeWindows(pluginId, attemptId)
        updateActive(pluginId, attemptId) { it.copy(hasWebWindow = false) }
    }

    // ---- prompts and windows ---------------------------------------------------------------

    /** host.signInPrompt of attemptId: the session prompts (qr / text), replayed to late subscribers. */
    fun prompt(pluginId: String, attemptId: String, qr: String, text: String): Boolean {
        if (attemptId.isEmpty() || isTombstoned(attemptId)) return false
        return updateActive(pluginId, attemptId) { it.copy(status = PROMPTING, qr = qr, text = text) }
    }

    /** A sign-in window of attemptId opened (true) or closed (false). */
    fun windowChanged(pluginId: String, attemptId: String, open: Boolean) {
        if (open) {
            updateActive(pluginId, attemptId) { it.copy(hasWebWindow = true) }
            return
        }
        locked {
            val cur = current(pluginId)
            if (attemptId.isNotEmpty() && cur.attemptId == attemptId && cur.hasWebWindow) set(cur.copy(hasWebWindow = false))
        }
    }

    // ---- clear ---------------------------------------------------------------------------------

    /** A handled terminal state back to idle (an active session is left alone). */
    fun clear(pluginId: String) {
        locked {
            val cur = sessions[pluginId]?.value
            if (cur != null && isTerminal(cur.status)) set(idle(pluginId))
        }
    }
}

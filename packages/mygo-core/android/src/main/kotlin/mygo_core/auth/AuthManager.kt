package mygo_core.auth

import android.app.Activity
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import androidx.webkit.WebViewFeature
import dev.asuka.AsukaModules
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mygo_core.CallResult
import mygo_core.SignInSessionState
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.NativeBridge
import org.json.JSONArray
import org.json.JSONObject

/**
 * Sign-in, owned natively: the per-plugin session state machine
 * ([SignInSessions]: startSignIn / cancelSignIn / prompts, replayed to any UI
 * that subscribes later), and the host callbacks Go makes for it
 * (host.openURL / host.webSignIn / host.signInPrompt / cancelWebSignIn, on
 * Go's threads; only webSignIn blocks, and only its own plugin call).
 *
 * Each sign-in window ([WebSignInActivity]) is its own document task
 * (FLAG_ACTIVITY_NEW_TASK | NEW_DOCUMENT | MULTIPLE_TASK, its data URI naming
 * its request): two sign-ins never share a task, leaving one to read an SMS
 * code and coming back through the launcher brings AsukaActivity (singleTask)
 * forward without destroying it, and [resumeWebSignIn] brings exactly the
 * window of the plugin's current attempt back (its task by id, else its own
 * request's document intent).
 */
object AuthManager {
    private const val TAG = "MyGoAuth"

    /** WebSignInActivity's own deadline is 5 minutes; this one only guards a lost Activity. */
    private const val SIGN_IN_GUARD_MS = 6L * 60L * 1000L

    internal const val EXTRA_REQUEST_ID = "mygo.signin.request"
    private const val AUTH_COMPLETE_PREFIX = "mygo-music://auth-complete"

    /** A webSignIn's end by the user (closing the window) or by a cancel: Go's ErrCancelled. */
    class SignInCancelled : RuntimeException("sign-in cancelled")

    internal data class Request(
        val pluginId: String,
        val attemptId: String,
        val name: String,
        val url: String,
        val cookiesOf: String,
        val until: List<String>,
        val userAgent: String,
        val result: CompletableDeferred<Result<String>> = CompletableDeferred(),
    )

    private val pending = ConcurrentHashMap<String, Request>()

    /** Live sign-in windows by request id: whose attempt, which Activity, in which task. */
    private class Window(
        val pluginId: String,
        val attemptId: String,
        val activity: WeakReference<WebSignInActivity>,
        val taskId: Int,
    )
    private val windows = ConcurrentHashMap<String, Window>()
    /** Guards [windows] and cancellation of [Request.result] so an opening window never misses a cancel. */
    private val windowLock = Any()

    private val main = Handler(Looper.getMainLooper())

    private val context: Context get() = BridgeCoordinator.context

    /** The process's: an attempt outlives any sheet or screen that started it. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal val sessions = SignInSessions(
        scope = scope,
        ensureEngine = ::ensureEngine,
        signIn = { pluginId, attemptId -> NativeBridge.signIn(pluginId, attemptId) },
        cancelEngine = { pluginId, attemptId -> NativeBridge.cancelSignIn(pluginId, attemptId) },
        onBeforeSignIn = BridgeCoordinator::markIdentityDirty,
        onSignedIn = { BridgeCoordinator.commitIdentityChange(it) },
        onSignInUnchanged = BridgeCoordinator::clearIdentityDirty,
        closeWindows = ::closeWindows,
        onActiveChanged = { active -> SignInKeepAliveService.sync(context, active) },
        sanitize = BridgeCoordinator::sanitizeMessage,
    )

    /** The engine ready for a sign-in (null), else why not as an envelope. Blocking; the attempt's IO thread. */
    private fun ensureEngine(): String? = try {
        runBlocking { BridgeCoordinator.ensureInitialized() }
        null
    } catch (t: Throwable) {
        JSONObject().put("ok", false).put("code", BridgeCoordinator.codeOf(t))
            .put("error", BridgeCoordinator.describeSanitized(t)).toString()
    }

    // ---- MyGoHost sign-in sessions -------------------------------------------------

    internal fun hasActiveSignIn(): Boolean = sessions.hasAnyActive()

    fun startSignIn(pluginId: String): CallResult = sessions.start(pluginId)

    suspend fun cancelSignIn(pluginId: String, attemptId: String): Boolean =
        withContext(Dispatchers.IO) { sessions.cancel(pluginId, attemptId) }

    fun currentSignInState(pluginId: String): SignInSessionState = sessions.current(pluginId)

    fun clearSignInState(pluginId: String) = sessions.clear(pluginId)

    /**
     * Every non-idle session first, then each transition, all on the main
     * thread, until the caller is cancelled. Transitions are collected from
     * before the replay is read, so none falls between the two; one that the
     * replay (or a later transition) already superseded is skipped, so a
     * subscriber's last state of each plugin is always the current one.
     */
    suspend fun watchSignInSessions(onState: (SignInSessionState) -> Unit) {
        withContext(Dispatchers.Main) {
            coroutineScope {
                val live = Channel<SignInSessionState>(Channel.UNLIMITED)
                val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                    sessions.transitions.collect { live.send(it) }
                }
                try {
                    val last = HashMap<String, SignInSessionState>()
                    fun deliver(s: SignInSessionState) {
                        if (last[s.pluginId] == s) return
                        last[s.pluginId] = s
                        onState(s)
                    }
                    for (s in sessions.nonIdle()) deliver(s)
                    for (s in live) {
                        if (s != sessions.current(s.pluginId)) continue
                        deliver(s)
                    }
                } finally {
                    collector.cancel()
                }
            }
        }
    }

    // ---- host.openURL ---------------------------------------------------------

    /** Opens an http(s) URL in a Custom Tab (or any browser). Returns a host envelope. */
    fun openURL(url: String): String {
        val uri = url.trim().toUri()
        val scheme = uri.scheme?.lowercase()
        if ((scheme != "http" && scheme != "https") || uri.host.isNullOrEmpty()) {
            return NativeBridge.errorJson("openURL only opens http(s) URLs")
        }
        return try {
            onMainBlocking {
                val activity = currentActivity()
                val launcher: Context = activity ?: context
                val tab = CustomTabsIntent.Builder().setShowTitle(true).build()
                if (activity == null) tab.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    tab.launchUrl(launcher, uri)
                } catch (e: ActivityNotFoundException) {
                    val view = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
                    if (activity == null) view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    launcher.startActivity(view)
                }
            }
            """{"ok":true}"""
        } catch (t: Throwable) {
            Log.w(TAG, "openURL failed: ${t.javaClass.simpleName}")
            NativeBridge.errorJson("no app can open $scheme URLs")
        }
    }

    // ---- host.webSignIn -------------------------------------------------------

    fun supportsIsolatedWebSignIn(): Boolean = try {
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    } catch (t: Throwable) {
        // No (or a broken) WebView provider.
        false
    }

    /**
     * Opens WebSignInActivity (its own task) on an isolated, throwaway WebView
     * profile and blocks until the `until` cookies of `cookiesOf` are set;
     * returns {"ok":true,"cookie":"<Cookie header>"}. A closed window, or a
     * cancel of its attempt (even one that arrived before this call), answers
     * {"ok":false,"cancelled":true,...}. Without MULTI_PROFILE it fails: it
     * never falls back to (or clears) the app's default CookieManager.
     */
    fun webSignIn(payload: JSONObject): String {
        val attemptId = payload.optString("attemptId")
        val pluginId = payload.optString("pluginId").ifEmpty { payload.optString("plugin") }
        if (sessions.isTombstoned(attemptId)) return NativeBridge.cancelledJson()
        if (!supportsIsolatedWebSignIn()) {
            return NativeBridge.errorJson(
                "Isolated WebView profiles (MULTI_PROFILE) are not supported by this Android WebView version",
            )
        }
        val url = payload.optString("url")
        val scheme = url.toUri().scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return NativeBridge.errorJson("webSignIn needs an http(s) URL")
        val until = validUntil(payload.optJSONArray("until").rawStrings())
            ?: return NativeBridge.errorJson("webSignIn needs the non-empty names of the cookies that say it's done, as until")

        val req = Request(
            pluginId = pluginId,
            attemptId = attemptId,
            name = payload.optString("name"),
            url = url,
            cookiesOf = payload.optString("cookiesOf").ifEmpty { url },
            until = until,
            userAgent = payload.optString("userAgent"),
        )
        val id = UUID.randomUUID().toString()
        pending[id] = req
        // (The engine itself retains the plugin's session around signIn, so a
        // hot update never swaps its VM out from under this wait.)
        try {
            // A cancel between the first check and the registration: closeWindows
            // completed nothing yet, so look again now that it would.
            if (sessions.isTombstoned(attemptId)) return NativeBridge.cancelledJson()
            onMainBlocking {
                // Its own new document task, never another sign-in's.
                val intent = windowIntent(id).addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                (currentActivity() ?: context).startActivity(intent)
            }
            val result = runBlocking { withTimeout(SIGN_IN_GUARD_MS) { req.result.await() } }
            return result.fold(
                onSuccess = { JSONObject().put("ok", true).put("cookie", it).toString() },
                onFailure = {
                    if (it is SignInCancelled) NativeBridge.cancelledJson()
                    else NativeBridge.errorJson(BridgeCoordinator.sanitizeMessage(it.message ?: "sign-in failed"))
                },
            )
        } catch (e: TimeoutCancellationException) {
            return NativeBridge.errorJson("sign-in timed out")
        } catch (t: Throwable) {
            Log.w(TAG, "webSignIn failed: ${t.javaClass.simpleName}")
            return NativeBridge.errorJson("sign-in failed")
        } finally {
            pending.remove(id)
        }
    }

    internal fun request(id: String?): Request? = id?.let { pending[it] }

    internal fun complete(id: String?, result: Result<String>) {
        id?.let { pending[it] }?.result?.complete(result)
    }

    /**
     * The intent of request id's window: a document task named by its data URI,
     * so (without FLAG_ACTIVITY_MULTIPLE_TASK) starting it again brings that
     * very task forward (onNewIntent) instead of opening another window.
     */
    private fun windowIntent(id: String): Intent =
        Intent(context, WebSignInActivity::class.java)
            .setData("mygo-signin://request/$id".toUri())
            .putExtra(EXTRA_REQUEST_ID, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT)

    /**
     * WebSignInActivity's: registers its window atomically against [closeWindows].
     * Returns false when the request was already completed/cancelled, in which case
     * the Activity must finish immediately without creating a WebView.
     */
    internal fun windowOpened(id: String, req: Request, activity: WebSignInActivity): Boolean {
        synchronized(windowLock) {
            if (req.result.isCompleted) return false
            windows[id] = Window(req.pluginId, req.attemptId, WeakReference(activity), activity.taskId)
        }
        sessions.windowChanged(req.pluginId, req.attemptId, open = true)
        return true
    }

    /** WebSignInActivity's: its window is gone. */
    internal fun windowClosed(id: String) {
        val w = synchronized(windowLock) { windows.remove(id) } ?: return
        sessions.windowChanged(w.pluginId, w.attemptId, open = false)
    }

    /**
     * Ends every webSignIn of (pluginId, attemptId) as cancelled: their waits
     * complete at once, and their windows finish (on the main thread). Any thread.
     */
    private fun closeWindows(pluginId: String, attemptId: String) {
        if (attemptId.isEmpty()) return
        val toClose = ArrayList<WebSignInActivity>()
        synchronized(windowLock) {
            for (req in pending.values) {
                if ((pluginId.isEmpty() || req.pluginId == pluginId) && req.attemptId == attemptId) {
                    req.result.complete(Result.failure(SignInCancelled()))
                }
            }
            for (w in windows.values) {
                if ((pluginId.isEmpty() || w.pluginId == pluginId) && w.attemptId == attemptId) {
                    w.activity.get()?.let { toClose.add(it) }
                }
            }
        }
        for (activity in toClose) {
            main.post {
                if (!activity.isFinishing) activity.cancelFromHost()
            }
        }
    }

    /** Go's cancelWebSignIn (any order relative to webSignIn); never blocks. */
    fun onCancelWebSignIn(pluginId: String, attemptId: String) = sessions.onEngineCancelledWeb(pluginId, attemptId)

    /**
     * Brings the sign-in window of pluginId's current attempt (exactly that
     * window's task) back to the front; false when it has none. Main thread or
     * not: the switch is posted. By task id first
     * (ActivityManager.moveTaskToFront), else by its own request's document
     * intent, which the system matches to that task.
     */
    fun resumeWebSignIn(pluginId: String): Boolean {
        val attemptId = sessions.current(pluginId).takeIf { SignInSessions.isActive(it.status) }?.attemptId
            ?: return false
        val entry = windows.entries.firstOrNull { (_, w) ->
            w.pluginId == pluginId && w.attemptId == attemptId &&
                w.activity.get()?.let { !it.isFinishing && !it.isDestroyed } == true
        } ?: return false
        val id = entry.key
        val taskId = entry.value.taskId
        main.post {
            if (moveTaskToFront(taskId)) return@post
            try {
                (currentActivity() ?: context).startActivity(windowIntent(id))
            } catch (t: Throwable) {
                Log.w(TAG, "resuming the sign-in window failed: ${t.javaClass.simpleName}")
            }
        }
        return true
    }

    private fun moveTaskToFront(taskId: Int): Boolean {
        if (taskId < 0) return false
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            val appTask = am.appTasks.firstOrNull { task ->
                val info = task.taskInfo
                @Suppress("DEPRECATION")
                val id = if (Build.VERSION.SDK_INT >= 29) info.taskId else info.id
                id == taskId
            } ?: return false
            appTask.moveToFront()
            true
        } catch (t: Throwable) {
            // No such task any more, or not allowed from here: the document intent instead.
            Log.d(TAG, "moveTaskToFront($taskId) failed: ${t.javaClass.simpleName}")
            false
        }
    }

    // ---- host.signInPrompt ------------------------------------------------------

    /** A prompt (QR / text) of attemptId; a stale or cancelled attempt's is dropped. Never blocks. */
    fun signInPrompt(pluginId: String, attemptId: String, qr: String, text: String): String {
        sessions.prompt(pluginId, attemptId, qr, text)
        return """{"ok":true}"""
    }

    // ---- deep links ----------------------------------------------------------------

    private val authCompleteWatcherInstalled = AtomicBoolean(false)

    /**
     * Consumes mygo-music://auth-complete (an identity provider's return to
     * the app) natively: opening it already brought AsukaActivity forward, and
     * the sign-in itself completes through its cookies / polling, so the app's
     * router never sees it. Every other URL (install-plugin links...) passes.
     * Installed as early as possible (MyGoHost's creation, BridgeCoordinator's
     * init), so a cold start's link is already watched; idempotent.
     */
    fun installAuthCompleteWatcher() {
        if (!authCompleteWatcherInstalled.compareAndSet(false, true)) return
        try {
            AsukaModules.watchURLs { url -> isAuthComplete(url) }
        } catch (t: Throwable) {
            authCompleteWatcherInstalled.set(false)
            Log.w(TAG, "watching auth-complete links failed: ${t.javaClass.simpleName}")
        }
    }

    fun isAuthComplete(url: String): Boolean {
        val u = url.trim()
        if (!u.startsWith(AUTH_COMPLETE_PREFIX, ignoreCase = true)) return false
        val rest = u.substring(AUTH_COMPLETE_PREFIX.length)
        return rest.isEmpty() || rest[0] == '/' || rest[0] == '?' || rest[0] == '#'
    }

    // ---- helpers ------------------------------------------------------------------

    private fun currentActivity(): Activity? = try {
        AsukaModules.activity?.takeUnless { it.isFinishing || it.isDestroyed }
    } catch (_: Throwable) {
        null
    }

    /** Runs block on the main thread and waits (rethrowing its failure). */
    private fun <T> onMainBlocking(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val task = FutureTask(block)
        main.post(task)
        return try {
            task.get(10, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
    }

    private fun JSONArray?.rawStrings(): List<String> {
        if (this == null) return emptyList()
        return List(length()) { optString(it) }
    }

    /**
     * The trimmed `until` cookie names, or null when there are none or any is
     * blank: sign-in only ever completes on named cookies (as the engine
     * itself requires), never on "whatever cookies are set".
     */
    fun validUntil(names: List<String>): List<String>? {
        if (names.isEmpty()) return null
        val out = names.map { it.trim() }
        if (out.any { it.isEmpty() }) return null
        return out
    }

    /**
     * Whether the sign-in window may navigate its main frame to scheme: https
     * always (cross-origin identity providers included); http only when the
     * sign-in itself started on http (a self-hosted server), never as a
     * downgrade from https; nothing else (intent:, market:, custom schemes).
     */
    fun mainFrameAllowed(startedOnHttps: Boolean, scheme: String?): Boolean = when (scheme?.lowercase()) {
        "https" -> true
        "http" -> !startedOnHttps
        else -> false
    }

    /** Sub-resources and frames: http(s) only (WebView itself blocks mixed content). */
    fun subFrameAllowed(scheme: String?): Boolean = scheme?.lowercase().let { it == "http" || it == "https" }
}

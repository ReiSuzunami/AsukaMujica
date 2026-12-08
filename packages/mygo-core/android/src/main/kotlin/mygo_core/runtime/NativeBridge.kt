package mygo_core.runtime

import android.util.Log
import mygo_core.auth.AuthManager
import org.json.JSONObject

/**
 * The JNI surface of libmygojni.so (which dlopens libmygoplugin.so).
 *
 * Every native takes and returns standard UTF-8 as ByteArray (never jstring:
 * JNI's modified UTF-8 mangles supplementary characters such as emoji), and
 * every engine answer is a Go envelope: {"ok":true,"data":...} or
 * {"ok":false,"code":"...","error":"..."}.
 *
 * Natives are bound with RegisterNatives in JNI_OnLoad; consumer-rules.pro
 * keeps this class's name, its natives and both callback entry points.
 */
object NativeBridge {
    private const val TAG = "MyGoNativeBridge"

    /** Null when libmygojni.so loaded; else why it didn't (an envelope). */
    private val loadError: String? = try {
        System.loadLibrary("mygojni")
        null
    } catch (t: Throwable) {
        Log.e(TAG, "loading libmygojni.so failed", t)
        JSONObject()
            .put("ok", false)
            .put("code", "error")
            .put("error", "failed to load libmygojni.so: ${t.javaClass.simpleName}")
            .toString()
    }

    /** Whether the engine (libmygoplugin.so) is usable; else its error envelope. */
    fun status(): String = loadError
        ?: nativeStatus()?.let(::decode)
        ?: """{"ok":false,"code":"error","error":"native status returned null"}"""

    fun setHostCallbackEnabled(enabled: Boolean) {
        if (loadError == null) nativeSetHostCallback(enabled)
    }

    fun init(pluginsDir: String, dataDir: String, appVersion: String, lang: String, memoryLimitBytes: Long): String =
        guard { nativeInit(enc(pluginsDir), enc(dataDir), enc(appVersion), enc(lang), memoryLimitBytes) }

    fun setLanguage(lang: String): String = guard { nativeSetLanguage(enc(lang)) }
    fun setHttpProxy(proxyUrl: String): String = guard { nativeSetHttpProxy(enc(proxyUrl)) }
    fun setGithubToken(token: String): String = guard { nativeSetGithubToken(enc(token)) }
    fun setGithubMirror(mirrorUrl: String): String = guard { nativeSetGithubMirror(enc(mirrorUrl)) }
    fun discover(): String = guard { nativeDiscover() }
    fun listPlugins(): String = guard { nativeListPlugins() }
    fun call(pluginId: String, method: String, paramsJson: String): String =
        guard { nativeCall(enc(pluginId), enc(method), enc(paramsJson)) }
    fun ltCall(method: String, paramsJson: String): String =
        guard { nativeLtCall(enc(method), enc(paramsJson)) }
    fun headersFor(pluginId: String, url: String, kind: String): String =
        guard { nativeHeadersFor(enc(pluginId), enc(url), enc(kind)) }
    fun getSetting(pluginId: String, key: String): String = guard { nativeGetSetting(enc(pluginId), enc(key)) }
    fun setSetting(pluginId: String, key: String, value: String): String =
        guard { nativeSetSetting(enc(pluginId), enc(key), enc(value)) }
    fun grantProcess(pluginId: String, granted: Boolean): String =
        guard { nativeGrantProcess(enc(pluginId), if (granted) 1 else 0) }
    fun retainSession(pluginId: String) {
        if (loadError == null) nativeRetainSession(enc(pluginId))
    }
    fun releaseSession(pluginId: String): String = guard { nativeReleaseSession(enc(pluginId)) }
    fun reloadPlugin(pluginId: String): String = guard { nativeReloadPlugin(enc(pluginId)) }
    fun closePlugin(pluginId: String) {
        if (loadError == null) nativeClosePlugin(enc(pluginId))
    }
    fun closeAll() {
        if (loadError == null) nativeCloseAll()
    }
    fun trimMemory(aggressive: Boolean): String =
        guard { nativeTrimMemory(if (aggressive) 1 else 0) }
    fun flushConnections() {
        if (loadError == null) nativeFlushConnections()
    }
    fun removePlugin(pluginId: String): String = guard { nativeRemovePlugin(enc(pluginId)) }
    fun communitySearch(query: String, page: Int): String = guard { nativeCommunitySearch(enc(query), page) }
    fun communityRefresh(query: String, page: Int): String = guard { nativeCommunityRefresh(enc(query), page) }
    fun checkUpdate(pluginId: String): String = guard { nativeCheckUpdate(enc(pluginId)) }
    fun fetchRepo(repo: String): String = guard { nativeFetchRepo(enc(repo)) }
    fun openLocal(path: String): String = guard { nativeOpenLocal(enc(path)) }
    fun confirmInstall(pendingId: String, cleanReset: Boolean): String =
        guard { nativeConfirmInstall(enc(pendingId), if (cleanReset) 1 else 0) }

    /** dataMode: 0 default (fail on conflict), 1 cleanReset, 2 keepLocal (local replacements only). */
    fun confirmInstallMode(pendingId: String, dataMode: Int): String =
        guard { nativeConfirmInstallMode(enc(pendingId), dataMode) }

    /** Blocks for the whole attempt-scoped sign-in (webSignIn windows, QR polling...). */
    fun signIn(pluginId: String, attemptId: String): String = guard { nativeSignIn(enc(pluginId), enc(attemptId)) }

    /** {"ok":true,"data":{"cancelled":bool}}: whether attemptId was the live attempt. */
    fun cancelSignIn(pluginId: String, attemptId: String): String =
        guard { nativeCancelSignIn(enc(pluginId), enc(attemptId)) }
    fun discardPending(pendingId: String) {
        if (loadError == null) nativeDiscardPending(enc(pendingId))
    }

    /**
     * Go -> host callbacks, on Go's threads (attached by the shim for the call).
     *
     * Only the spawn* ops and webSignIn may block (the Go side waits for them
     * synchronously). Every other op returns at once: cancelWebSignIn,
     * signInPrompt and pluginReloaded only record state or post
     * work elsewhere, and never call back into the engine on this thread (no
     * re-entrancy into a Go call that may hold the engine's locks).
     * Never throws; failures are {"ok":false,"error":...} (sanitized).
     */
    @JvmStatic
    fun onHostCallback(op: String, payloadJson: String): String = try {
        val payload = if (payloadJson.isBlank()) JSONObject() else JSONObject(payloadJson)
        when (op) {
            "spawnStart", "spawnWrite", "spawnCloseStdin", "spawnReadLine",
            "spawnWait", "spawnKill", "spawnErrorOutput", "spawnRelease" -> VirtualSpawnManager.handle(op, payload)
            "openURL" -> AuthManager.openURL(payload.optString("url"))
            "webSignIn" -> AuthManager.webSignIn(payload)
            "cancelWebSignIn" -> {
                AuthManager.onCancelWebSignIn(payload.optString("pluginId"), payload.optString("attemptId"))
                OK
            }
            "signInPrompt" -> AuthManager.signInPrompt(
                payload.optString("pluginId"),
                payload.optString("attemptId"),
                payload.optString("qr"),
                payload.optString("text"),
            )
            // A deferred hot update was applied. The player needs nothing: it already
            // holds the resolved upstream of the playing track, not the old VM's relay.
            "pluginReloaded" -> {
                payload.optJSONObject("snapshot")?.let { BridgeCoordinator.onPluginReloaded(it.toString()) }
                OK
            }
            "lt.event" -> {
                ltEventHandler?.invoke(payload)
                OK
            }
            else -> errorJson("unknown host op: $op")
        }
    } catch (t: Throwable) {
        Log.w(TAG, "host callback $op failed: ${BridgeCoordinator.sanitizeMessage(t.message ?: t.javaClass.simpleName)}")
        errorJson(BridgeCoordinator.sanitizeMessage(t.message ?: t.javaClass.simpleName))
    }

    private const val OK = """{"ok":true}"""

    @Volatile var ltEventHandler: ((JSONObject) -> Unit)? = null

    /** The shim's entry point: UTF-8 bytes in and out (see the class comment). */
    @JvmStatic
    fun onHostCallbackRaw(op: ByteArray, payload: ByteArray): ByteArray =
        onHostCallback(decode(op), decode(payload)).toByteArray(Charsets.UTF_8)

    internal fun errorJson(message: String): String =
        JSONObject().put("ok", false).put("error", message).toString()

    /** webSignIn's answer when the user or cancelSignIn ended it: Go maps it to ErrCancelled. */
    internal fun cancelledJson(): String =
        JSONObject().put("ok", false).put("cancelled", true).put("error", "sign-in cancelled").toString()

    private inline fun guard(block: () -> ByteArray?): String {
        loadError?.let { return it }
        val out = block() ?: return """{"ok":false,"code":"error","error":"native call returned null"}"""
        return decode(out)
    }

    private fun enc(s: String): ByteArray = s.toByteArray(Charsets.UTF_8)
    private fun decode(b: ByteArray): String = String(b, Charsets.UTF_8)

    @JvmStatic private external fun nativeStatus(): ByteArray?
    @JvmStatic private external fun nativeSetHostCallback(enabled: Boolean)
    @JvmStatic private external fun nativeInit(pluginsDir: ByteArray, dataDir: ByteArray, appVersion: ByteArray, lang: ByteArray, memoryLimitBytes: Long): ByteArray?
    @JvmStatic private external fun nativeSetLanguage(lang: ByteArray): ByteArray?
    @JvmStatic private external fun nativeSetHttpProxy(proxyUrl: ByteArray): ByteArray?
    @JvmStatic private external fun nativeSetGithubToken(token: ByteArray): ByteArray?
    @JvmStatic private external fun nativeSetGithubMirror(mirrorUrl: ByteArray): ByteArray?
    @JvmStatic private external fun nativeDiscover(): ByteArray?
    @JvmStatic private external fun nativeListPlugins(): ByteArray?
    @JvmStatic private external fun nativeCall(pluginId: ByteArray, method: ByteArray, paramsJson: ByteArray): ByteArray?
    @JvmStatic private external fun nativeLtCall(method: ByteArray, paramsJson: ByteArray): ByteArray?
    @JvmStatic private external fun nativeHeadersFor(pluginId: ByteArray, url: ByteArray, kind: ByteArray): ByteArray?
    @JvmStatic private external fun nativeGetSetting(pluginId: ByteArray, key: ByteArray): ByteArray?
    @JvmStatic private external fun nativeSetSetting(pluginId: ByteArray, key: ByteArray, value: ByteArray): ByteArray?
    @JvmStatic private external fun nativeGrantProcess(pluginId: ByteArray, granted: Int): ByteArray?
    @JvmStatic private external fun nativeRetainSession(pluginId: ByteArray)
    @JvmStatic private external fun nativeReleaseSession(pluginId: ByteArray): ByteArray?
    @JvmStatic private external fun nativeReloadPlugin(pluginId: ByteArray): ByteArray?
    @JvmStatic private external fun nativeClosePlugin(pluginId: ByteArray)
    @JvmStatic private external fun nativeCloseAll()
    @JvmStatic private external fun nativeTrimMemory(aggressive: Int): ByteArray?
    @JvmStatic private external fun nativeFlushConnections()
    @JvmStatic private external fun nativeRemovePlugin(pluginId: ByteArray): ByteArray?
    @JvmStatic private external fun nativeCommunitySearch(query: ByteArray, page: Int): ByteArray?
    @JvmStatic private external fun nativeCommunityRefresh(query: ByteArray, page: Int): ByteArray?
    @JvmStatic private external fun nativeCheckUpdate(pluginId: ByteArray): ByteArray?
    @JvmStatic private external fun nativeFetchRepo(repo: ByteArray): ByteArray?
    @JvmStatic private external fun nativeOpenLocal(path: ByteArray): ByteArray?
    @JvmStatic private external fun nativeConfirmInstall(pendingId: ByteArray, cleanReset: Int): ByteArray?
    @JvmStatic private external fun nativeDiscardPending(pendingId: ByteArray)
    @JvmStatic private external fun nativeConfirmInstallMode(pendingId: ByteArray, dataMode: Int): ByteArray?
    @JvmStatic private external fun nativeSignIn(pluginId: ByteArray, attemptId: ByteArray): ByteArray?
    @JvmStatic private external fun nativeCancelSignIn(pluginId: ByteArray, attemptId: ByteArray): ByteArray?
}

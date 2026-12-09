package mygo_core.runtime

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import dev.asuka.AsukaModules
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import mygo_core.CallResult
import mygo_core.MyGoError
import mygo_core.MyGoException
import mygo_core.player.AudioCache
import mygo_core.player.PlayerController
import mygo_core.player.StreamRegistry
import org.json.JSONObject

/**
 * The process-wide owner of the Go engine: its one-time init, envelopes ->
 * per-call [CallResult] (or MyGoException internally), per-plugin session
 * generations, plugin snapshots and authenticated artwork.
 *
 * Used both by the Asuka-facing modules (AsukaActivity alive) and by
 * MyGoMediaSessionService (which may run, or be restarted by a media button,
 * without any Activity): the service [attach]es its own context, and
 * [ensureInitialized] re-initializes the engine from the last init's
 * persisted parameters.
 *
 * Nothing that crosses the Asuka boundary throws: CallResult-returning calls
 * map every failure to a stable code and a [sanitizeMessage]d message (no
 * cookies, tokens, QR URLs or raw engine responses), and the plain-value ones
 * answer an empty value.
 */
object BridgeCoordinator {
    internal const val TAG = "MyGoBridge"
    private const val PREFS = "mygo_core.bridge"
    const val ARTWORK_MIN_PX = 64
    const val MAX_MESSAGE_CHARS = BridgeErrors.MAX_MESSAGE_CHARS

    @Volatile private var appContext: Context? = null

    /** Lets a component that starts without Asuka's host (the service) provide the context. */
    fun attach(context: Context) {
        val app = context.applicationContext
        if (appContext == null) appContext = app
        NetworkRecoveryWatcher.install(app)
    }

    val context: Context
        get() = appContext ?: AsukaModules.context.applicationContext.also { appContext = it }

    private val prefs: SharedPreferences
        get() = testPrefs ?: context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val cacheDir: File get() = testCacheDir ?: context.cacheDir

    // ---- seams for JVM unit tests (production never sets them) -------------------

    @Volatile internal var testPrefs: SharedPreferences? = null
    @Volatile internal var testCacheDir: File? = null
    @Volatile internal var testFilesDir: File? = null
    @Volatile internal var purgeAudio: (String) -> Unit = { AudioCache.removePlugin(context, it) }
    @Volatile internal var stopPlayback: suspend (String, String) -> Unit =
        { pluginId, reason -> PlayerController.stopPluginPlayback(pluginId, reason) }
    @Volatile internal var nativeCall: (String, String, String) -> String =
        { pluginId, method, params -> NativeBridge.call(pluginId, method, params) }
    @Volatile internal var nativeSetSetting: (String, String, String) -> String =
        { pluginId, key, value -> NativeBridge.setSetting(pluginId, key, value) }
    @Volatile internal var nativeConfirmInstall: (String, Int) -> String =
        { pendingId, mode -> NativeBridge.confirmInstallMode(pendingId, mode) }
    @Volatile internal var nativeRemovePlugin: (String) -> String = { NativeBridge.removePlugin(it) }
    @Volatile internal var cancelDownloads: suspend (String) -> Unit = { TrackDownloader.cancelAndDrainPlugin(it) }

    /** Forgets every in-memory session generation, in-flight mark and staged install (tests only). */
    internal fun resetSessionStateForTest() {
        sessions.resetForTest()
        market.clearForTest()
        artworkCache.clear()
    }

    /** The app's private files directory (a JVM test seam replaces it). */
    internal val filesDir: File get() = testFilesDir ?: context.filesDir

    val pluginsDir: File get() = File(filesDir, "plugins")
    val dataDir: File get() = File(filesDir, "plugin-data")

    // The collaborators each own their state; what they need of the facade comes in as lambdas read at call time.
    private val artworkCache = ArtworkCachePaths()
    private val sessions = SessionGenTracker({ prefs }, cacheDirOf = { cacheDir }, purgeAudio = { purgeAudio(it) }, artwork = artworkCache)
    private val artwork = ArtworkResolver(
        { context }, cacheDirOf = { cacheDir }, pluginsDirOf = { pluginsDir }, pluginDir = { pluginDir(it) },
        sessionGen = { sessionGen(it) }, headersMap = { p, url, kind -> headersMap(p, url, kind) }, cache = artworkCache,
    )
    private val plugins = PluginSnapshots()
    private val market = MarketStaging()
    internal val engine: EngineLifecycle = EngineLifecycle(
        { prefs }, { context }, appContextOf = { appContext }, testPrefsOf = { testPrefs },
        pluginsDirOf = { pluginsDir }, dataDirOf = { dataDir }, rememberSnapshots = { plugins.rememberSnapshots(it) },
    )

    // ---- init ([EngineLifecycle]) -------------------------------------------------------

    suspend fun init(appVersion: String, language: String, memoryLimitBytes: Long): CallResult =
        engine.init(appVersion, language, memoryLimitBytes)

    suspend fun ensureInitialized(): Unit = engine.ensureInitialized()

    suspend fun discover(): CallResult = engine.discover()

    fun listPlugins(): String = engine.listPlugins()

    fun adaptiveMemoryLimitBytes(totalRamBytes: Long): Long = EngineLifecycle.adaptiveMemoryLimitBytes(totalRamBytes)

    // ---- envelopes and errors ([BridgeErrors]) ----------------------------------------

    fun unwrap(envelope: String): String = BridgeErrors.unwrap(envelope)

    fun toCallResult(envelope: String): CallResult = BridgeErrors.toCallResult(envelope)

    suspend fun callResult(block: suspend () -> String): CallResult = BridgeErrors.callResult(block)

    fun failure(e: MyGoException): CallResult = BridgeErrors.failure(e)

    fun failure(code: String, message: String): CallResult = BridgeErrors.failure(code, message)

    const val CODE_INTERNAL = BridgeErrors.CODE_INTERNAL
    val CANCELLED: CallResult get() = BridgeErrors.CANCELLED

    fun errorFor(code: String): MyGoError = BridgeErrors.errorFor(code)

    fun codeOf(error: MyGoError): String = BridgeErrors.codeOf(error)

    fun codeOf(t: Throwable): String = BridgeErrors.codeOf(t)

    fun bridgeError(error: MyGoError, detail: String, cause: Throwable? = null): MyGoException =
        BridgeErrors.bridgeError(error, detail, cause)

    class BridgeFailure(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

    fun describe(t: Throwable): String = BridgeErrors.describe(t)

    fun describeSanitized(t: Throwable): String = BridgeErrors.describeSanitized(t)

    val SECRET_KEYS: List<String> get() = BridgeErrors.SECRET_KEYS

    fun sanitizeMessage(raw: String): String = BridgeErrors.sanitizeMessage(raw)

    // ---- MyGoHost -----------------------------------------------------------

    fun setLanguage(language: String) {
        try {
            unwrap(NativeBridge.setLanguage(language))
            prefs.edit { putString("language", language) }
        } catch (e: Exception) {
            Log.w(TAG, "setLanguage: ${describeSanitized(e)}")
        }
    }

    fun setHttpProxy(proxyUrl: String): CallResult = toCallResult(NativeBridge.setHttpProxy(proxyUrl))

    fun setGithubToken(token: String) {
        try {
            unwrap(NativeBridge.setGithubToken(token))
        } catch (e: Exception) {
            Log.w(TAG, "setGithubToken: ${describeSanitized(e)}")
        }
    }

    /**
     * The plugin methods (besides the dedicated setSetting) that change whose
     * account the plugin speaks for, or its configuration: a new session
     * generation when they succeed. signIn is not callable here at all.
     */
    val IDENTITY_METHODS = setOf("signOut", "setSetting")

    /** Methods only the native-owned session state machine may run (MyGoHost.startSignIn). */
    val RESERVED_METHODS = setOf("signIn")

    /**
     * Any plugin method by name, as a CallResult; see [IDENTITY_METHODS] and
     * [RESERVED_METHODS]. signOut first stops the plugin's playback (a remote
     * device is paused while the old account and generation are still valid),
     * then signs out; neither is skipped when the caller goes away.
     */
    suspend fun call(pluginId: String, method: String, paramsJson: String): CallResult {
        if (method in RESERVED_METHODS) {
            return CallResult(ok = false, code = "unsupported", message = "use startSignIn for sign-in sessions", data = "")
        }
        return callResult {
            if (method == "signOut") {
                withContext(NonCancellable) {
                    stopPlayback(pluginId, "Signed out")
                    cancelDownloads(pluginId)
                    withContext(Dispatchers.IO) { callBlocking(pluginId, method, paramsJson) }
                }
            } else {
                withContext(Dispatchers.IO) { callBlocking(pluginId, method, paramsJson) }
            }
        }
    }

    /** The engine call itself (internal: the player's stream / played / remote*); throws MyGoException. */
    fun callBlocking(pluginId: String, method: String, paramsJson: String): String {
        if (method in RESERVED_METHODS) {
            throw bridgeError(MyGoError.UNSUPPORTED, "use startSignIn for sign-in sessions")
        }
        val call = { nativeCall(pluginId, method, paramsJson.ifBlank { "null" }) }
        return unwrap(if (method in IDENTITY_METHODS) sessions.identityEnvelope(pluginId, call) else call())
    }

    /** The plugin's requestHeaders for url, as a JSON object string ("{}" on failure). */
    fun headersFor(pluginId: String, url: String, kind: String): String = try {
        headersForOrThrow(pluginId, url, kind)
    } catch (e: Exception) {
        "{}"
    }

    private fun headersForOrThrow(pluginId: String, url: String, kind: String): String =
        unwrap(NativeBridge.headersFor(pluginId, url, kind)).let { if (it == "null") "{}" else it }

    fun headersMap(pluginId: String, url: String, kind: String): Map<String, String> = try {
        jsonToMap(JSONObject(headersForOrThrow(pluginId, url, kind)))
    } catch (e: Exception) {
        emptyMap()
    }

    fun getSetting(pluginId: String, key: String): String = try {
        val data = unwrap(NativeBridge.getSetting(pluginId, key))
        if (data == "null") "" else JSONObject(data).optString("value")
    } catch (e: Exception) {
        Log.w(TAG, "getSetting: ${describeSanitized(e)}")
        ""
    }

    /**
     * A setting (server, account, token...) may change the identity: a new
     * session generation once it is written (even when the plugin's own
     * setSetting callback then failed, which is still reported as a failure).
     */
    suspend fun setSetting(pluginId: String, key: String, value: String): CallResult = callResult {
        withContext(Dispatchers.IO) {
            unwrap(sessions.identityEnvelope(pluginId) { nativeSetSetting(pluginId, key, value) })
        }
    }

    suspend fun grantProcess(pluginId: String, granted: Boolean): CallResult = callResult {
        withContext(Dispatchers.IO) { unwrap(NativeBridge.grantProcess(pluginId, granted)) }
    }

    suspend fun reloadPlugin(pluginId: String): CallResult = callResult {
        withContext(Dispatchers.IO) { unwrap(NativeBridge.reloadPlugin(pluginId)).also { rememberSnapshot(it) } }
    }

    /**
     * Stops the plugin's playback first (the engine refuses to remove a plugin
     * in use); neither step is skipped when the caller goes away.
     */
    suspend fun removePlugin(pluginId: String): CallResult = callResult {
        withContext(NonCancellable) {
            stopPlayback(pluginId, "")
            cancelDownloads(pluginId)
            withContext(Dispatchers.IO) {
                sessions.identityChange(pluginId) { unwrap(nativeRemovePlugin(pluginId)) }.also {
                    VirtualSpawnManager.releaseRelays(StreamRegistry.unregisterByPlugin(pluginId))
                    plugins.forget(pluginId)
                }
            }
        }
    }

    fun retainSession(pluginId: String) = NativeBridge.retainSession(pluginId)

    fun releaseSession(pluginId: String) {
        try {
            unwrap(NativeBridge.releaseSession(pluginId))
        } catch (e: Exception) {
            // A deferred hot reload that failed: the old VM keeps serving.
            Log.w(TAG, "releaseSession: ${describeSanitized(e)}")
        }
    }

    // ---- plugin snapshots and reloads ([PluginSnapshots]) -----------------------------

    fun onPluginReloaded(snapshotJson: String): Unit = plugins.onPluginReloaded(snapshotJson)

    suspend fun watchPluginReloads(onSnapshotJson: (String) -> Unit): Unit = plugins.watchPluginReloads(onSnapshotJson)

    fun snapshot(pluginId: String): String? = plugins.snapshot(pluginId)

    fun pluginExports(pluginId: String): Set<String> = plugins.exports(pluginId)

    fun pluginCan(pluginId: String, method: String): Boolean = plugins.can(pluginId, method)

    fun pluginHasPendingSwap(pluginId: String): Boolean = plugins.hasPendingSwap(pluginId)

    internal fun rememberSnapshot(json: String): Unit = plugins.rememberSnapshot(json)

    fun pluginDir(pluginId: String): File? = plugins.pluginDir(pluginId)

    fun networkAllows(pluginId: String, host: String): Boolean = plugins.networkAllows(pluginId, host)

    fun networkReaches(patterns: List<String>, host: String): Boolean = plugins.networkReaches(patterns, host)

    // ---- MyGoMarket ([MarketStaging]; confirmInstall stays here with the identity pairing) ----

    suspend fun searchCommunity(query: String, page: Long): CallResult = market.searchCommunity(query, page)

    suspend fun refreshCommunity(query: String, page: Long): CallResult = market.refreshCommunity(query, page)

    fun appVersion(): String = AppUpdateChecker.installedVersion(context)

    suspend fun checkAppUpdate(force: Boolean, includePrerelease: Boolean): CallResult = AppUpdateChecker.checkForUpdate(context, force, includePrerelease)

    fun startAppUpdateDownload(version: String, downloadUrl: String, checksumUrl: String, assetName: String): CallResult =
        AppUpdateDownloader.startDownload(context, version, downloadUrl, checksumUrl, assetName)

    fun cancelAppUpdateDownload(): Unit = AppUpdateDownloader.cancelDownload()

    fun installDownloadedAppUpdate(openSettingsIfDenied: Boolean): CallResult =
        AppUpdateDownloader.installReadyApk(context, openSettingsIfDenied)

    fun currentAppUpdateDownload(): mygo_core.AppUpdateDownloadState = AppUpdateDownloader.currentState()

    suspend fun watchAppUpdateDownload(onState: (mygo_core.AppUpdateDownloadState) -> Unit): Unit =
        AppUpdateDownloader.watchDownload(onState)

    fun openExternalUrl(url: String): Boolean = AppUpdateChecker.openExternalUrl(context, url)

    suspend fun checkUpdate(pluginId: String): CallResult = market.checkUpdate(pluginId)

    suspend fun fetchRepo(repo: String): CallResult = market.fetchRepo(repo)

    suspend fun openLocal(path: String): CallResult = market.openLocal(path)

    internal fun rememberPending(pendingId: String, pluginId: String): Unit = market.rememberPending(pendingId, pluginId)

    /**
     * dataMode: 0 default (fail on conflict), 1 cleanReset, 2 keepLocal. A
     * clean reset first stops the replaced plugin's playback (the engine
     * refuses to replace a plugin in use), and any install that wiped the
     * plugin's data (cookies, storage) is a new identity. A clean reset that
     * fails (or a failure reporting `data.dataReset`) may have wiped the data
     * already, so it is a new identity too. Once begun, nothing here is
     * skipped when the caller goes away (the marks, commits and stops balance).
     */
    suspend fun confirmInstall(pendingId: String, dataMode: Long): CallResult = callResult {
        val mode = dataMode.coerceIn(0L, 2L).toInt().takeIf { it.toLong() == dataMode } ?: 0
        // Kept on failure: a conflict is answered by retrying the same pendingId with a reset.
        val known = market.pendingPluginOf(pendingId).orEmpty()
        withContext(NonCancellable) {
            val stoppedFirst = mode == 1 && known.isNotEmpty()
            if (stoppedFirst) {
                stopPlayback(known, "")
                // A download holds the plugin's session: drained first, Replace & Reset never meets "busy".
                cancelDownloads(known)
            }
            val data = withContext(Dispatchers.IO) {
                if (known.isEmpty()) {
                    unwrap(nativeConfirmInstall(pendingId, mode))
                } else {
                    markIdentityDirty(known)
                    var envelope: String? = null
                    try {
                        envelope = nativeConfirmInstall(pendingId, mode)
                        unwrap(envelope)
                    } catch (t: Throwable) {
                        if (mode == 1 || SessionGenTracker.dataResetOf(envelope)) commitIdentityChange(known) else clearIdentityDirty(known)
                        throw t
                    }
                }
            }
            market.forgetPending(pendingId)
            val snap = try { JSONObject(data) } catch (_: Exception) { null }
            val id = snap?.optString("id").orEmpty().ifEmpty { known }
            val reset = id.isNotEmpty() && (snap?.optBoolean("dataReset", false) == true || mode == 1)
            withContext(Dispatchers.IO) {
                try {
                    if (reset) {
                        if (id != known) markIdentityDirty(id)
                        commitIdentityChange(id)
                    }
                } finally {
                    if (known.isNotEmpty() && (!reset || known != id)) clearIdentityDirty(known)
                }
            }
            if (reset && !(stoppedFirst && id == known)) {
                stopPlayback(id, "")
                cancelDownloads(id)
            }
            rememberSnapshot(data)
            data
        }
    }

    fun discardPending(pendingId: String): Unit = market.discardPending(pendingId)

    // ---- session generations ([SessionGenTracker]) -------------------------------------

    fun reconcileDirtyGen(savedGen: Long, dirty: Boolean): Pair<Long, Boolean> =
        SessionGenTracker.reconcileDirtyGen(savedGen, dirty)

    fun sessionGen(pluginId: String): Long = sessions.sessionGen(pluginId)

    fun markIdentityDirty(pluginId: String): Unit = sessions.markIdentityDirty(pluginId)

    fun clearIdentityDirty(pluginId: String): Unit = sessions.clearIdentityDirty(pluginId)

    fun commitIdentityChange(pluginId: String): Long = sessions.commitIdentityChange(pluginId)

    // ---- artwork ([ArtworkCachePaths], [ArtworkResolver]) -----------------------------

    /** Authenticated covers: `artwork-cache/<safePluginId>/gen_<sessionGen>/<sha256(url|plugin|gen|px)>`. */
    const val ARTWORK_DIR = "artwork-cache"

    internal fun rememberArtwork(pluginId: String, memoKey: String, path: String): Unit =
        artworkCache.rememberArtwork(pluginId, memoKey, path)

    internal fun rememberedArtwork(pluginId: String, memoKey: String): String? =
        artworkCache.rememberedArtwork(pluginId, memoKey)

    internal fun cachedArtwork(pluginId: String, key: String): String? = artworkCache.cachedArtwork(pluginId, key)

    internal fun forgetArtwork(pluginId: String): Unit = artworkCache.forgetArtwork(pluginId)

    fun adaptiveArtworkMaxPx(isLowRam: Boolean, sdkInt: Int): Int = ArtworkResolver.adaptiveArtworkMaxPx(isLowRam, sdkInt)

    fun artworkBucketPx(requestedPx: Long, maxPx: Int): Int = ArtworkResolver.artworkBucketPx(requestedPx, maxPx)

    fun safePluginDirName(pluginId: String): String = ArtworkCachePaths.safePluginDirName(pluginId)

    fun artworkPluginDir(root: File, pluginId: String): File = ArtworkCachePaths.artworkPluginDir(root, pluginId)

    fun artworkGenDir(root: File, pluginId: String, gen: Long): File = ArtworkCachePaths.artworkGenDir(root, pluginId, gen)

    fun purgeOtherGens(root: File, pluginId: String, keepGen: Long): Unit =
        ArtworkCachePaths.purgeOtherGens(root, pluginId, keepGen)

    /**
     * Every root a [resolveArtwork] answer lies under: the artwork cache (each
     * plugin's generation directories) and the installed plugins' own
     * directories, plus downloads' cached offline covers
     * ([TrackDownloader.offlineArtworkDir]; never its lyrics directory).
     * Consumers of its paths (the album palette) re-check them.
     */
    fun artworkRoots(): List<File> =
        listOfNotNull(File(cacheDir, ARTWORK_DIR), pluginsDir, TrackDownloader.offlineArtworkDir(), mygo_core.listen.ListenExtrasTransfer.activeArtworkRoot())

    suspend fun resolveArtwork(pluginId: String, url: String, sizePx: Long): String =
        artwork.resolveArtwork(pluginId, url, sizePx)

    suspend fun resolveArtworkFor(pluginId: String, url: String, sizePx: Long, sessionGen: Long?): String =
        artwork.resolveArtworkFor(pluginId, url, sizePx, sessionGen)
    fun cachedArtworkFor(pluginId: String, url: String, sizePx: Long): String = artwork.cachedArtworkFor(pluginId, url, sizePx)

    fun artworkLocalPathFor(
        ref: String,
        pluginId: String,
        gen: Long,
        cacheRoots: List<File>,
        pluginDir: File?,
        pluginsRoot: File?,
    ): String = ArtworkCachePaths.artworkLocalPathFor(ref, pluginId, gen, cacheRoots, pluginDir, pluginsRoot)

    fun artworkLocalPath(ref: String, pluginDir: File?, cacheDirs: List<File>, pluginsRoot: File? = null): String =
        ArtworkCachePaths.artworkLocalPath(ref, pluginDir, cacheDirs, pluginsRoot)

    // ---- utils ------------------------------------------------------------------

    fun jsonToMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val it = obj.keys()
        while (it.hasNext()) {
            val k = it.next()
            val v = obj.opt(k)
            if (v != null && v != JSONObject.NULL) out[k] = v.toString()
        }
        return out
    }

    fun sha256(s: String): String = ArtworkCachePaths.sha256(s)

    /** Closes idle Go plugin VMs and releases free heap pages to Android when initialized. */
    fun trimMemory(aggressive: Boolean): String =
        if (engine.isInitialized) runCatching { NativeBridge.trimMemory(aggressive) }.getOrDefault("") else ""

    /** Refreshes Go's system HTTP proxy and/or closes stale pooled sockets after network switches. */
    fun onNetworkChanged(
        flushPools: Boolean = true,
        updateProxy: Boolean = true,
        proxyHost: String? = null,
        proxyPort: Int = -1,
    ) {
        if (!engine.isInitialized) return
        if (updateProxy) engine.refreshSystemProxy(proxyHost, proxyPort, useExplicit = proxyHost != null)
        if (flushPools) runCatching { NativeBridge.flushConnections() }
    }
}

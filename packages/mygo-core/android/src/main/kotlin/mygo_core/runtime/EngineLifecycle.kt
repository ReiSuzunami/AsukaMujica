package mygo_core.runtime

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.util.Log
import androidx.core.content.edit
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mygo_core.CallResult
import mygo_core.auth.AuthManager
import mygo_core.runtime.BridgeCoordinator.TAG
import mygo_core.runtime.BridgeErrors.callResult
import mygo_core.runtime.BridgeErrors.describeSanitized
import mygo_core.runtime.BridgeErrors.unwrap

private const val MIB = 1024L * 1024L
private const val GIB = 1024L * MIB
private const val DEFAULT_MEMORY_LIMIT = 64L * MIB
/** A GitHub mirror earlier builds persisted; cleared on init (marketplace traffic is direct). */
private const val LEGACY_PREF_GITHUB_MIRROR = "githubMirror"
private const val ASUKA_STORE_PREFS = "asuka.store"

/**
 * The Go engine's one-time init (and the service's cold-start re-init from
 * the last init's persisted parameters), plugin discovery, and the system
 * proxy / legacy mirror housekeeping done on init. The preferences, contexts
 * and directories come in as lambdas read at call time.
 */
internal class EngineLifecycle(
    private val prefsOf: () -> SharedPreferences,
    private val contextOf: () -> Context,
    private val appContextOf: () -> Context?,
    private val testPrefsOf: () -> SharedPreferences?,
    private val pluginsDirOf: () -> File,
    private val dataDirOf: () -> File,
    private val rememberSnapshots: (String) -> Unit,
) {
    private val prefs: SharedPreferences get() = prefsOf()
    private val context: Context get() = contextOf()
    private val appContext: Context? get() = appContextOf()
    private val testPrefs: SharedPreferences? get() = testPrefsOf()
    private val pluginsDir: File get() = pluginsDirOf()
    private val dataDir: File get() = dataDirOf()

    private val initMutex = Mutex()
    @Volatile private var initialized = false
    @Volatile private var discovered = false
    @Volatile private var lastAppliedSystemProxy = ""

    val isInitialized: Boolean get() = initialized

    /** MyGoHost.init: initializes the engine (idempotent per parameters); data is its JSON. */
    suspend fun init(appVersion: String, language: String, memoryLimitBytes: Long): CallResult = callResult {
        // Before anything slow: a cold start's mygo-music://auth-complete is consumed natively.
        AuthManager.installAuthCompleteWatcher()
        withContext(Dispatchers.IO) {
            initMutex.withLock {
                val limit = if (memoryLimitBytes <= 0L) deviceMemoryLimitBytes() else memoryLimitBytes
                val data = initLocked(appVersion, language, limit)
                prefs.edit {
                    putString("appVersion", appVersion)
                    putString("language", language)
                    putLong("memoryLimitBytes", limit)
                }
                data
            }
        }
    }

    private fun initLocked(appVersion: String, language: String, limit: Long): String {
        unwrap(NativeBridge.status())
        NativeBridge.setHostCallbackEnabled(true)
        val data = unwrap(
            NativeBridge.init(pluginsDir.absolutePath, dataDir.absolutePath, appVersion, language, limit),
        )
        initialized = true
        refreshSystemProxy()
        clearLegacyGithubMirror()
        NetworkRecoveryWatcher.install(context)
        return data
    }

    private fun deviceMemoryLimitBytes(): Long = try {
        val info = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
        adaptiveMemoryLimitBytes(info.totalMem)
    } catch (e: Exception) {
        DEFAULT_MEMORY_LIMIT
    }

    /**
     * For the service's cold start: the engine initialized (from the last
     * MyGoHost.init's parameters) and its plugins discovered.
     */
    suspend fun ensureInitialized() {
        AuthManager.installAuthCompleteWatcher()
        if (initialized && discovered) return
        withContext(Dispatchers.IO) {
            initMutex.withLock {
                if (!initialized) {
                    val p = prefs
                    initLocked(
                        p.getString("appVersion", null) ?: "0.0.0",
                        p.getString("language", null) ?: "en",
                        p.getLong("memoryLimitBytes", DEFAULT_MEMORY_LIMIT),
                    )
                }
            }
            if (!discovered) discoverData()
        }
    }

    /**
     * Syncs Android's system HTTP proxy into Go's transport, clearing it when removed.
     * When [useExplicit] is true, uses the authoritative [ConnectivityManager] / [LinkProperties]
     * proxy directly instead of racing against ActivityThread's System property updates.
     */
    fun refreshSystemProxy(explicitHost: String? = null, explicitPort: Int = -1, useExplicit: Boolean = false) {
        if (!initialized) return
        val next = if (useExplicit) {
            formatSystemProxyUrl(explicitHost, if (explicitPort > 0) explicitPort.toString() else null)
        } else {
            val cmProxy = runCatching {
                (context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.defaultProxy
            }.getOrNull()
            if (cmProxy != null && !cmProxy.host.isNullOrBlank() && cmProxy.port > 0) {
                formatSystemProxyUrl(cmProxy.host, cmProxy.port.toString())
            } else {
                formatSystemProxyUrl(System.getProperty("http.proxyHost"), System.getProperty("http.proxyPort"))
            }
        }
        if (next == lastAppliedSystemProxy) return
        try {
            unwrap(NativeBridge.setHttpProxy(next))
            lastAppliedSystemProxy = next
        } catch (e: Exception) {
            Log.w(TAG, "system proxy not updated: ${describeSanitized(e)}")
        }
    }

    /**
     * Devices upgrading from builds that offered a GitHub prefix mirror: the
     * persisted mirror is forgotten and the engine told direct (best-effort,
     * never throws), so the marketplace and installer reach
     * music.egoist.dev/plugins/ and GitHub themselves.
     */
    internal fun clearLegacyGithubMirror(
        resetEngine: () -> Unit = { unwrap(NativeBridge.setGithubMirror("")) },
        appStore: () -> SharedPreferences? = {
            appContext?.takeIf { testPrefs == null }?.getSharedPreferences(ASUKA_STORE_PREFS, Context.MODE_PRIVATE)
        },
    ) {
        try {
            if (prefs.contains(LEGACY_PREF_GITHUB_MIRROR)) prefs.edit { remove(LEGACY_PREF_GITHUB_MIRROR) }
        } catch (e: Exception) {
            Log.w(TAG, "legacy GitHub mirror preference not cleared: ${describeSanitized(e)}")
        }
        // The .asuka app's own store kept a copy (platform/store's "asuka.store").
        try {
            val store = appStore()
            if (store != null && store.contains(LEGACY_PREF_GITHUB_MIRROR)) {
                store.edit { remove(LEGACY_PREF_GITHUB_MIRROR) }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "legacy GitHub mirror app store entry not cleared: ${e.javaClass.simpleName}")
        }
        try {
            resetEngine()
        } catch (e: Exception) {
            Log.w(TAG, "engine GitHub mirror not reset: ${describeSanitized(e)}")
        }
    }

    suspend fun discover(): CallResult = callResult { withContext(Dispatchers.IO) { discoverData() } }

    private fun discoverData(): String {
        val data = unwrap(NativeBridge.discover())
        rememberSnapshots(data)
        discovered = true
        return data
    }

    fun listPlugins(): String = try {
        unwrap(NativeBridge.listPlugins()).also { rememberSnapshots(it) }.let { if (it == "null") "[]" else it }
    } catch (e: Exception) {
        Log.w(TAG, "listPlugins: ${describeSanitized(e)}")
        "[]"
    }

    companion object {
        /** The engine's JS memory cap for a device with totalRamBytes of RAM (as upstream desktop's on >= 6 GiB). */
        fun adaptiveMemoryLimitBytes(totalRamBytes: Long): Long = when {
            totalRamBytes < 3L * GIB -> 64L * MIB
            totalRamBytes < 6L * GIB -> 128L * MIB
            else -> 256L * MIB
        }

        /** Formats Android's `http.proxyHost`/`http.proxyPort` system properties, or `""` when unset. */
        fun formatSystemProxyUrl(rawHost: String?, rawPort: String?): String {
            val host = rawHost.orEmpty().trim()
            val port = rawPort.orEmpty().trim().toIntOrNull()
            if (host.isEmpty() || port == null || port <= 0) return ""
            return "http://${if (host.contains(':') && !host.startsWith("[")) "[$host]" else host}:$port"
        }
    }
}

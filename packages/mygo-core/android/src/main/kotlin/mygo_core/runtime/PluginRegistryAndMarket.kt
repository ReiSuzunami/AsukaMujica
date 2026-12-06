package mygo_core.runtime

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withContext
import mygo_core.CallResult
import mygo_core.runtime.BridgeErrors.callResult
import mygo_core.runtime.BridgeErrors.unwrap
import org.json.JSONArray
import org.json.JSONObject

/** The engine's last snapshot of each plugin (its permissions and installed directory) and the reloads the UI watches. */
internal class PluginSnapshots {
    /** permissions.network of each plugin, from the engine's last snapshots of it. */
    private val networkPermissions = ConcurrentHashMap<String, List<String>>()

    /** Declared method exports of each plugin (e.g. "like", "isLiked", "comments"). */
    private val pluginExports = ConcurrentHashMap<String, Set<String>>()

    /** Plugins with a deferred hot-update waiting for session release at a track boundary. */
    private val pendingSwaps = ConcurrentHashMap<String, Boolean>()

    /** The engine's last PluginSnapshot JSON of each plugin. */
    private val snapshots = ConcurrentHashMap<String, String>()

    fun snapshot(pluginId: String): String? = snapshots[pluginId]

    fun exports(pluginId: String): Set<String> = pluginExports[pluginId].orEmpty()

    fun can(pluginId: String, method: String): Boolean = method in exports(pluginId)

    fun hasPendingSwap(pluginId: String): Boolean = pendingSwaps[pluginId] == true

    fun rememberSnapshots(json: String) {
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let(::rememberSnapshot)
        } catch (_: Exception) {
        }
    }

    internal fun rememberSnapshot(json: String) {
        try {
            rememberSnapshot(JSONObject(json))
        } catch (_: Exception) {
        }
    }

    private fun rememberSnapshot(snap: JSONObject) {
        val id = snap.optString("id")
        if (id.isEmpty()) return
        val arr = snap.optJSONObject("permissions")?.optJSONArray("network")
        networkPermissions[id] = if (arr == null) emptyList() else List(arr.length()) { arr.optString(it) }
        val expArr = snap.optJSONArray("exports")
        pluginExports[id] = if (expArr == null) emptySet() else buildSet(expArr.length()) {
            for (i in 0 until expArr.length()) {
                val m = expArr.optString(i)
                if (m.isNotEmpty()) add(m)
            }
        }
        pendingSwaps[id] = snap.optBoolean("pendingSwap", false)
        snapshots[id] = snap.toString()
    }

    /** The installed code directory of pluginId, from its snapshot (null when unknown). */
    fun pluginDir(pluginId: String): File? {
        val dir = snapshots[pluginId]?.let { runCatching { JSONObject(it).optString("dir") }.getOrNull() }.orEmpty()
        return if (dir.isEmpty()) null else File(dir)
    }

    /**
     * Whether pluginId's permissions.network reaches host, as the engine's own
     * fetch decides it: the host itself, `*.domain` for hosts below it, `*`
     * for any. An unknown plugin reaches nothing.
     */
    fun networkAllows(pluginId: String, host: String): Boolean =
        networkReaches(networkPermissions[pluginId].orEmpty(), host)

    fun networkReaches(patterns: List<String>, host: String): Boolean {
        val h = host.trim().lowercase().removePrefix("[").removeSuffix("]")
        if (h.isEmpty()) return false
        return patterns.any { raw ->
            val p = raw.trim().lowercase().removePrefix("[").removeSuffix("]")
            p == "*" || p == h || (p.startsWith("*.") && h.endsWith(p.substring(1)))
        }
    }

    /** A removed plugin's permissions and snapshot forgotten. */
    fun forget(pluginId: String) {
        networkPermissions.remove(pluginId)
        pluginExports.remove(pluginId)
        pendingSwaps.remove(pluginId)
        snapshots.remove(pluginId)
    }

    private val reloads = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** pluginReloaded (a Go thread): remember the snapshot and tell the UI, never blocking. */
    fun onPluginReloaded(snapshotJson: String) {
        rememberSnapshot(snapshotJson)
        reloads.tryEmit(snapshotJson)
    }

    /** Streams reloaded PluginSnapshot JSON on the main thread until the caller is cancelled. */
    suspend fun watchPluginReloads(onSnapshotJson: (String) -> Unit) {
        withContext(Dispatchers.Main) {
            reloads.collect { onSnapshotJson(it) }
        }
    }
}

/** Marketplace searches and staged installs (by pendingId, until confirmed or discarded). */
internal class MarketStaging {
    suspend fun searchCommunity(query: String, page: Long): CallResult = callResult {
        withContext(Dispatchers.IO) {
            unwrap(NativeBridge.communitySearch(query, page.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()))
        }
    }

    suspend fun refreshCommunity(query: String, page: Long): CallResult = callResult {
        withContext(Dispatchers.IO) {
            unwrap(NativeBridge.communityRefresh(query, page.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()))
        }
    }

    suspend fun checkUpdate(pluginId: String): CallResult =
        callResult { withContext(Dispatchers.IO) { unwrap(NativeBridge.checkUpdate(pluginId)) } }

    suspend fun fetchRepo(repo: String): CallResult = callResult { stagePending { NativeBridge.fetchRepo(repo) } }

    suspend fun openLocal(path: String): CallResult = callResult { stagePending { NativeBridge.openLocal(path) } }

    /**
     * Runs a staging call. When the caller is cancelled after Go staged the
     * plugin (the JNI call itself can't be interrupted) the snapshot never
     * reaches anyone, so its `.installing-*` folder is discarded right away.
     */
    private suspend fun stagePending(stage: () -> String): String {
        var pendingId = ""
        try {
            return withContext(Dispatchers.IO) {
                val data = unwrap(stage())
                val snap = try { JSONObject(data) } catch (_: Exception) { null }
                pendingId = snap?.optString("pendingId").orEmpty()
                val pluginId = snap?.optString("id").orEmpty()
                rememberPending(pendingId, pluginId)
                data
            }
        } catch (e: CancellationException) {
            val id = pendingId
            if (id.isNotEmpty()) {
                withContext(NonCancellable + Dispatchers.IO) { discardPending(id) }
            }
            throw e
        }
    }

    /** The plugin id of each staged install, by pendingId (until confirmed or discarded). */
    private val pendingPlugins = ConcurrentHashMap<String, String>()

    internal fun rememberPending(pendingId: String, pluginId: String) {
        if (pendingId.isNotEmpty() && pluginId.isNotEmpty()) pendingPlugins[pendingId] = pluginId
    }

    fun discardPending(pendingId: String) {
        pendingPlugins.remove(pendingId)
        NativeBridge.discardPending(pendingId)
    }

    /** The plugin id a staged install replaces or adds (confirmInstall keeps it on failure). */
    fun pendingPluginOf(pendingId: String): String? = pendingPlugins[pendingId]

    fun forgetPending(pendingId: String) {
        pendingPlugins.remove(pendingId)
    }

    /** [BridgeCoordinator.resetSessionStateForTest]'s part: every staged install forgotten. */
    fun clearForTest() {
        pendingPlugins.clear()
    }
}

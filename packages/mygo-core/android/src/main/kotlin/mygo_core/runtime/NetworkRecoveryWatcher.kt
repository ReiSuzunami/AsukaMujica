package mygo_core.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.ProxyInfo
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Pure JVM-testable debouncer for Android default-network & HTTP proxy transitions:
 * - Ignores the initial baseline callback on registration.
 * - Throttles connection-pool flushes across bursts ([minIntervalMs]).
 * - NEVER throttles proxy updates, so a Wi-Fi -> 5G transition whose `onAvailable`
 *   and `onLinkPropertiesChanged` arrive milliseconds apart always updates Go's proxy.
 */
internal class NetworkChangeGate(private val minIntervalMs: Long = 1_000L) {
    data class Action(val flushPools: Boolean, val updateProxy: Boolean) {
        val any: Boolean get() = flushPools || updateProxy
    }

    private var hasNetwork = false
    private var lastNetworkKey = ""
    private var lastProxySig: String? = null
    private var lastFlushMs = Long.MIN_VALUE

    fun onNetworkAvailable(networkKey: String, proxySig: String, nowMs: Long): Action {
        if (!hasNetwork) {
            hasNetwork = true
            lastNetworkKey = networkKey
            if (lastProxySig == null) lastProxySig = proxySig
            return Action(flushPools = false, updateProxy = false)
        }
        val netChanged = networkKey != lastNetworkKey
        if (netChanged) lastNetworkKey = networkKey
        val proxyChanged = lastProxySig != proxySig
        lastProxySig = proxySig
        if (!netChanged && !proxyChanged) return Action(false, false)
        return Action(flushPools = allowFlush(nowMs), updateProxy = proxyChanged)
    }

    fun onProxyChanged(proxySig: String, nowMs: Long): Action {
        val prev = lastProxySig
        lastProxySig = proxySig
        if (prev == null || prev == proxySig) return Action(false, false)
        return Action(flushPools = allowFlush(nowMs), updateProxy = true)
    }

    private fun allowFlush(nowMs: Long): Boolean {
        if (lastFlushMs != Long.MIN_VALUE && (nowMs - lastFlushMs) < minIntervalMs) return false
        lastFlushMs = nowMs
        return true
    }
}

/**
 * Observes Android's default network and proxy transitions (Wi-Fi <-> 5G, VPN toggle,
 * Doze reconnect), reads the authoritative [ProxyInfo] directly from [ConnectivityManager]
 * / [LinkProperties] (never racing ActivityThread's System properties), updates Go's proxy
 * immediately, and flushes stale pooled HTTP/TLS sockets across OkHttp and Go's transport.
 */
internal object NetworkRecoveryWatcher {
    private const val TAG = "MyGoNetWatch"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = NetworkChangeGate()
    @Volatile private var installed = false

    private fun proxyFields(info: ProxyInfo?): Pair<String, Int> {
        val host = info?.host?.trim().orEmpty()
        val port = info?.port ?: -1
        return if (host.isNotEmpty() && port > 0) host to port else "" to -1
    }

    private fun proxySig(host: String, port: Int): String = if (host.isNotEmpty() && port > 0) "$host:$port" else ""

    fun install(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        synchronized(this) {
            if (installed) return
            val cm = runCatching {
                context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            }.getOrNull() ?: return
            val ok = runCatching {
                cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val (host, port) = proxyFields(runCatching { cm.defaultProxy }.getOrNull())
                        val action = gate.onNetworkAvailable(network.networkHandle.toString(), proxySig(host, port), SystemClock.uptimeMillis())
                        if (action.any) dispatchOnIo(action, host, port, "network_switch")
                    }

                    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                        val (host, port) = proxyFields(linkProperties.httpProxy)
                        val action = gate.onProxyChanged(proxySig(host, port), SystemClock.uptimeMillis())
                        if (action.any) dispatchOnIo(action, host, port, "proxy_change")
                    }
                })
                true
            }.onFailure {
                Log.w(TAG, "default network callback unavailable: ${it.javaClass.simpleName}")
            }.getOrDefault(false)
            if (ok) installed = true
        }
    }

    private fun dispatchOnIo(action: NetworkChangeGate.Action, host: String, port: Int, reason: String) {
        scope.launch {
            if (action.flushPools) HeadersStay.evictIdleConnections()
            BridgeCoordinator.onNetworkChanged(
                flushPools = action.flushPools,
                updateProxy = action.updateProxy,
                proxyHost = host,
                proxyPort = port,
            )
            Log.i(TAG, "network transition ($reason flush=${action.flushPools} proxy=${action.updateProxy})")
        }
    }
}

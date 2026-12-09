package mygo_core.listen

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mygo_core.CallResult
import mygo_core.runtime.BridgeCoordinator
import org.json.JSONObject

/**
 * On-demand Listen Together connection check: Go's `diagnose_server` (server, TURN relay, UDP)
 * on an IO thread, plus whether a VPN is active. Nothing keeps running afterwards. The report
 * holds states, codes and durations only: no address, URL, credential or room identifier.
 */
internal object ListenDiagnostics {
    suspend fun run(context: Context, signalUrl: String): CallResult = withContext(Dispatchers.IO) {
        val env = JSONObject(LtBridgeClient.diagnose(signalUrl.trim().ifEmpty { ListenController.DEFAULT_SIGNAL_URL }))
        if (!env.optBoolean("ok")) {
            return@withContext CallResult(false, env.optString("code", "unavailable").ifEmpty { "unavailable" },
                BridgeCoordinator.sanitizeMessage(env.optString("error")), "")
        }
        val report = env.optJSONObject("data") ?: JSONObject()
        CallResult(true, "", "", report.put("vpn", vpnActive(context)).toString())
    }

    private fun vpnActive(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }.getOrDefault(false)
}

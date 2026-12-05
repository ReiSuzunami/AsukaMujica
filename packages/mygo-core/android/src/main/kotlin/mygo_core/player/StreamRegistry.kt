package mygo_core.player

import android.net.Uri
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * What a virtual `ffmpeg -listen 1 http://127.0.0.1:<port>/` stands for: the
 * upstream it would have proxied, with the headers ffmpeg would have sent and
 * its -request_size (0: none), plus what its probe learned (the Content-Type
 * and the URL after redirects) for format detection.
 */
data class ResolvedStreamSpec(
    val pluginId: String,
    val url: String,
    val headers: Map<String, String>,
    val requestChunkBytes: Long,
    val contentType: String = "",
    val finalUrl: String = url,
)

/** A relay's identity: which plugin, under which session generation, on which loopback port. */
data class RelayKey(val pluginId: String, val sessionGen: Long, val port: Int)

/** One registration: [instanceId] is unique per process and required to remove it. */
data class RelayRegistration(val instanceId: Long, val key: RelayKey, val spec: ResolvedStreamSpec)

/**
 * (pluginId, sessionGen, port) -> upstream, registered by
 * mygo_core.runtime.VirtualSpawnManager once its probe succeeded, resolved by
 * the player instead of ever connecting to (or caching by) the loopback URL.
 *
 * A relay is only ever resolved for the plugin and session generation that
 * registered it: another plugin returning the same loopback URL, or a stale
 * session's playback, never reaches it. A second registration of a live key is
 * refused (as a second `-listen` on a bound port would be), never overwritten.
 */
object StreamRegistry {
    private val byKey = ConcurrentHashMap<RelayKey, RelayRegistration>()
    private val nextInstance = AtomicLong(1L)

    /** Registers spec; null when (pluginId, sessionGen, port) already has a live relay. */
    fun register(pluginId: String, sessionGen: Long, port: Int, spec: ResolvedStreamSpec): RelayRegistration? {
        val key = RelayKey(pluginId, sessionGen, port)
        val reg = RelayRegistration(nextInstance.getAndIncrement(), key, spec)
        return if (byKey.putIfAbsent(key, reg) == null) reg else null
    }

    /** Removes the registration [instanceId], if it is still the live one; whether it was. */
    fun unregister(instanceId: Long): Boolean {
        for ((k, v) in byKey) {
            if (v.instanceId == instanceId) return byKey.remove(k, v)
        }
        return false
    }

    /** Removes every relay of pluginId under sessionGen (an identity change, a stopped session). */
    fun unregisterByPluginSession(pluginId: String, sessionGen: Long): List<RelayRegistration> =
        removeWhere { it.pluginId == pluginId && it.sessionGen == sessionGen }

    /** Removes every relay of pluginId (the plugin was removed). */
    fun unregisterByPlugin(pluginId: String): List<RelayRegistration> = removeWhere { it.pluginId == pluginId }

    private fun removeWhere(match: (RelayKey) -> Boolean): List<RelayRegistration> {
        val out = ArrayList<RelayRegistration>()
        for ((k, v) in byKey) {
            if (match(k) && byKey.remove(k, v)) out += v
        }
        return out
    }

    /** The loopback port of url when it is http://127.0.0.1|localhost|[::1]:<port>/..., else null. */
    fun loopbackPort(url: String): Int? {
        val u = url.trim().toHttpUrlOrNull() ?: return null
        if (u.scheme != "http") return null
        val host = u.host.lowercase()
        if (host != "127.0.0.1" && host != "localhost" && host != "::1") return null
        return u.port.takeIf { it in 1..65535 }
    }

    fun loopbackPort(uri: Uri): Int? = loopbackPort(uri.toString())

    fun resolve(pluginId: String, sessionGen: Long, port: Int): RelayRegistration? =
        byKey[RelayKey(pluginId, sessionGen, port)]

    /** The relay for a loopback url, when that plugin registered one under that session generation. */
    fun resolve(pluginId: String, sessionGen: Long, url: String): RelayRegistration? =
        loopbackPort(url)?.let { resolve(pluginId, sessionGen, it) }
}

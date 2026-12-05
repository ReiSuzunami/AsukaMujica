package mygo_core.runtime

import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import mygo_core.player.RelayRegistration
import mygo_core.player.ResolvedStreamSpec
import mygo_core.player.StreamRegistry
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

/**
 * host.spawn on Android, "L1": a socketless virtual `ffmpeg` for the one shape
 * plugins use it for — `ffmpeg ... -i <upstream> ... -listen 1
 * http://127.0.0.1:<port>/`, a local HTTP relay of an upstream stream.
 *
 * Nothing listens on the port. The virtual process probes the upstream with
 * the same User-Agent/-headers ffmpeg would send; on HTTP 200/206 it registers
 * port -> upstream in [StreamRegistry] and prints ffmpeg's "Input #0" line, so
 * the plugin returns its loopback URL and the player streams the upstream
 * directly (no socket, no transcoding). On failure it prints the HTTP error and
 * exits 1, as ffmpeg would, so the plugin's own fallback runs.
 *
 * The probe is the one request Android makes on a plugin's behalf to a URL the
 * plugin chose, so it is held to the plugin's own reach: a loopback, private
 * or link-local target (checked on every redirect hop, by name and by the
 * address actually connected to) is only probed when the plugin's
 * permissions.network covers that host (a self-hosted LAN server); public
 * CDNs are unaffected. ffmpeg -headers can't set Host / Content-Length /
 * Transfer-Encoding. The probe has 20 s from submission (queue wait included)
 * and spawnKill cancels it, queued or in flight.
 *
 * Probes (`-version`, `-h protocol=http`, `-protocols`) answer synthetic
 * capability text. Anything else is "not available on Android". This is an
 * Android playback adapter for recognized `ffmpeg -listen` streams, not a
 * general-purpose ffmpeg.
 */
object VirtualSpawnManager {
    private const val TAG = "MyGoVirtualSpawn"
    private const val VERSION_LINE =
        "ffmpeg version 7.1-android-passthrough Copyright (c) 2000-2024 the FFmpeg developers"

    private val processes = ConcurrentHashMap<String, VirtualProcess>()
    private val nextPid = AtomicInteger(40_000)
    private val nextHandle = AtomicInteger(1)

    private val workers: ScheduledExecutorService = Executors.newScheduledThreadPool(2, object : ThreadFactory {
        private val n = AtomicInteger()
        override fun newThread(r: Runnable) = Thread(r, "mygo-vffmpeg-${n.incrementAndGet()}").apply { isDaemon = true }
    })

    private const val PROBE_DEADLINE_MS = 20_000L

    /** Header names ffmpeg -headers may not set: they route or frame the request. */
    private val FORBIDDEN_HEADERS = setOf("host", "content-length", "transfer-encoding")

    private val probeClient by lazy {
        HeadersStay.client.newBuilder().callTimeout(PROBE_DEADLINE_MS, TimeUnit.MILLISECONDS).build()
    }

    fun handle(op: String, payload: JSONObject): String {
        if (op == "spawnStart") return start(payload)
        val handle = payload.optString("handle")
        val p = processes[handle] ?: return NativeBridge.errorJson("no such process: $handle")
        return when (op) {
            "spawnWrite" -> ok() // ffmpeg's stdin ("q" to quit) is not used by -listen relays.
            "spawnCloseStdin" -> ok()
            "spawnReadLine" -> {
                val line = p.readLine()
                JSONObject().put("ok", true).put("eof", line == null).put("line", line ?: "").toString()
            }
            "spawnWait" -> JSONObject().put("ok", true).put("code", p.waitFor()).toString()
            "spawnKill" -> {
                p.finish(255)
                ok()
            }
            "spawnErrorOutput" -> JSONObject().put("ok", true).put("text", p.errorOutput()).toString()
            "spawnRelease" -> {
                // Go is done with the handle (it snapshotted errorOutput first).
                p.finish(255)
                processes.remove(handle, p)
                ok()
            }
            else -> NativeBridge.errorJson("unknown spawn op: $op")
        }
    }

    private fun ok() = """{"ok":true}"""

    /** ffmpeg, /opt/homebrew/bin/ffmpeg, C:\...\ffmpeg.exe -> ffmpeg */
    fun normalizeCommand(command: String): String =
        command.trim().substringAfterLast('/').substringAfterLast('\\').lowercase().removeSuffix(".exe")

    private fun start(payload: JSONObject): String {
        val command = payload.optString("command")
        val args = payload.optJSONArray("args").toStringList()
        val pluginId = payload.optString("pluginId")
        if (normalizeCommand(command) != "ffmpeg") {
            return NativeBridge.errorJson("$command is not available on Android")
        }

        val proc: VirtualProcess = when {
            "-version" in args -> newProcess(pluginId).also {
                it.printStdout(versionText())
                it.finish(0)
            }
            isHelpFor(args, "protocol=http") || isHelpFor(args, "protocol=https") -> newProcess(pluginId).also {
                it.printStdout(httpHelpText())
                it.finish(0)
            }
            "-protocols" in args -> newProcess(pluginId).also {
                it.printStdout("Supported file protocols:\nInput:\n  http\n  https\nOutput:\n  http\n")
                it.finish(0)
            }
            else -> {
                val spec = parseStream(args)
                    ?: return NativeBridge.errorJson(
                        "$command is not available on Android (only `-i <url> -listen 1 http://127.0.0.1:<port>/` relays are)",
                    )
                forbiddenHeader(spec.headers)?.let {
                    return NativeBridge.errorJson("ffmpeg -headers may not set $it")
                }
                val deadline = SystemClock.elapsedRealtime() + PROBE_DEADLINE_MS
                // The relay belongs to the session generation it was started under.
                val sessionGen = BridgeCoordinator.sessionGen(pluginId)
                newProcess(pluginId).also { p ->
                    p.setProbe(workers.submit { probe(p, pluginId, sessionGen, spec, deadline) })
                }
            }
        }
        return JSONObject().put("ok", true).put("handle", proc.handle).put("pid", proc.pid).toString()
    }

    private fun newProcess(pluginId: String): VirtualProcess {
        val p = VirtualProcess("vproc-${nextHandle.getAndIncrement()}", nextPid.getAndIncrement(), pluginId)
        processes[p.handle] = p
        return p
    }

    private fun isHelpFor(args: List<String>, topic: String): Boolean {
        val i = args.indexOfFirst { it == "-h" || it == "-help" || it == "--help" }
        return i >= 0 && args.getOrNull(i + 1)?.lowercase() == topic
    }

    data class StreamArgs(
        val input: String,
        val port: Int,
        val userAgent: String?,
        val headers: Map<String, String>,
        val requestSize: Long,
    )

    /** The relay shape, or null. Public for unit tests. */
    fun parseStream(args: List<String>): StreamArgs? {
        var input: String? = null
        var userAgent: String? = null
        var referer: String? = null
        var listen = false
        var requestSize = 0L
        val headers = LinkedHashMap<String, String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            val v = args.getOrNull(i + 1)
            when (a) {
                "-i" -> { input = v; i++ }
                "-user_agent", "-user-agent" -> { userAgent = v; i++ }
                "-referer" -> { referer = v; i++ }
                "-headers" -> { v?.let { headers.putAll(parseHeaderBlock(it)) }; i++ }
                "-request_size" -> { requestSize = v?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L; i++ }
                "-listen" -> { listen = v == "1" || v == "2"; i++ }
            }
            i++
        }
        val output = args.lastOrNull() ?: return null
        val port = StreamRegistry.loopbackPort(output) ?: return null
        val src = input ?: return null
        if (!listen || src == output) return null
        if (!src.startsWith("http://") && !src.startsWith("https://")) return null
        if (referer != null && headers.keys.none { it.equals("Referer", true) }) headers["Referer"] = referer
        return StreamArgs(src, port, userAgent, headers, requestSize)
    }

    /** The first routing / framing header name in headers, or null. */
    fun forbiddenHeader(headers: Map<String, String>): String? =
        headers.keys.firstOrNull { it.trim().lowercase() in FORBIDDEN_HEADERS }

    /** ffmpeg's -headers: "Name: value" lines, CRLF (or LF) separated. */
    fun parseHeaderBlock(block: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (line in block.split("\r\n", "\n")) {
            val c = line.indexOf(':')
            if (c <= 0) continue
            val name = line.substring(0, c).trim()
            val value = line.substring(c + 1).trim()
            if (name.isNotEmpty()) out[name] = value
        }
        return out
    }

    private fun probe(p: VirtualProcess, pluginId: String, sessionGen: Long, s: StreamArgs, deadline: Long) {
        if (p.exited) return
        val url = s.input.toHttpUrlOrNull()
        if (url == null) {
            p.printStderr("${s.input}: Invalid argument\n")
            p.finish(1)
            return
        }
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0L) {
            p.printStderr("${s.input}: Connection timed out (probe deadline passed while queued)\n")
            p.finish(1)
            return
        }
        targetRefusal(pluginId, url.host, null)?.let {
            p.printStderr("${s.input}: $it\n")
            p.finish(1)
            return
        }
        val headers = LinkedHashMap(s.headers)
        s.userAgent?.let { ua -> headers.keys.filter { it.equals("User-Agent", true) }.forEach(headers::remove); headers["User-Agent"] = ua }
        val probeHeaders = LinkedHashMap(headers).apply {
            keys.filter { it.equals("Range", true) }.forEach(::remove)
            put("Range", "bytes=0-1")
        }
        val client = probeClient.newBuilder()
            .addInterceptor(TargetGuard(pluginId))
            .addNetworkInterceptor(ConnectedTargetGuard(pluginId))
            .build()
        val call = client.newCall(HeadersStay.get(url, probeHeaders))
        call.timeout().timeout(remaining, TimeUnit.MILLISECONDS)
        if (!p.setCall(call)) return // killed meanwhile
        try {
            call.execute().use { res ->
                if (res.code == 200 || res.code == 206) {
                    if (p.exited || BridgeCoordinator.sessionGen(pluginId) != sessionGen) {
                        p.finish(1)
                        return
                    }
                    val spec = ResolvedStreamSpec(
                        pluginId = pluginId,
                        url = s.input,
                        headers = headers,
                        requestChunkBytes = s.requestSize,
                        contentType = res.header("Content-Type").orEmpty(),
                        finalUrl = res.request.url.toString(),
                    )
                    val reg = StreamRegistry.register(pluginId, sessionGen, s.port, spec)
                    if (reg == null) {
                        p.printStderr("[http @ 0x0] bind: Address already in use\nhttp://127.0.0.1:${s.port}/: Address already in use\n")
                        p.finish(1)
                        return
                    }
                    p.attachRelay(reg)
                    // Dekker check with commitIdentityChange (which increments sessionGen before sweeping):
                    // killed or session expired meanwhile -> unregister immediately, zero leaked relays.
                    if (p.exited || BridgeCoordinator.sessionGen(pluginId) != sessionGen) {
                        StreamRegistry.unregister(reg.instanceId)
                        p.finish(1)
                        return
                    }
                    p.printStderr(
                        "Input #0, android-passthrough, from '${s.input}':\n" +
                            "  Duration: N/A, start: 0.000000, bitrate: N/A\n" +
                            "Output #0, passthrough, to 'http://127.0.0.1:${s.port}/':\n",
                    )
                    // Alive (relaying, as far as the plugin knows) until killed or released.
                } else {
                    val reason = statusText(res.code)
                    p.printStderr("[http @ 0x0] HTTP error ${res.code} $reason\n${s.input}: Server returned $reason\n")
                    p.finish(1)
                }
            }
        } catch (e: IOException) {
            if (p.exited) return
            val safeReason = BridgeCoordinator.sanitizeMessage(e.message ?: e.javaClass.simpleName)
            Log.i(TAG, "probe of ${url.host} failed: $safeReason")
            p.printStderr("${s.input}: Input/output error ($safeReason)\n")
            p.finish(1)
        }
    }

    /** Why the probe may not reach host (connected to address, when known), or null when it may. */
    fun targetRefusal(pluginId: String, host: String, address: InetAddress?): String? {
        val private = isPrivateHost(host) || (address != null && isPrivateAddress(address))
        if (!private || BridgeCoordinator.networkAllows(pluginId, host)) return null
        return "Permission denied: $host is a local or private address not covered by the plugin's permissions.network"
    }

    /** Every hop (redirects included) by its URL, before it is connected. */
    private class TargetGuard(private val pluginId: String) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val host = chain.request().url.host
            targetRefusal(pluginId, host, null)?.let { throw IOException(it) }
            return chain.proceed(chain.request())
        }
    }

    /**
     * Every hop by the address actually connected to (DNS answers, pooled
     * connections), before a byte of the request is sent. Behind a proxy the
     * proxy resolves the name, so only the URL's host can be judged.
     */
    private class ConnectedTargetGuard(private val pluginId: String) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val route = chain.connection()?.route()
            val address = if (route != null && route.proxy.type() == Proxy.Type.DIRECT) {
                route.socketAddress.address
            } else {
                null
            }
            targetRefusal(pluginId, chain.request().url.host, address)?.let { throw IOException(it) }
            return chain.proceed(chain.request())
        }
    }

    /** localhost (and *.localhost) or a private / loopback / link-local IP literal. */
    fun isPrivateHost(host: String): Boolean {
        val h = host.trim().lowercase().removePrefix("[").removeSuffix("]").removeSuffix(".")
        if (h == "localhost" || h.endsWith(".localhost")) return true
        val literal = h.contains(':') || IPV4_LITERAL.matches(h)
        if (!literal) return false
        return try {
            isPrivateAddress(InetAddress.getByName(h)) // a literal: no DNS lookup
        } catch (_: Exception) {
            true // unparseable literal: refuse
        }
    }

    private val IPV4_LITERAL = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    /**
     * 0.0.0.0/8, 127.0.0.0/8, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16,
     * 169.254.0.0/16, ::, ::1, fc00::/7, fe80::/10 (IPv4-mapped IPv6 as IPv4).
     */
    fun isPrivateAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress) return true
        val b = address.address
        if (address is Inet4Address) {
            val a0 = b[0].toInt() and 0xff
            val a1 = b[1].toInt() and 0xff
            return a0 == 0 || a0 == 10 || a0 == 127 ||
                (a0 == 172 && a1 in 16..31) ||
                (a0 == 192 && a1 == 168) ||
                (a0 == 169 && a1 == 254)
        }
        if (address is Inet6Address) {
            val first = b[0].toInt() and 0xff
            if (first and 0xfe == 0xfc) return true // fc00::/7
            if (first == 0xfe && (b[1].toInt() and 0xc0) == 0x80) return true // fe80::/10
            // ::ffff:a.b.c.d that wasn't folded to Inet4Address.
            if (b.take(10).all { it.toInt() == 0 } && (b[10].toInt() and 0xff) == 0xff && (b[11].toInt() and 0xff) == 0xff) {
                return isPrivateAddress(InetAddress.getByAddress(b.copyOfRange(12, 16)))
            }
        }
        return false
    }

    /**
     * The player left the tracks these relays served (or their session
     * generation / plugin ended): drop the mappings and end their virtual
     * processes, as a real `-listen 1` ffmpeg ends after its client is gone.
     */
    fun releaseRelays(regs: List<RelayRegistration>) {
        for (reg in regs) releaseRelay(reg.instanceId)
    }

    fun releaseRelay(instanceId: Long) {
        StreamRegistry.unregister(instanceId)
        processes.values.firstOrNull { it.relayInstanceId == instanceId }?.finish(0)
    }

    private fun statusText(code: Int): String = when (code) {
        400 -> "400 Bad Request"
        401 -> "401 Unauthorized (authorization failed)"
        403 -> "403 Forbidden (access denied)"
        404 -> "404 Not Found"
        in 400..499 -> "4XX Client Error, but not one of 40{0,1,3,4}"
        in 500..599 -> "5XX Server Error reply"
        else -> "$code Unexpected reply"
    }

    private fun versionText() = """
        $VERSION_LINE
        built with Android NDK (AsukaMujica virtual ffmpeg: -listen passthrough relays only)
        configuration: --enable-network --enable-protocol=http,https,tls --disable-encoders
        libavutil      59. 39.100 / 59. 39.100
        libavformat    61.  7.100 / 61.  7.100
    """.trimIndent() + "\n"

    private fun httpHelpText() = """
        $VERSION_LINE
        http AVOptions:
          -seekable          <boolean>    .D......... control seekability of connection (default auto)
          -headers           <string>     ED......... set custom HTTP headers, can override built in default headers
          -content_type      <string>     ED......... set a specific content type for the POST messages
          -user_agent        <string>     .D......... override User-Agent header (default "Lavf/61.7.100")
          -referer           <string>     .D......... override referer header
          -multiple_requests <boolean>    ED......... use persistent connections (default false)
          -request_size      <int64>      .D......... size of requested chunks (from 0 to I64_MAX) (default 0)
          -reconnect         <boolean>    .D......... auto reconnect after disconnect before EOF (default false)
          -listen            <int>        ED......... listen on HTTP (from 0 to 2) (default 0)
    """.trimIndent() + "\n"

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return List(length()) { optString(it) }
    }

    internal fun scheduleForget(p: VirtualProcess) {
        // Keep it a while for late errorOutput()/wait() calls, then drop it.
        workers.schedule({ processes.remove(p.handle, p) }, 5, TimeUnit.MINUTES)
    }
}

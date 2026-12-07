package mygo_core.runtime

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * "Headers stay": the credentials set on a request (a plugin's requestHeaders,
 * a stream's headers, ffmpeg's -headers) belong to the site of the URL they
 * were set for. [client] has OkHttp's automatic redirects off; its interceptor
 * follows up to [MAX_REDIRECTS] hops itself under one policy, shared with Go's
 * plugin fetch and music.HeadersStay (docs/ARCHITECTURE.md §3.1):
 *
 * - the same host or a subdomain of it, on the same port (a default-port
 *   http -> https upgrade included): every header stays;
 * - another site or another port: credential headers ([isCredentialHeader]) are dropped;
 *   Referer, Origin, User-Agent, Range, Content-Type... stay;
 * - an https -> http downgrade (even on the same host): credential headers
 *   and Referer are dropped.
 *
 * Once dropped they stay dropped for the rest of the chain. Requests a player
 * makes on its own (HLS/DASH manifests, segments, keys) don't come through a
 * redirect: the player's resolver applies the same policy per URL (see
 * mygo_core.player.StreamDataSources).
 */
object HeadersStay {
    const val MAX_REDIRECTS = 10

    @Volatile private var clientInitialized = false

    /** The process-wide client: one connection pool, redirects followed by [Redirects]. */
    val client: OkHttpClient by lazy {
        clientInitialized = true
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(Redirects())
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /** Drops idle keep-alive sockets after network transitions so streams never hang on dead routes. */
    fun evictIdleConnections() {
        if (clientInitialized) runCatching { client.connectionPool.evictAll() }
    }

    private val CREDENTIAL_NAMES = setOf("cookie", "authorization", "proxy-authorization")
    private val CREDENTIAL_PARTS = listOf("auth", "token", "key", "secret", "session")

    /** Cookie, Authorization, Proxy-Authorization, or a custom header naming auth/token/key/secret/session. */
    fun isCredentialHeader(name: String): Boolean {
        val n = name.lowercase()
        return n in CREDENTIAL_NAMES || CREDENTIAL_PARTS.any { it in n }
    }

    private fun isIpLiteral(host: String): Boolean = ':' in host || host.all { it.isDigit() || it == '.' }

    private fun isDefaultPort(u: HttpUrl): Boolean =
        (u.isHttps && u.port == 443) || (!u.isHttps && u.port == 80)

    /** target's host is origin's, or (neither an IP literal) a subdomain of it, ignoring port. */
    fun sameHostOrSubdomainIgnorePort(origin: HttpUrl, target: HttpUrl): Boolean {
        val o = origin.host.lowercase()
        val t = target.host.lowercase()
        return o == t || (!isIpLiteral(o) && !isIpLiteral(t) && t.endsWith(".$o"))
    }

    /**
     * target is on origin's effective port (or both on their scheme's default
     * port: an http -> https upgrade) and its host is origin's, or (neither an
     * IP literal) a subdomain of it; case-insensitive. Go's rule exactly.
     */
    fun sameHostOrSubdomain(origin: HttpUrl, target: HttpUrl): Boolean {
        if (origin.port != target.port && !(isDefaultPort(origin) && isDefaultPort(target))) return false
        return sameHostOrSubdomainIgnorePort(origin, target)
    }

    fun isDowngrade(from: HttpUrl, to: HttpUrl): Boolean = from.isHttps && !to.isHttps

    fun withoutCredentials(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { !isCredentialHeader(it) }

    fun withoutCredentialsAndReferer(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { !isCredentialHeader(it) && !it.equals("referer", ignoreCase = true) }

    /**
     * The request of a redirect hop from [request] (whose chain started at
     * [origin]) to [next] after a [code] response: 303 (and 301/302 after a
     * POST, as browsers do) become a GET; its headers follow the policy above.
     */
    fun redirectRequest(request: Request, origin: HttpUrl, next: HttpUrl, code: Int): Request {
        val b = request.newBuilder().url(next)
        if (code == 303 || ((code == 301 || code == 302) && request.method == "POST")) {
            b.method("GET", null).removeHeader("Content-Type").removeHeader("Content-Length")
        }
        val drop: ((String) -> Boolean)? = when {
            isDowngrade(origin, next) || isDowngrade(request.url, next) ->
                { name -> isCredentialHeader(name) || name.equals("referer", ignoreCase = true) }
            sameHostOrSubdomain(origin, next) -> null
            else -> ::isCredentialHeader
        }
        if (drop != null) {
            for (name in request.headers.names()) if (drop(name)) b.removeHeader(name)
        }
        return b.build()
    }

    private class Redirects : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val origin = chain.request().url
            var request = chain.request()
            var response = chain.proceed(request)
            var hops = 0
            while (response.isRedirect) {
                if (hops >= MAX_REDIRECTS) {
                    response.close()
                    throw IOException("too many redirects (> $MAX_REDIRECTS) from ${origin.host}")
                }
                val location = response.header("Location") ?: break
                val next = request.url.resolve(location) ?: break
                val code = response.code
                response.close()
                request = redirectRequest(request, origin, next, code)
                response = chain.proceed(request)
                hops++
            }
            return response
        }
    }

    // ---- marketplace (public) avatars -------------------------------------------

    /**
     * The client for public marketplace/community avatars (no plugin, so no
     * credentials): [client]'s pool and timeouts, with redirects restricted to
     * HTTPS-only hops (refusing plain-http starts and https -> http downgrades,
     * while allowing HTTPS CDN redirects used by public or custom GitHub mirrors).
     * Plugin artwork keeps [client].
     */
    val marketplaceArtworkClient: OkHttpClient by lazy {
        client.newBuilder()
            .apply { interceptors().removeAll { it is Redirects } }
            .addInterceptor(MarketplaceAvatarRedirects())
            .build()
    }

    private class MarketplaceAvatarRedirects : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val origin = chain.request().url
            if (!origin.isHttps) throw IOException("marketplace artwork must be https")
            var request = chain.request()
            var response = chain.proceed(request)
            var hops = 0
            while (response.isRedirect) {
                if (hops >= MAX_REDIRECTS) {
                    response.close()
                    throw IOException("too many redirects (> $MAX_REDIRECTS) from ${origin.host}")
                }
                val location = response.header("Location")
                val next = location?.let { request.url.resolve(it) }
                val code = response.code
                response.close()
                if (next == null) throw IOException("marketplace artwork redirect without a usable Location")
                if (!next.isHttps) {
                    throw IOException("marketplace artwork redirect refused (${next.scheme}://${next.host})")
                }
                request = redirectRequest(request, origin, next, code)
                response = chain.proceed(request)
                hops++
            }
            return response
        }
    }

    /** A GET of [url] with [headers] (invalid names/values are skipped, not fatal). */
    fun get(url: HttpUrl, headers: Map<String, String>): Request {
        val b = Request.Builder().url(url).get()
        for ((k, v) in headers) {
            try {
                b.header(k, v)
            } catch (_: IllegalArgumentException) {
                // A header OkHttp refuses (non-ASCII, control chars): drop it.
            }
        }
        return b.build()
    }
}

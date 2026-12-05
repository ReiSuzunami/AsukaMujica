package mygo_core

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import mygo_core.runtime.HeadersStay
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadersStayTest {
    /** A request carrying credentials (standard and custom) and the headers that may travel. */
    private fun credentialed(url: String): Request = Request.Builder().url(url)
        .header("Cookie", "MUSIC_U=secret")
        .header("Authorization", "Bearer t0ken")
        .header("X-Auth-Token", "xt")
        .header("X-Api-Key", "ak")
        .header("X-Session-Id", "si")
        .header("X-Plugin-Sign", "sig")
        .header("Referer", "https://music.example.com/")
        .header("Origin", "https://music.example.com")
        .header("User-Agent", "ua")
        .header("Range", "bytes=0-")
        .build()

    private fun hop(from: String, to: String, code: Int = 302): Request {
        val req = credentialed(from)
        return HeadersStay.redirectRequest(req, req.url, to.toHttpUrl(), code)
    }

    private fun assertNoCredentials(r: Request) {
        for (name in listOf("Cookie", "Authorization", "X-Auth-Token", "X-Api-Key", "X-Session-Id")) {
            assertNull(name, r.header(name))
        }
    }

    /** Cross-site: credentials go, Referer / Origin / User-Agent / Range and non-credential custom headers stay. */
    private fun assertCrossSite(r: Request) {
        assertNoCredentials(r)
        assertEquals("https://music.example.com/", r.header("Referer"))
        assertEquals("https://music.example.com", r.header("Origin"))
        assertEquals("sig", r.header("X-Plugin-Sign"))
        assertEquals("ua", r.header("User-Agent"))
        assertEquals("bytes=0-", r.header("Range"))
    }

    /** Downgrade: credentials and Referer go. */
    private fun assertDowngraded(r: Request) {
        assertNoCredentials(r)
        assertNull(r.header("Referer"))
        assertEquals("ua", r.header("User-Agent"))
        assertEquals("bytes=0-", r.header("Range"))
    }

    private fun assertKept(r: Request) {
        assertEquals("MUSIC_U=secret", r.header("Cookie"))
        assertEquals("Bearer t0ken", r.header("Authorization"))
        assertEquals("xt", r.header("X-Auth-Token"))
        assertEquals("ak", r.header("X-Api-Key"))
        assertEquals("https://music.example.com/", r.header("Referer"))
        assertEquals("ua", r.header("User-Agent"))
    }

    @Test
    fun sameHostRedirectKeepsEveryHeader() {
        assertKept(hop("https://music.example.com/a", "https://music.example.com/b?x=1"))
        assertKept(hop("https://music.example.com/a", "https://MUSIC.example.com:443/b"))
        assertKept(hop("http://music.example.com/a", "http://music.example.com:80/b"))
        // The same custom port of the same host (a self-hosted server).
        assertKept(hop("https://nas.local:4533/a", "https://nas.local:4533/b"))
    }

    @Test
    fun anotherPortOfTheSameHostIsAnotherSite() {
        assertCrossSite(hop("https://example.com/a", "https://example.com:8443/b"))
        assertCrossSite(hop("https://example.com:443/a", "https://example.com:8443/b"))
        assertCrossSite(hop("http://nas.local:4533/a", "http://nas.local:4534/b"))
        assertCrossSite(hop("https://example.com:8443/a", "https://cdn.example.com/b"))
        // An upgrade from a custom http port is no default-port upgrade.
        assertCrossSite(hop("http://example.com:8080/a", "https://example.com/b"))
        assertFalse(HeadersStay.sameHostOrSubdomain("https://a.com/".toHttpUrl(), "https://a.com:8443/".toHttpUrl()))
        assertTrue(HeadersStay.sameHostOrSubdomain("http://a.com/".toHttpUrl(), "https://a.com/".toHttpUrl()))
    }

    @Test
    fun subdomainRedirectKeepsHeaders() {
        assertKept(hop("https://example.com/a", "https://cdn.example.com/b"))
        assertKept(hop("https://example.com/a", "https://a.b.EXAMPLE.com/b"))
        assertKept(hop("https://example.com:8443/a", "https://cdn.example.com:8443/b"))
        assertKept(hop("https://nas.local:4533/a", "https://sub.nas.local:4533/b"))
    }

    @Test
    fun sameHostHttpToHttpsUpgradeKeepsCredentials() {
        assertKept(hop("http://example.com/a", "https://example.com/b"))
        assertKept(hop("http://example.com:80/a", "https://example.com:443/b"))
        assertKept(hop("http://a.com/a", "https://a.com/b"))
    }

    @Test
    fun crossSiteRedirectStripsOnlyCredentials() {
        assertCrossSite(hop("https://music.example.com/a", "https://cdn.other.net/b"))
        // A parent domain, a sibling subdomain and lookalikes are other sites.
        assertCrossSite(hop("https://cdn.example.com/a", "https://example.com/b"))
        assertCrossSite(hop("https://a.example.com/a", "https://b.example.com/b"))
        assertCrossSite(hop("https://example.com/a", "https://evilexample.com/b"))
        assertCrossSite(hop("https://example.com/a", "https://example.com.evil.net/b"))
        // An http -> https move to another host is cross-site, not an upgrade.
        assertCrossSite(hop("http://example.com/a", "https://cdn.other.net/b"))
    }

    @Test
    fun ipLiteralsNeverMatchAsSubdomains() {
        assertKept(hop("http://10.0.0.2:4533/a", "http://10.0.0.2:4533/b"))
        assertCrossSite(hop("http://0.0.2/a", "http://10.0.0.2/b"))
        assertCrossSite(hop("http://[::1]:8080/a", "http://[::2]:8080/b"))
        assertFalse(HeadersStay.sameHostOrSubdomain("http://0.0.2/".toHttpUrl(), "http://10.0.0.2/".toHttpUrl()))
    }

    @Test
    fun httpsToHttpDowngradeStripsCredentialsAndReferer() {
        assertDowngraded(hop("https://example.com/a", "http://example.com/b"))
        assertDowngraded(hop("https://example.com/a", "http://cdn.example.com/b"))
        assertDowngraded(hop("https://example.com/a", "http://other.net/b"))
        // A downgrade of the previous hop counts too (origin http, hop https -> http).
        val first = credentialed("http://example.com/a")
        val up = HeadersStay.redirectRequest(first, first.url, "https://example.com/b".toHttpUrl(), 302)
        assertKept(up)
        assertDowngraded(HeadersStay.redirectRequest(up, first.url, "http://example.com/c".toHttpUrl(), 302))
    }

    @Test
    fun strippedCredentialsStayDroppedWhenTheChainReturnsToTheOrigin() {
        val first = credentialed("https://music.example.com/a")
        val off = HeadersStay.redirectRequest(first, first.url, "https://cdn.other.net/x".toHttpUrl(), 302)
        val back = HeadersStay.redirectRequest(off, first.url, "https://music.example.com/c".toHttpUrl(), 302)
        assertCrossSite(back)
    }

    @Test
    fun seeOtherAndPostRedirectsBecomeGet() {
        val post = Request.Builder().url("https://example.com/a")
            .post("x".toRequestBody())
            .header("Content-Type", "text/plain")
            .build()
        val r = HeadersStay.redirectRequest(post, post.url, "https://example.com/b".toHttpUrl(), 302)
        assertEquals("GET", r.method)
        assertNull(r.header("Content-Type"))
        val see = HeadersStay.redirectRequest(credentialed("https://example.com/a"), "https://example.com/a".toHttpUrl(), "https://example.com/b".toHttpUrl(), 303)
        assertEquals("GET", see.method)
        // A cross-site GET keeps its Content-Type.
        val typed = Request.Builder().url("https://example.com/a").header("Content-Type", "application/json").build()
        assertEquals("application/json", HeadersStay.redirectRequest(typed, typed.url, "https://other.net/b".toHttpUrl(), 307).header("Content-Type"))
    }

    @Test
    fun credentialHeaderNames() {
        for (n in listOf("Cookie", "authorization", "Proxy-Authorization", "X-Auth-Token", "X-CSRF-Token", "X-Api-Key", "Client-Secret", "X-Session", "Sessionid")) {
            assertTrue(n, HeadersStay.isCredentialHeader(n))
        }
        for (n in listOf("Referer", "Origin", "User-Agent", "Range", "Content-Type", "Accept", "X-Plugin-Sign", "Icy-MetaData")) {
            assertFalse(n, HeadersStay.isCredentialHeader(n))
        }
        val h = mapOf("Cookie" to "c", "Referer" to "r", "User-Agent" to "u", "X-Token" to "t")
        assertEquals(mapOf("Referer" to "r", "User-Agent" to "u"), HeadersStay.withoutCredentials(h))
        assertEquals(mapOf("User-Agent" to "u"), HeadersStay.withoutCredentialsAndReferer(h))
        assertTrue(HeadersStay.isDowngrade("https://a.com/".toHttpUrl(), "http://a.com/".toHttpUrl()))
        assertFalse(HeadersStay.isDowngrade("http://a.com/".toHttpUrl(), "https://a.com/".toHttpUrl()))
    }

    // ---- the real client's redirects, end to end (127.0.0.1 and localhost are two hosts) ----

    /**
     * A minimal loopback HTTP server (one connection at a time, Connection:
     * close): /same -> /end on its own host, /cross -> localhost, /port ->
     * 127.0.0.1 on [Loopback.otherPort]; /end
     * records its request's headers (lower-case names) by its "via".
     */
    private class Loopback : AutoCloseable {
        val seen = ConcurrentHashMap<String, Map<String, String>>()
        /** Where /port redirects: the same host (127.0.0.1) on another server's port. */
        @Volatile var otherPort = 0
        private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort
        private val thread = Thread {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                socket.use { serve(it) }
            }
        }.apply {
            isDaemon = true
            start()
        }

        private fun serve(socket: Socket) {
            val reader = socket.getInputStream().bufferedReader()
            val target = reader.readLine()?.split(' ')?.getOrNull(1) ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':').trim()
            }
            val path = target.substringBefore('?')
            val location = when (path) {
                "/same" -> "/end?via=same"
                "/cross" -> "http://localhost:$port/end?via=cross"
                "/port" -> "http://127.0.0.1:$otherPort/end?via=port"
                else -> null
            }
            val status = if (location != null) {
                "302 Found\r\nLocation: $location"
            } else {
                seen[target.substringAfter("via=", "")] = headers
                "204 No Content"
            }
            socket.getOutputStream().apply {
                write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
        }

        override fun close() {
            server.close()
            thread.join(2_000)
        }
    }

    @Test
    fun clientFollowsRedirectsWithThePolicyEndToEnd() {
        Loopback().use { srv ->
            for (path in listOf("same", "cross")) {
                val url = "http://127.0.0.1:${srv.port}/$path".toHttpUrl()
                HeadersStay.client.newCall(credentialed(url.toString())).execute().use { assertEquals(204, it.code) }
            }
            val same = srv.seen.getValue("same")
            assertEquals("MUSIC_U=secret", same["cookie"])
            assertEquals("Bearer t0ken", same["authorization"])
            assertEquals("xt", same["x-auth-token"])
            val cross = srv.seen.getValue("cross")
            for (name in listOf("cookie", "authorization", "x-auth-token", "x-api-key", "x-session-id")) {
                assertNull(name, cross[name])
            }
            assertEquals("https://music.example.com/", cross["referer"])
            assertEquals("https://music.example.com", cross["origin"])
            assertEquals("ua", cross["user-agent"])
            assertEquals("bytes=0-", cross["range"])
        }
    }

    @Test
    fun clientStripsCredentialsOnARedirectToAnotherPortOfTheSameHost() {
        Loopback().use { origin ->
            Loopback().use { other ->
                origin.otherPort = other.port
                val url = "http://127.0.0.1:${origin.port}/port"
                HeadersStay.client.newCall(credentialed(url)).execute().use { assertEquals(204, it.code) }
                val seen = other.seen.getValue("port")
                for (name in listOf("cookie", "authorization", "x-auth-token", "x-api-key", "x-session-id")) {
                    assertNull(name, seen[name])
                }
                assertEquals("https://music.example.com/", seen["referer"])
                assertEquals("ua", seen["user-agent"])
                assertEquals("bytes=0-", seen["range"])
            }
        }
    }

    @Test
    fun marketplaceClientSharesThePoolButNotThePluginRedirectPolicy() {
        val m = HeadersStay.marketplaceArtworkClient
        assertTrue(m.connectionPool === HeadersStay.client.connectionPool)
        assertEquals(HeadersStay.client.connectTimeoutMillis, m.connectTimeoutMillis)
        assertEquals(HeadersStay.client.readTimeoutMillis, m.readTimeoutMillis)
        assertFalse(m.followRedirects)
        assertFalse(m.followSslRedirects)
        assertEquals(1, m.interceptors.size)
        assertEquals(1, HeadersStay.client.interceptors.size)
        assertFalse(m.interceptors[0].javaClass == HeadersStay.client.interceptors[0].javaClass)
        // The plugin client keeps its own policy: plain-http hosts and redirects still work.
        Loopback().use { srv ->
            HeadersStay.client.newCall(credentialed("http://127.0.0.1:${srv.port}/same")).execute().use {
                assertEquals(204, it.code)
            }
        }
    }
}

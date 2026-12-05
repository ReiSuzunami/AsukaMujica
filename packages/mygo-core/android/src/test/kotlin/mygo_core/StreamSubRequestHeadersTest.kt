package mygo_core

import java.io.IOException
import mygo_core.player.RelayKey
import mygo_core.player.RelayRegistration
import mygo_core.player.ResolvedStreamSpec
import mygo_core.player.StreamDataSources
import mygo_core.player.TrackStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/** StreamDataSources: which headers the player's sub-requests (HLS keys, segments, relays) carry. */
class StreamSubRequestHeadersTest {
    // ---- StreamDataSources: headers of the player's sub-requests (HLS keys, segments, relays) ----

    private val streamHeaders = mapOf(
        "Cookie" to "MUSIC_U=secret",
        "Authorization" to "Bearer t0ken",
        "X-Auth-Token" to "xt",
        "Referer" to "https://music.example.com/",
        "User-Agent" to "ua",
        "Range" to "bytes=0-",
    )

    private fun stream(url: String) = TrackStream(
        pluginId = "p",
        url = url,
        headers = streamHeaders,
        requestChunkBytes = 0L,
        cacheKey = "k",
        adaptive = true,
        sessionGen = 1L,
    )

    /** The plugin's requestHeaders for a URL (what BridgeCoordinator.headersMap answers). */
    private val pluginHeaders: (String) -> Map<String, String> = { url ->
        if (url.startsWith("https://keys.other.net/")) mapOf("X-Key-Token" to "kt") else emptyMap()
    }

    private fun assertNoCredentials(h: Map<String, String>) {
        assertNull(h["Cookie"])
        assertNull(h["Authorization"])
        assertNull(h["X-Auth-Token"])
        assertEquals("ua", h["User-Agent"])
        assertEquals("bytes=0-", h["Range"])
    }

    @Test
    fun sameHostAndSubdomainSubRequestsKeepTheStreamsHeaders() {
        val s = stream("https://music.example.com/hls/index.m3u8")
        for (target in listOf(
            "https://music.example.com/hls/seg-1.ts",
            "https://MUSIC.example.com:443/hls/key.bin?sig=1",
            "https://cdn.music.example.com/seg.ts",
        )) {
            assertEquals(target, streamHeaders, StreamDataSources.headersForTarget(s, target, pluginHeaders))
        }
        // A self-hosted server keeps its headers on its own port (subdomains included), and on a default-port upgrade.
        val nas = stream("https://nas.local:4533/rest/stream.m3u8")
        assertEquals(streamHeaders, StreamDataSources.headersForTarget(nas, "https://sub.nas.local:4533/seg.ts", pluginHeaders))
        val plain = stream("http://media.local/a.m3u8")
        assertEquals(streamHeaders, StreamDataSources.headersForTarget(plain, "https://media.local/seg.ts", pluginHeaders))
    }

    @Test
    fun anotherPortSubRequestDropsCredentialsEvenWhenManifestMatchesHost() {
        val s = stream("https://music.example.com/hls/index.m3u8")
        // Production Go HeadersFor matches by hostname without port; ensure Media3 subrequests
        // to a different port on the same host/subdomain never reattach manifest credentials.
        val hostOnlyManifestHeaders: (String) -> Map<String, String> = { url ->
            when {
                url.contains("music.example.com") -> mapOf(
                    "Cookie" to "MUSIC_U=from-manifest",
                    "Authorization" to "Bearer manifest-secret",
                    "Referer" to "https://music.example.com/",
                )
                url.startsWith("https://keys.other.net/") -> mapOf("X-Key-Token" to "kt")
                else -> emptyMap()
            }
        }
        for (target in listOf(
            "https://music.example.com:8443/seg.ts",
            "https://cdn.music.example.com:8443/seg.ts",
        )) {
            val h = StreamDataSources.headersForTarget(s, target, hostOnlyManifestHeaders)
            assertNoCredentials(h)
            assertEquals(target, setOf("Referer", "User-Agent", "Range"), h.keys)
            assertEquals("https://music.example.com/", h["Referer"])
        }
        // Separately authorized key server on another host STILL keeps its manifest credentials.
        val key = StreamDataSources.headersForTarget(s, "https://keys.other.net/k/1.key", hostOnlyManifestHeaders)
        assertNoCredentials(key)
        assertEquals("kt", key["X-Key-Token"])
        // A custom http port to another one, or to an https default port: another site too.
        val plain = stream("http://media.local:8080/a.m3u8")
        for (target in listOf("http://media.local:9090/seg.ts", "https://media.local/seg.ts")) {
            val p = StreamDataSources.headersForTarget(plain, target, hostOnlyManifestHeaders)
            assertNoCredentials(p)
            assertEquals(target, "https://music.example.com/", p["Referer"])
        }
    }

    @Test
    fun crossSiteSubRequestsDropCredentialsButKeepRefererAndAddPluginHeaders() {
        val s = stream("https://music.example.com/hls/index.m3u8")
        // A key server the plugin has its own headers for: those, never the stream's credentials.
        val key = StreamDataSources.headersForTarget(s, "https://keys.other.net/k/1.key", pluginHeaders)
        assertNoCredentials(key)
        assertEquals("kt", key["X-Key-Token"])
        assertEquals("https://music.example.com/", key["Referer"])
        for (target in listOf(
            "https://cdn.example.com/hls/seg-1.ts",
            "https://example.com/hls/seg-1.ts",
            "https://music.example.com.evil.net/seg.ts",
        )) {
            val h = StreamDataSources.headersForTarget(s, target, pluginHeaders)
            assertNoCredentials(h)
            assertEquals(target, setOf("Referer", "User-Agent", "Range"), h.keys)
        }
    }

    @Test
    fun httpsStreamNeverSendsCredentialsOrRefererOverHttp() {
        val s = stream("https://music.example.com/hls/index.m3u8")
        // Same host over http, and an http key server the plugin would sign: no credentials, no Referer.
        for (h in listOf(
            StreamDataSources.headersForTarget(s, "http://music.example.com/hls/key.bin", pluginHeaders),
            StreamDataSources.headersForTarget(s, "http://keys.other.net/k/1.key") { mapOf("X-Key-Token" to "kt") },
            // Garbage is never trusted with credentials either.
            StreamDataSources.headersForTarget(s, "not a url", pluginHeaders),
        )) {
            assertNoCredentials(h)
            assertNull(h["Referer"])
            assertNull(h["X-Key-Token"])
        }
    }

    private fun relay(upstream: String, headers: Map<String, String>) = RelayRegistration(
        instanceId = 7L,
        key = RelayKey("p", 1L, 41234),
        spec = ResolvedStreamSpec("p", upstream, headers, 0L),
    )

    @Test
    fun nonLoopbackRequestsResolveToThemselvesWithTargetHeaders() {
        val s = stream("https://music.example.com/hls/index.m3u8")
        val (url, h) = StreamDataSources.resolveRequest(
            s, "https://cdn.example.com/seg.ts", relayLookup = { fail("no relay for a non-loopback URL"); null }, headersFor = pluginHeaders,
        )
        assertEquals("https://cdn.example.com/seg.ts", url)
        assertNoCredentials(h)
    }

    @Test
    fun loopbackRequestsResolveToTheRelaysUpstreamWithItsHeaders() {
        val s = stream("https://music.example.com/hls/index.m3u8")
        val r = relay("https://music.example.com/real.m3u8", mapOf("X-Relay" to "r"))
        val (url, h) = StreamDataSources.resolveRequest(
            s, "http://127.0.0.1:41234/", relayLookup = { r }, headersFor = pluginHeaders,
        )
        assertEquals("https://music.example.com/real.m3u8", url)
        assertEquals("MUSIC_U=secret", h["Cookie"])
        assertEquals("r", h["X-Relay"])

        // A relay upstream on another site: the stream's credentials stay behind.
        val cross = relay("https://cdn.other.net/real.m3u8", mapOf("X-Relay" to "r"))
        val (_, ch) = StreamDataSources.resolveRequest(s, "http://127.0.0.1:41234/", relayLookup = { cross }, headersFor = pluginHeaders)
        assertNull(ch["Cookie"])
        assertNull(ch["Authorization"])
        assertEquals("r", ch["X-Relay"])

        // An https stream whose relay goes to http: no credentials (not even the relay's own) and no Referer.
        val down = relay("http://music.example.com/real.m3u8", mapOf("Cookie" to "relay-cookie", "User-Agent" to "relay-ua"))
        val (_, dh) = StreamDataSources.resolveRequest(s, "http://127.0.0.1:41234/", relayLookup = { down }, headersFor = pluginHeaders)
        assertNull(dh["Cookie"])
        assertNull(dh["Authorization"])
        assertNull(dh["Referer"])
        assertEquals("relay-ua", dh["User-Agent"])
    }

    @Test
    fun loopbackWithoutARelayOfThisSessionFails() {
        val s = stream("https://music.example.com/hls/index.m3u8")
        try {
            StreamDataSources.resolveRequest(s, "http://127.0.0.1:41234/", relayLookup = { null }, headersFor = pluginHeaders)
            fail("an unregistered loopback port must not resolve")
        } catch (_: IOException) {
        }
    }
}

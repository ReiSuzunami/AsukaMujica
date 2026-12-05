package mygo_core

import java.io.IOException
import mygo_core.runtime.HeadersStay
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** HeadersStay.marketplaceArtworkClient: HTTPS-only redirects for marketplace avatars. */
class MarketplaceArtworkClientTest {
    // ---- marketplace avatars: HTTPS-only (allows mirror CDN redirects, blocks downgrades) ----

    /**
     * [HeadersStay.marketplaceArtworkClient] with the network replaced by
     * [routes] (url -> Location of a 302, or null: a 200 "png"); every URL the
     * client asked for is recorded in [asked].
     */
    private fun fakeMarketplace(routes: Map<String, String?>, asked: MutableList<String>) =
        HeadersStay.marketplaceArtworkClient.newBuilder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                asked += url
                for (name in req.headers.names()) assertFalse(name, HeadersStay.isCredentialHeader(name))
                val b = Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                if (!routes.containsKey(url)) fail("unexpected request to $url")
                val location = routes[url]
                if (location != null) {
                    b.code(302).message("Found").header("Location", location).body("".toResponseBody())
                } else {
                    b.code(200).message("OK").body("png".toResponseBody())
                }
                b.build()
            })
            .build()

    private fun fetch(client: okhttp3.OkHttpClient, url: String): String =
        client.newCall(HeadersStay.get(url.toHttpUrl(), emptyMap())).execute().use { it.body.string() }

    @Test
    fun marketplaceClientFollowsHttpsRedirectsIncludingMirrorCdns() {
        val asked = ArrayList<String>()
        val client = fakeMarketplace(
            mapOf(
                "https://gh-proxy.org/https://avatars.githubusercontent.com/u/1" to "https://cdn.gh-proxy.com/cached/1",
                "https://cdn.gh-proxy.com/cached/1" to "https://avatars.githubusercontent.com/u/1?v=4",
                "https://avatars.githubusercontent.com/u/1?v=4" to null,
            ),
            asked,
        )
        assertEquals("png", fetch(client, "https://gh-proxy.org/https://avatars.githubusercontent.com/u/1"))
        assertEquals(3, asked.size)
    }

    @Test
    fun marketplaceClientRefusesHttpDowngradesAndNonHttpsSchemes() {
        for (bad in listOf(
            "http://avatars.githubusercontent.com/u/1",
            "http://edgeone.gh-proxy.org/x",
            "ftp://avatars.githubusercontent.com/u/1",
        )) {
            val asked = ArrayList<String>()
            val start = "https://edgeone.gh-proxy.org/https://avatars.githubusercontent.com/u/1"
            val client = fakeMarketplace(mapOf(start to bad, bad to null), asked)
            try {
                fetch(client, start)
                fail("redirect to $bad must be refused")
            } catch (_: IOException) {
            }
            assertEquals(bad, listOf(start), asked)
        }
    }

    @Test
    fun marketplaceClientRefusesAPlainHttpStartAndRedirectLoops() {
        val asked = ArrayList<String>()
        val http = "http://avatars.githubusercontent.com/u/1"
        try {
            fetch(fakeMarketplace(mapOf(http to null), asked), http)
            fail("a plain-http start must be refused")
        } catch (_: IOException) {
        }
        assertTrue(asked.isEmpty())

        val loop = "https://avatars.githubusercontent.com/loop"
        try {
            fetch(fakeMarketplace(mapOf(loop to loop), asked), loop)
            fail("a redirect loop must end")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("too many redirects"))
        }
        assertEquals(HeadersStay.MAX_REDIRECTS + 1, asked.size)
    }
}

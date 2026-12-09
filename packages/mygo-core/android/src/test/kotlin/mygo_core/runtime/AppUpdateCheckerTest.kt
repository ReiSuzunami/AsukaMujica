package mygo_core.runtime

import kotlinx.coroutines.runBlocking
import mygo_core.DownloadTestSupport
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {

    @Test
    fun semverComparisonHandlesStandardTagsAndPrereleases() {
        assertTrue(AppUpdateChecker.isNewerVersion("v0.2.0", "0.1.0"))
        assertTrue(AppUpdateChecker.isNewerVersion("0.1.1", "v0.1.0"))
        assertTrue(AppUpdateChecker.isNewerVersion("v1.0.0", "0.9.9"))
        assertTrue(AppUpdateChecker.isNewerVersion("0.2.0", "0.2.0-beta.1"))
        assertTrue(AppUpdateChecker.isNewerVersion("0.2.0-beta.2", "0.2.0-beta.1"))

        assertFalse(AppUpdateChecker.isNewerVersion("v0.1.0", "0.1.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("0.1.0", "v0.2.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("0.2.0-beta.1", "0.2.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("", "0.1.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("invalid", "0.1.0"))
    }

    @Test
    fun updateUrlAllowlistAcceptsOnlyOfficialGitHubRepoAndReleases() {
        assertTrue(AppUpdateChecker.isAllowedUpdateUrl("https://github.com/ReiSuzunami/AsukaMujica"))
        assertTrue(AppUpdateChecker.isAllowedUpdateUrl("https://github.com/ReiSuzunami/AsukaMujica/"))
        assertTrue(AppUpdateChecker.isAllowedUpdateUrl("https://github.com/ReiSuzunami/AsukaMujica/releases"))
        assertTrue(AppUpdateChecker.isAllowedUpdateUrl("https://github.com/ReiSuzunami/AsukaMujica/releases/tag/v0.2.0"))
        assertTrue(
            AppUpdateChecker.isAllowedUpdateUrl(
                "https://github.com/ReiSuzunami/AsukaMujica/releases/download/v0.2.0/AsukaMujica-v0.2.0-arm64-v8a.apk",
            ),
        )

        assertFalse(AppUpdateChecker.isAllowedUpdateUrl("https://github.com/ReiSuzunami/AsukaMujica/issues"))
        assertFalse(AppUpdateChecker.isAllowedUpdateUrl("http://github.com/ReiSuzunami/AsukaMujica/releases/tag/v0.2.0"))
        assertFalse(AppUpdateChecker.isAllowedUpdateUrl("https://github.com:8443/ReiSuzunami/AsukaMujica/releases/tag/v0.2.0"))
        assertFalse(AppUpdateChecker.isAllowedUpdateUrl("https://user:pass@github.com/ReiSuzunami/AsukaMujica/releases/tag/v0.2.0"))
        assertFalse(AppUpdateChecker.isAllowedUpdateUrl("https://github.com/evil/AsukaMujica/releases/tag/v0.2.0"))
        assertFalse(AppUpdateChecker.isAllowedUpdateUrl("https://evil.example.com/app.apk"))
        assertFalse(AppUpdateChecker.isAllowedUpdateUrl("javascript:alert(1)"))
    }

    @Test
    fun pickApkDownloadUrlSelectsBestAbiWithUniversalFallback() {
        val base = "https://github.com/ReiSuzunami/AsukaMujica/releases/download/v0.2.0"
        val assets = JSONArray()
            .put(JSONObject().put("name", "AsukaMujica-v0.2.0-universal.apk").put("browser_download_url", "$base/AsukaMujica-v0.2.0-universal.apk"))
            .put(JSONObject().put("name", "AsukaMujica-v0.2.0-arm64-v8a.apk").put("browser_download_url", "$base/AsukaMujica-v0.2.0-arm64-v8a.apk"))
            .put(JSONObject().put("name", "AsukaMujica-v0.2.0-armeabi-v7a.apk").put("browser_download_url", "$base/AsukaMujica-v0.2.0-armeabi-v7a.apk"))
            .put(JSONObject().put("name", "checksums.txt").put("browser_download_url", "$base/checksums.txt"))
            .put(JSONObject().put("name", "AsukaMujica-v0.2.0-x86_64.apk").put("browser_download_url", "https://evil.example.com/fake.apk"))

        assertEquals(
            "$base/AsukaMujica-v0.2.0-arm64-v8a.apk",
            AppUpdateChecker.pickApkDownloadUrl(assets, arrayOf("arm64-v8a", "armeabi-v7a")),
        )
        assertEquals(
            "$base/AsukaMujica-v0.2.0-armeabi-v7a.apk",
            AppUpdateChecker.pickApkDownloadUrl(assets, arrayOf("armeabi-v7a")),
        )
        // Untrusted x86_64 URL is rejected and falls back cleanly to universal APK
        assertEquals(
            "$base/AsukaMujica-v0.2.0-universal.apk",
            AppUpdateChecker.pickApkDownloadUrl(assets, arrayOf("x86_64")),
        )

        // Token-boundary matching: 32-bit x86 must NOT match x86_64, and incompatible splits fall back to "" (release page).
        val splitOnly = JSONArray()
            .put(JSONObject().put("name", "AsukaMujica-v0.2.0-x86_64.apk").put("browser_download_url", "$base/AsukaMujica-v0.2.0-x86_64.apk"))
            .put(JSONObject().put("name", "AsukaMujica-v0.2.0-arm64-v8a.apk").put("browser_download_url", "$base/AsukaMujica-v0.2.0-arm64-v8a.apk"))
        assertEquals("", AppUpdateChecker.pickApkDownloadUrl(splitOnly, arrayOf("x86")))
        assertEquals("", AppUpdateChecker.pickApkDownloadUrl(splitOnly, arrayOf("armeabi-v7a")))
        assertEquals("$base/AsukaMujica-v0.2.0-x86_64.apk", AppUpdateChecker.pickApkDownloadUrl(splitOnly, arrayOf("x86_64")))
    }

    @Test
    fun parseReleasePayloadAndLocationTagExtraction() {
        assertEquals(
            "v0.2.0",
            AppUpdateChecker.extractTagFromLocation("https://github.com/ReiSuzunami/AsukaMujica/releases/tag/v0.2.0?foo=1"),
        )
        val raw = """
            {
              "tag_name": "v0.2.0",
              "html_url": "https://github.com/ReiSuzunami/AsukaMujica/releases/tag/v0.2.0",
              "body": "### What's New\n- Crossfade\n- Smoke progress bar",
              "published_at": "2026-12-06T00:00:00Z",
              "assets": [
                {
                  "name": "AsukaMujica-v0.2.0-arm64-v8a.apk",
                  "size": 15000000,
                  "browser_download_url": "https://github.com/ReiSuzunami/AsukaMujica/releases/download/v0.2.0/AsukaMujica-v0.2.0-arm64-v8a.apk"
                },
                {
                  "name": "SHA256SUMS.txt",
                  "size": 128,
                  "browser_download_url": "https://github.com/ReiSuzunami/AsukaMujica/releases/download/v0.2.0/SHA256SUMS.txt"
                }
              ]
            }
        """.trimIndent()
        val parsed = AppUpdateChecker.parseReleasePayload(raw, "0.1.0", arrayOf("arm64-v8a"))
        assertNotNull(parsed)
        assertEquals("v0.1.0", parsed!!.getString("currentVersion"))
        assertEquals("v0.2.0", parsed.getString("latestVersion"))
        assertTrue(parsed.getBoolean("hasUpdate"))
        assertTrue(parsed.getString("downloadUrl").endsWith("arm64-v8a.apk"))
        assertEquals("AsukaMujica-v0.2.0-arm64-v8a.apk", parsed.getString("apkAssetName"))
        assertEquals(15_000_000L, parsed.getLong("apkSizeBytes"))
        assertTrue(parsed.getString("checksumUrl").endsWith("SHA256SUMS.txt"))
        assertTrue(parsed.getString("releaseNotes").contains("Crossfade"))
        assertTrue(AppUpdateChecker.isAllowedApkDownloadUrl(parsed.getString("downloadUrl")))
        assertFalse(AppUpdateChecker.isAllowedApkDownloadUrl(parsed.getString("releaseUrl")))
    }

    // ---- update channels -------------------------------------------------------------------

    private val api = "https://api.example.test/latest"
    private val list = "https://api.example.test/list"
    private val web = "https://github.com/ReiSuzunami/AsukaMujica/releases/latest"
    private val ctx = object : android.content.ContextWrapper(null) {}

    private fun release(tag: String, draft: Boolean = false): JSONObject = JSONObject()
        .put("tag_name", tag).put("draft", draft).put("prerelease", '-' in tag)
        .put("html_url", "https://github.com/ReiSuzunami/AsukaMujica/releases/tag/$tag")

    /** Routes url -> (status, body, Location); records every requested url. */
    private class Routes(val routes: Map<String, Triple<Int, String, String>>) {
        val requested = ArrayList<String>()
        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url.toString(); requested += url
            val (code, body, location) = routes[url] ?: Triple(404, "", "")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .apply { if (location.isNotEmpty()) header("Location", location) }
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
    }

    private fun check(r: Routes, pre: Boolean, force: Boolean, prefs: DownloadTestSupport.FakePrefs, now: Long = 1_000L): JSONObject {
        val res = runBlocking {
            AppUpdateChecker.checkForUpdate(
                ctx, force, includePrerelease = pre, currentVersion = "0.1.9", supportedAbis = arrayOf("arm64-v8a"),
                client = r.client, probeClient = r.client, apiUrl = api, webLatestUrl = web, apiListUrl = list,
                prefsOverride = prefs, nowMs = { now },
            )
        }
        assertTrue(res.message, res.ok)
        return JSONObject(res.data)
    }

    @Test
    fun prereleaseListPicksHighestSemverSkippingDraftsAndUntagged() {
        val rcs = JSONArray().put(release("v0.3.0", draft = true)).put(release("v0.2.0-rc.1"))
            .put(release("v0.2.0-rc.2")).put(release("v0.1.9")).put(JSONObject().put("tag_name", "")).put(release("nightly"))
        val picked = AppUpdateChecker.parseReleaseListPayload(rcs.toString(), "0.1.9", arrayOf("arm64-v8a"))!!
        assertEquals("v0.2.0-rc.2", picked.getString("latestVersion"))
        assertTrue(picked.getBoolean("hasUpdate"))
        // Once the stable release is out it wins over its own release candidates.
        val withStable = JSONArray(rcs.toString()).put(release("v0.2.0"))
        assertEquals("v0.2.0", AppUpdateChecker.parseReleaseListPayload(withStable.toString(), "0.1.9", arrayOf())!!.getString("latestVersion"))
        assertEquals(null, AppUpdateChecker.parseReleaseListPayload("[]", "0.1.9", arrayOf()))
    }

    @Test
    fun stableChannelReadsLatestOnlyAndChannelsNeverShareCache() {
        val listBody = JSONArray().put(release("v0.2.0-rc.2")).put(release("v0.1.9")).toString()
        val r = Routes(mapOf(
            api to Triple(200, release("v0.1.9").toString(), ""),
            list to Triple(200, listBody, ""),
        ))
        val prefs = DownloadTestSupport.FakePrefs()
        val stable = check(r, pre = false, force = true, prefs = prefs)
        assertEquals("v0.1.9", stable.getString("latestVersion"))
        assertFalse(stable.getBoolean("hasUpdate"))
        assertEquals(listOf(api), r.requested)

        // A fresh stable cache must not answer a pre-release check (and vice versa).
        val pre = check(r, pre = true, force = false, prefs = prefs)
        assertEquals("v0.2.0-rc.2", pre.getString("latestVersion"))
        assertTrue(pre.getBoolean("hasUpdate"))
        assertEquals(listOf(api, list), r.requested)
        assertEquals("v0.1.9", check(r, pre = false, force = false, prefs = prefs).getString("latestVersion"))
        assertEquals("v0.2.0-rc.2", check(r, pre = true, force = false, prefs = prefs).getString("latestVersion"))
        assertEquals(listOf(api, list), r.requested) // both answered from their own fresh caches
    }

    @Test
    fun prereleaseChannelFallsBackToWebLatestWhenApiFails() {
        val r = Routes(mapOf(
            list to Triple(403, "{\"message\":\"rate limited\"}", ""),
            web to Triple(302, "", "https://github.com/ReiSuzunami/AsukaMujica/releases/tag/v0.2.0"),
        ))
        val info = check(r, pre = true, force = true, prefs = DownloadTestSupport.FakePrefs())
        assertEquals("v0.2.0", info.getString("latestVersion"))
        assertTrue(info.getBoolean("hasUpdate"))
        assertEquals(listOf(list, web), r.requested)
    }
}

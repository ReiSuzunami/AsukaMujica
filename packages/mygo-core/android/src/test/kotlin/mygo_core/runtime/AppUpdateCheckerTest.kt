package mygo_core.runtime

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
}

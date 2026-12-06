package mygo_core.runtime

import java.io.File
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateDownloaderTest {

    @After
    fun tearDown() {
        AppUpdateDownloader.resetForTest()
    }

    private fun fakeZipBytes(payload: String = "asuka-mujica-apk"): ByteArray =
        byteArrayOf(0x50, 0x4B, 0x03, 0x04) + payload.toByteArray()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun mockClient(routes: Map<String, Pair<Int, ByteArray>>): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val (code, body) = routes[url] ?: (404 to ByteArray(0))
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "ERR")
                    .body(body.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }
            .build()

    @Test
    fun safeApkFileNameStripsTraversalAndUnexpectedChars() {
        assertEquals(
            "AsukaMujica-v0.1.3-arm64-v8a.apk",
            AppUpdateDownloader.safeApkFileName("0.1.3", "AsukaMujica-v0.1.3-arm64-v8a.apk"),
        )
        assertEquals(
            "evil.apk",
            AppUpdateDownloader.safeApkFileName("0.1.3", "../../evil.apk"),
        )
        assertEquals(
            "AsukaMujica-v0.1.3.apk",
            AppUpdateDownloader.safeApkFileName("0.1.3", "not-an-apk.txt"),
        )
    }

    @Test
    fun parseChecksumForAssetMatchesStandardSha256SumFormats() {
        val h1 = "a".repeat(64)
        val h2 = "b".repeat(64)
        val manifest = """
            # Release checksums
            $h1  AsukaMujica-v0.1.3-arm64-v8a.apk
            $h2 *dist/AsukaMujica-v0.1.3-universal.apk
        """.trimIndent()
        assertEquals(h1, AppUpdateDownloader.parseChecksumForAsset(manifest, "AsukaMujica-v0.1.3-arm64-v8a.apk"))
        assertEquals(h2, AppUpdateDownloader.parseChecksumForAsset(manifest, "AsukaMujica-v0.1.3-universal.apk"))
        assertNull(AppUpdateDownloader.parseChecksumForAsset(manifest, "AsukaMujica-v0.1.3-armeabi-v7a.apk"))
    }

    @Test
    fun downloadVerifiesChecksumAndReusesVerifiedCache() = runTest {
        val tempRoot = createTempDirectory("update-dl-ok").toFile()
        try {
            val apkBytes = fakeZipBytes("v0.1.3-arm64")
            val digest = sha256(apkBytes)
            val base = "https://github.com/ReiSuzunami/AsukaMujica/releases/download/v0.1.3"
            val apkUrl = "$base/AsukaMujica-v0.1.3-arm64-v8a.apk"
            val sumUrl = "$base/SHA256SUMS.txt"
            var apkHits = 0
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    val body = when (url) {
                        sumUrl -> "$digest  AsukaMujica-v0.1.3-arm64-v8a.apk\n".toByteArray()
                        apkUrl -> {
                            apkHits++
                            apkBytes
                        }
                        else -> ByteArray(0)
                    }
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(if (body.isNotEmpty()) 200 else 404)
                        .message("OK")
                        .body(body.toResponseBody("application/octet-stream".toMediaType()))
                        .build()
                }
                .build()

            val ctx = testContext(tempRoot)
            val res = AppUpdateDownloader.startDownload(
                context = ctx,
                version = "v0.1.3",
                downloadUrl = apkUrl,
                checksumUrl = sumUrl,
                assetName = "AsukaMujica-v0.1.3-arm64-v8a.apk",
                client = client,
                cacheRootOverride = tempRoot,
                verifyApkPackage = { true },
            )
            assertTrue(res.ok)
            AppUpdateDownloader.awaitActiveJobForTest()

            val state = AppUpdateDownloader.currentState()
            assertEquals("ready", state.status)
            assertEquals(digest, state.sha256)
            assertEquals(apkBytes.size.toLong(), state.bytesRead)
            assertEquals(1, apkHits)
            assertTrue(File(tempRoot, "app-updates/AsukaMujica-v0.1.3-arm64-v8a.apk").isFile)

            // Second start for the same version reuses verified cache without hitting APK URL again.
            val second = AppUpdateDownloader.startDownload(
                context = ctx,
                version = "v0.1.3",
                downloadUrl = apkUrl,
                checksumUrl = sumUrl,
                assetName = "AsukaMujica-v0.1.3-arm64-v8a.apk",
                client = client,
                cacheRootOverride = tempRoot,
                verifyApkPackage = { true },
            )
            assertTrue(second.ok)
            AppUpdateDownloader.awaitActiveJobForTest()
            assertEquals("ready", AppUpdateDownloader.currentState().status)
            assertEquals(1, apkHits)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun downloadRejectsChecksumMismatchAndNonAllowlistedUrl() = runTest {
        val tempRoot = createTempDirectory("update-dl-bad").toFile()
        try {
            val ctx = testContext(tempRoot)
            val badUrl = AppUpdateDownloader.startDownload(
                context = ctx,
                version = "v0.1.3",
                downloadUrl = "https://evil.example.com/AsukaMujica-v0.1.3.apk",
                checksumUrl = "",
                assetName = "AsukaMujica-v0.1.3.apk",
                cacheRootOverride = tempRoot,
                verifyApkPackage = { true },
            )
            assertFalse(badUrl.ok)

            val apkBytes = fakeZipBytes("tampered")
            val wrongDigest = "0".repeat(64)
            val base = "https://github.com/ReiSuzunami/AsukaMujica/releases/download/v0.1.3"
            val apkUrl = "$base/AsukaMujica-v0.1.3-arm64-v8a.apk"
            val sumUrl = "$base/SHA256SUMS.txt"
            val client = mockClient(
                mapOf(
                    sumUrl to (200 to "$wrongDigest  AsukaMujica-v0.1.3-arm64-v8a.apk\n".toByteArray()),
                    apkUrl to (200 to apkBytes),
                ),
            )
            val res = AppUpdateDownloader.startDownload(
                context = ctx,
                version = "v0.1.3",
                downloadUrl = apkUrl,
                checksumUrl = sumUrl,
                assetName = "AsukaMujica-v0.1.3-arm64-v8a.apk",
                client = client,
                cacheRootOverride = tempRoot,
                verifyApkPackage = { true },
            )
            assertTrue(res.ok)
            AppUpdateDownloader.awaitActiveJobForTest()

            val state = AppUpdateDownloader.currentState()
            assertEquals("failed", state.status)
            assertEquals("checksum", state.errorCode)
            assertFalse(File(tempRoot, "app-updates/AsukaMujica-v0.1.3-arm64-v8a.apk").exists())
            assertFalse(File(tempRoot, "app-updates/AsukaMujica-v0.1.3-arm64-v8a.apk.part").exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    private fun testContext(cacheDir: File): android.content.Context =
        object : android.content.ContextWrapper(null) {
            override fun getCacheDir(): File = cacheDir
            override fun getPackageName(): String = "dev.asukamujica.app"
        }
}

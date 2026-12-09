package mygo_core.runtime

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import androidx.core.net.toUri
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mygo_core.CallResult
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Checks GitHub Releases for newer versions of Asuka Mujica using an ETag-cached
 * API request with a zero-quota 302 `/releases/latest` fallback, picks the best
 * ABI-matched APK asset, and strictly allowlists external links before opening.
 *
 * Two channels, each with its own cache: stable reads `/releases/latest`; pre-release reads the
 * newest releases list and takes the highest SemVer tag (stable or pre-release, drafts skipped).
 */
object AppUpdateChecker {
    private const val TAG = "MyGoAppUpdate"
    private const val PREFS = "mygo_core.app_update"
    private const val KEY_ETAG = "etag"
    private const val KEY_JSON = "cached_json"
    private const val KEY_CHECKED_AT = "checked_at_ms"
    private const val FRESH_CACHE_MS = 24L * 60L * 60L * 1000L
    private const val MAX_NOTES_CHARS = 4_000
    private const val MAX_RESPONSE_BYTES = 512L * 1024L

    const val REPO = "ReiSuzunami/AsukaMujica"
    const val RELEASES_URL = "https://github.com/$REPO/releases"
    const val API_LATEST_URL = "https://api.github.com/repos/$REPO/releases/latest"
    const val WEB_LATEST_URL = "https://github.com/$REPO/releases/latest"
    const val API_LIST_URL = "https://api.github.com/repos/$REPO/releases?per_page=10"

    /** Pre-release cache keys get a suffix, so switching channels never reads the other's 24h cache. */
    private fun channelKey(base: String, includePrerelease: Boolean): String = if (includePrerelease) "${base}_pre" else base

    private val noRedirectClient: OkHttpClient by lazy {
        HeadersStay.marketplaceArtworkClient.newBuilder()
            .apply { interceptors().clear() }
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /** Installed app versionName from PackageManager ("0.1.0" fallback on JVM tests). */
    fun installedVersion(context: Context): String = try {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                android.content.pm.PackageManager.PackageInfoFlags.of(0L),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        info.versionName?.trim().orEmpty().ifEmpty { "0.1.0" }
    } catch (_: Throwable) {
        "0.1.0"
    }

    /** Opens an allowlisted release / APK HTTPS URL in the user's browser. */
    fun openExternalUrl(context: Context, rawUrl: String): Boolean {
        val canonical = canonicalAllowedUpdateUrl(rawUrl)
        if (canonical == null) {
            Log.w(TAG, "refused non-allowlisted update URL")
            return false
        }
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, canonical.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrElse {
            Log.w(TAG, "openExternalUrl failed: ${it.javaClass.simpleName}")
            false
        }
    }

    suspend fun checkForUpdate(
        context: Context,
        force: Boolean,
        includePrerelease: Boolean = false,
        currentVersion: String = installedVersion(context),
        supportedAbis: Array<String> = Build.SUPPORTED_ABIS ?: emptyArray(),
        client: OkHttpClient = HeadersStay.marketplaceArtworkClient,
        probeClient: OkHttpClient = noRedirectClient,
        apiUrl: String = API_LATEST_URL,
        webLatestUrl: String = WEB_LATEST_URL,
        apiListUrl: String = API_LIST_URL,
        prefsOverride: SharedPreferences? = null,
        nowMs: () -> Long = System::currentTimeMillis,
    ): CallResult = BridgeErrors.callResult {
        withContext(Dispatchers.IO) {
            val prefs = prefsOverride ?: runCatching {
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            }.getOrNull()
            val keyEtag = channelKey(KEY_ETAG, includePrerelease)
            val keyJson = channelKey(KEY_JSON, includePrerelease)
            val keyCheckedAt = channelKey(KEY_CHECKED_AT, includePrerelease)
            val parse: (String) -> JSONObject? = { raw ->
                if (includePrerelease) parseReleaseListPayload(raw, currentVersion, supportedAbis)
                else parseReleasePayload(raw, currentVersion, supportedAbis)
            }
            val cachedJson = prefs?.getString(keyJson, null).orEmpty()
            val cachedEtag = prefs?.getString(keyEtag, null).orEmpty()
            val checkedAt = prefs?.getLong(keyCheckedAt, 0L) ?: 0L

            if (!force && cachedJson.isNotEmpty() && nowMs() - checkedAt in 0..FRESH_CACHE_MS) {
                parse(cachedJson)?.let { return@withContext it.toString() }
            }

            // Primary: GitHub Releases API with ETag conditional GET (304 consumes 0 quota).
            val apiResult = fetchFromApi(client, if (includePrerelease) apiListUrl else apiUrl, currentVersion, cachedEtag, cachedJson, parse)
            if (apiResult != null) {
                prefs?.edit {
                    if (apiResult.etag.isNotEmpty()) putString(keyEtag, apiResult.etag) else remove(keyEtag)
                    if (apiResult.rawJson.isNotEmpty()) putString(keyJson, apiResult.rawJson)
                    putLong(keyCheckedAt, nowMs())
                }
                return@withContext apiResult.infoJson.toString()
            }

            // Fallback (both channels): zero-quota HEAD /releases/latest -> 302 Location .../releases/tag/<tag>,
            // so a rate-limited pre-release check still never misses a stable release.
            val fallback = probeWebLatest(probeClient, webLatestUrl, currentVersion)
            if (fallback != null) {
                return@withContext fallback.toString()
            }

            // Offline fallback: return cached release info only for automatic (non-forced) checks.
            if (!force && cachedJson.isNotEmpty()) {
                parse(cachedJson)?.let { return@withContext it.toString() }
            }
            throw BridgeErrors.bridgeError(mygo_core.MyGoError.UNAVAILABLE, "unable to check for app updates")
        }
    }

    private data class ApiFetch(val infoJson: JSONObject, val etag: String, val rawJson: String)

    private fun fetchFromApi(
        client: OkHttpClient,
        apiUrl: String,
        currentVersion: String,
        cachedEtag: String,
        cachedJson: String,
        parse: (String) -> JSONObject?,
    ): ApiFetch? {
        val req = Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "AsukaMujica/$currentVersion")
            .apply { if (cachedEtag.isNotEmpty()) header("If-None-Match", cachedEtag) }
            .get()
            .build()
        return runCatching {
            client.newCall(req).execute().use { res ->
                when (res.code) {
                    304 -> {
                        if (cachedJson.isEmpty()) return null
                        val info = parse(cachedJson) ?: return null
                        val etag = res.header("ETag")?.trim().orEmpty().ifEmpty { cachedEtag }
                        ApiFetch(info, etag, cachedJson)
                    }
                    200 -> {
                        val source = res.body.source()
                        if (source.request(MAX_RESPONSE_BYTES + 1L)) return null
                        val body = source.buffer.readUtf8()
                        val info = parse(body) ?: return null
                        val etag = res.header("ETag")?.trim().orEmpty()
                        ApiFetch(info, etag, body)
                    }
                    else -> null
                }
            }
        }.getOrNull()
    }

    private fun probeWebLatest(client: OkHttpClient, webLatestUrl: String, currentVersion: String): JSONObject? {
        val req = Request.Builder()
            .url(webLatestUrl)
            .header("User-Agent", "AsukaMujica/$currentVersion")
            .head()
            .build()
        return runCatching {
            client.newCall(req).execute().use { res ->
                if (res.code != 301 && res.code != 302) return null
                val loc = res.header("Location").orEmpty()
                val tag = extractTagFromLocation(loc)
                if (tag.isEmpty()) return null
                val releaseUrl = "$RELEASES_URL/tag/$tag"
                buildInfoJson(
                    currentVersion = currentVersion,
                    latestVersion = tag,
                    releaseUrl = releaseUrl,
                    downloadUrl = releaseUrl,
                    releaseNotes = "",
                    publishedAt = "",
                )
            }
        }.getOrNull()
    }

    // ---- pure JVM-testable parsing & version math ----------------------------------------

    internal fun parseReleasePayload(
        rawJson: String,
        currentVersion: String,
        supportedAbis: Array<String>,
    ): JSONObject? = runCatching {
        val obj = JSONObject(rawJson)
        val tag = obj.optString("tag_name").trim()
        if (tag.isEmpty()) return null
        val htmlUrl = obj.optString("html_url").trim().takeIf(::isAllowedUpdateUrl) ?: "$RELEASES_URL/tag/$tag"
        val assets = obj.optJSONArray("assets")
        val apkAsset = pickApkAsset(assets, supportedAbis)
        val downloadUrl = apkAsset?.downloadUrl?.ifEmpty { htmlUrl } ?: htmlUrl
        val checksumUrl = pickChecksumUrl(assets)
        val notes = obj.optString("body").trim().let {
            if (it.length > MAX_NOTES_CHARS) it.substring(0, MAX_NOTES_CHARS) + "…" else it
        }
        val publishedAt = obj.optString("published_at").trim()
        buildInfoJson(
            currentVersion = currentVersion,
            latestVersion = tag,
            releaseUrl = htmlUrl,
            downloadUrl = downloadUrl,
            releaseNotes = notes,
            publishedAt = publishedAt,
            apkAssetName = apkAsset?.name.orEmpty(),
            apkSizeBytes = apkAsset?.sizeBytes ?: 0L,
            checksumUrl = checksumUrl,
        )
    }.getOrNull()

    /** Pre-release channel: the highest-SemVer published release in a `/releases` list (drafts and untagged skipped). */
    internal fun parseReleaseListPayload(
        rawJson: String,
        currentVersion: String,
        supportedAbis: Array<String>,
    ): JSONObject? = runCatching {
        val list = JSONArray(rawJson)
        var best: JSONObject? = null
        for (i in 0 until list.length()) {
            val r = list.optJSONObject(i) ?: continue
            val tag = r.optString("tag_name").trim()
            if (r.optBoolean("draft", false) || tag.isEmpty() || parseSemVer(tag) == null) continue
            if (best == null || isNewerVersion(tag, best.optString("tag_name"))) best = r
        }
        best?.let { parseReleasePayload(it.toString(), currentVersion, supportedAbis) }
    }.getOrNull()

    private fun buildInfoJson(
        currentVersion: String,
        latestVersion: String,
        releaseUrl: String,
        downloadUrl: String,
        releaseNotes: String,
        publishedAt: String,
        apkAssetName: String = "",
        apkSizeBytes: Long = 0L,
        checksumUrl: String = "",
    ): JSONObject = JSONObject()
        .put("currentVersion", normalizeTag(currentVersion))
        .put("latestVersion", normalizeTag(latestVersion))
        .put("hasUpdate", isNewerVersion(latestVersion, currentVersion))
        .put("releaseUrl", releaseUrl)
        .put("downloadUrl", downloadUrl)
        .put("releaseNotes", releaseNotes)
        .put("publishedAt", publishedAt)
        .put("apkAssetName", apkAssetName)
        .put("apkSizeBytes", apkSizeBytes)
        .put("checksumUrl", checksumUrl)

    internal fun normalizeTag(raw: String): String {
        val s = raw.trim().removePrefix("v").removePrefix("V")
        return if (s.isEmpty()) "" else "v$s"
    }

    internal fun extractTagFromLocation(location: String): String {
        val marker = "/releases/tag/"
        val idx = location.indexOf(marker)
        if (idx < 0) return ""
        val tail = location.substring(idx + marker.length).trim()
        val cut = tail.indexOfAny(charArrayOf('?', '#', '/', '"', '\'', '<', '>', ' ', '\t', '\r', '\n'))
        return if (cut >= 0) tail.substring(0, cut) else tail
    }

    /** Returns the canonical URL string iff [raw] is the official GitHub repository or release link on HTTPS 443 with no userinfo. */
    internal fun canonicalAllowedUpdateUrl(raw: String): String? {
        val u = raw.trim().toHttpUrlOrNull() ?: return null
        if (!u.isHttps || u.port != 443) return null
        if (u.username.isNotEmpty() || u.password.isNotEmpty()) return null
        if (!u.host.equals("github.com", ignoreCase = true)) return null
        val path = u.encodedPath.lowercase()
        val repoRoot = "/${REPO.lowercase()}"
        val releasesPrefix = "$repoRoot/releases"
        val allowed = path == repoRoot || path == "$repoRoot/" ||
            path == releasesPrefix || path.startsWith("$releasesPrefix/")
        if (!allowed) return null
        return u.toString()
    }

    /** Strictly allows official Asuka Mujica GitHub release/download HTTPS links only. */
    fun isAllowedUpdateUrl(raw: String): Boolean = canonicalAllowedUpdateUrl(raw) != null

    /** Strictly allows official GitHub release asset `.apk` download HTTPS links. */
    fun isAllowedApkDownloadUrl(raw: String): Boolean {
        val canonical = canonicalAllowedUpdateUrl(raw) ?: return false
        val path = canonical.toHttpUrlOrNull()?.encodedPath?.lowercase() ?: return false
        return path.contains("/releases/download/") && path.endsWith(".apk")
    }

    internal data class ApkAsset(val name: String, val downloadUrl: String, val sizeBytes: Long)

    private fun matchesAbiToken(assetLower: String, abiLower: String): Boolean {
        if (abiLower.isEmpty()) return false
        fun isIdent(c: Char): Boolean = c.isLetterOrDigit() || c == '_'
        var idx = assetLower.indexOf(abiLower)
        while (idx >= 0) {
            val leftOk = idx == 0 || !isIdent(assetLower[idx - 1])
            val end = idx + abiLower.length
            val rightOk = end == assetLower.length || !isIdent(assetLower[end])
            if (leftOk && rightOk) return true
            idx = assetLower.indexOf(abiLower, idx + 1)
        }
        return false
    }

    /** Picks the best ABI-matched `.apk` asset from a GitHub release `assets` array. */
    internal fun pickApkAsset(assets: JSONArray?, supportedAbis: Array<String>): ApkAsset? {
        if (assets == null || assets.length() == 0) return null
        val apks = ArrayList<Pair<String, ApkAsset>>()
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name").trim()
            val url = a.optString("browser_download_url").trim()
            val size = a.optLong("size", 0L).coerceAtLeast(0L)
            if (name.endsWith(".apk", ignoreCase = true) && isAllowedApkDownloadUrl(url)) {
                apks += name.lowercase() to ApkAsset(name = name, downloadUrl = url, sizeBytes = size)
            }
        }
        if (apks.isEmpty()) return null
        for (abi in supportedAbis) {
            val needle = abi.trim().lowercase()
            if (needle.isEmpty()) continue
            apks.firstOrNull { (lower, _) -> matchesAbiToken(lower, needle) }?.let { return it.second }
        }
        apks.firstOrNull { (lower, _) -> matchesAbiToken(lower, "universal") }?.let { return it.second }
        return null
    }

    /** Picks an allowlisted SHA-256 checksum manifest asset (e.g. `SHA256SUMS.txt`) from release assets. */
    internal fun pickChecksumUrl(assets: JSONArray?): String {
        if (assets == null || assets.length() == 0) return ""
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name").trim().lowercase()
            val url = a.optString("browser_download_url").trim()
            if ((name == "sha256sums.txt" || name == "sha256sum.txt" || name == "checksums.txt") &&
                isAllowedUpdateUrl(url)
            ) {
                return url
            }
        }
        return ""
    }

    /** Picks the best ABI-matched `.apk` download URL from a GitHub release `assets` array. */
    fun pickApkDownloadUrl(assets: JSONArray?, supportedAbis: Array<String>): String =
        pickApkAsset(assets, supportedAbis)?.downloadUrl.orEmpty()

    private data class SemVer(val major: Int, val minor: Int, val patch: Int, val prerelease: String)

    private fun parseSemVer(raw: String): SemVer? {
        val clean = raw.trim().removePrefix("v").removePrefix("V").substringBefore('+')
        if (clean.isEmpty()) return null
        val core = clean.substringBefore('-')
        val pre = if ('-' in clean) clean.substringAfter('-') else ""
        val parts = core.split('.')
        if (parts.isEmpty() || parts.size > 4) return null
        val nums = parts.map { it.toIntOrNull() ?: return null }
        return SemVer(
            major = nums[0],
            minor = nums.getOrElse(1) { 0 },
            patch = nums.getOrElse(2) { 0 },
            prerelease = pre,
        )
    }

    /** True when [latest] is strictly newer than [current] under SemVer rules. */
    fun isNewerVersion(latest: String, current: String): Boolean {
        val l = parseSemVer(latest) ?: return false
        val c = parseSemVer(current) ?: return false
        if (l.major != c.major) return l.major > c.major
        if (l.minor != c.minor) return l.minor > c.minor
        if (l.patch != c.patch) return l.patch > c.patch
        if (l.prerelease == c.prerelease) return false
        if (l.prerelease.isEmpty()) return true // stable > prerelease
        if (c.prerelease.isEmpty()) return false // prerelease < stable
        return comparePrerelease(l.prerelease, c.prerelease) > 0
    }

    private fun comparePrerelease(a: String, b: String): Int {
        val pa = a.split('.')
        val pb = b.split('.')
        val len = minOf(pa.size, pb.size)
        for (i in 0 until len) {
            val na = pa[i].toIntOrNull()
            val nb = pb[i].toIntOrNull()
            val cmp = when {
                na != null && nb != null -> na.compareTo(nb)
                na != null -> -1
                nb != null -> 1
                else -> pa[i].compareTo(pb[i])
            }
            if (cmp != 0) return cmp
        }
        return pa.size.compareTo(pb.size)
    }
}

package mygo_core.runtime

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mygo_core.AppUpdateDownloadState
import mygo_core.CallResult
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Streams verified Asuka Mujica APK updates from official GitHub Release assets
 * into app-private `cacheDir/app-updates/`, validates ZIP header + SHA-256 +
 * Android package identity, and hands off installation via [FileProvider].
 */
object AppUpdateDownloader {
    private const val TAG = "MyGoAppUpdater"
    private const val UPDATES_SUBDIR = "app-updates"
    private const val MAX_APK_BYTES = 200L * 1024L * 1024L
    private const val MAX_CHECKSUM_BYTES = 64L * 1024L
    private const val PROGRESS_MIN_INTERVAL_MS = 100L
    private const val PROGRESS_MIN_BYTES = 256L * 1024L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateFlow = MutableStateFlow(idleState())
    private val lock = Any()
    private val genCounter = AtomicLong(0L)

    @Volatile private var activeJob: Job? = null
    @Volatile private var activeCall: Call? = null
    @Volatile private var activeKey: String = ""
    @Volatile private var readyFile: File? = null

    private val downloadClient: OkHttpClient by lazy {
        HeadersStay.marketplaceArtworkClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    fun idleState(): AppUpdateDownloadState = AppUpdateDownloadState(status = "idle")
    fun currentState(): AppUpdateDownloadState = stateFlow.value

    suspend fun watchDownload(onState: (AppUpdateDownloadState) -> Unit) {
        stateFlow.collect { snapshot -> withContext(Dispatchers.Main.immediate) { onState(snapshot) } }
    }

    /** Schedules an in-app APK download (or reuses a verified cached APK) on a background scope. */
    fun startDownload(
        context: Context,
        version: String,
        downloadUrl: String,
        checksumUrl: String,
        assetName: String,
        client: OkHttpClient = downloadClient,
        cacheRootOverride: File? = null,
        verifyApkPackage: (File) -> Boolean = { file -> matchesInstalledPackage(context, file) },
    ): CallResult {
        val canonicalApkUrl = AppUpdateChecker.canonicalAllowedUpdateUrl(downloadUrl)
        if (canonicalApkUrl == null || !AppUpdateChecker.isAllowedApkDownloadUrl(canonicalApkUrl)) {
            return CallResult(ok = false, code = "unavailable", message = "invalid_download_url", data = "")
        }
        val canonicalChecksumUrl = if (checksumUrl.isBlank()) "" else {
            AppUpdateChecker.canonicalAllowedUpdateUrl(checksumUrl)
                ?: return CallResult(ok = false, code = "unavailable", message = "invalid_checksum_url", data = "")
        }
        val cleanVersion = AppUpdateChecker.normalizeTag(version)
        val safeFileName = safeApkFileName(cleanVersion, assetName)
        val requestKey = "$cleanVersion|$canonicalApkUrl|$safeFileName"

        val myGen: Long
        val priorJob: Job?
        val priorCall: Call?
        synchronized(lock) {
            val current = stateFlow.value
            if (activeJob?.isActive == true && activeKey == requestKey &&
                (current.status == "downloading" || current.status == "verifying")
            ) {
                return CallResult(ok = true, code = "", message = "", data = "already_running")
            }
            myGen = genCounter.incrementAndGet()
            priorJob = activeJob
            priorCall = activeCall
            activeCall = null
            activeKey = requestKey
            readyFile = null
            stateFlow.value = AppUpdateDownloadState(status = "downloading", version = cleanVersion, fileName = safeFileName)
            activeJob = scope.launch {
                runDownload(
                    gen = myGen,
                    context = context,
                    version = cleanVersion,
                    downloadUrl = canonicalApkUrl,
                    checksumUrl = canonicalChecksumUrl,
                    assetName = assetName.trim().ifEmpty { safeFileName },
                    safeFileName = safeFileName,
                    client = client,
                    cacheRoot = cacheRootOverride ?: context.cacheDir,
                    verifyApkPackage = verifyApkPackage,
                )
            }
        }
        priorCall?.cancel()
        priorJob?.cancel()
        return CallResult(ok = true, code = "", message = "", data = "started")
    }

    fun cancelDownload() {
        val job: Job?
        val call: Call?
        synchronized(lock) {
            genCounter.incrementAndGet()
            job = activeJob
            call = activeCall
            activeJob = null
            activeCall = null
            activeKey = ""
            val prev = stateFlow.value
            if (prev.status == "downloading" || prev.status == "verifying") {
                stateFlow.value = AppUpdateDownloadState(
                    status = "cancelled",
                    version = prev.version,
                    fileName = prev.fileName,
                    errorCode = "cancelled",
                )
            }
        }
        call?.cancel()
        job?.cancel()
    }

    /** Hands off the verified update APK to Android's package installer via [FileProvider]. */
    fun installReadyApk(context: Context, openSettingsIfDenied: Boolean): CallResult {
        val current = stateFlow.value
        val file = readyFile
        if ((current.status != "ready" && current.status != "permissionRequired") ||
            file == null || !file.isFile || file.length() <= 0L
        ) {
            return CallResult(ok = false, code = "notFound", message = "update_apk_missing", data = "")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            stateFlow.value = current.copy(status = "permissionRequired", errorCode = "", errorMessage = "")
            if (!openSettingsIfDenied) {
                return CallResult(ok = false, code = "setup", message = "install_permission_required", data = "")
            }
            return runCatching {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    "package:${context.packageName}".toUri(),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(settingsIntent)
                CallResult(ok = true, code = "", message = "", data = "settings_opened")
            }.getOrElse { e ->
                Log.w(TAG, "open unknown sources settings failed: ${e.javaClass.simpleName}")
                CallResult(ok = false, code = "unavailable", message = "install_settings_failed", data = "")
            }
        }

        return runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.update_provider", file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            if (stateFlow.value.status == "permissionRequired") {
                stateFlow.value = current.copy(status = "ready", errorCode = "", errorMessage = "")
            }
            CallResult(ok = true, code = "", message = "", data = "launched")
        }.getOrElse { e ->
            Log.w(TAG, "launch package installer failed: ${e.javaClass.simpleName}")
            CallResult(ok = false, code = "internalError", message = "installer_launch_failed", data = "")
        }
    }

    private suspend fun runDownload(
        gen: Long,
        context: Context,
        version: String,
        downloadUrl: String,
        checksumUrl: String,
        assetName: String,
        safeFileName: String,
        client: OkHttpClient,
        cacheRoot: File,
        verifyApkPackage: (File) -> Boolean,
    ) {
        val updatesDir = File(cacheRoot, UPDATES_SUBDIR).apply { mkdirs() }
        val finalFile = File(updatesDir, safeFileName)
        val partFile = File(updatesDir, "$safeFileName.part")

        try {
            val canonicalDir = updatesDir.canonicalFile
            if (finalFile.canonicalFile.parentFile != canonicalDir || partFile.canonicalFile.parentFile != canonicalDir) {
                throw IOException("invalid_update_path")
            }

            val appVersion = AppUpdateChecker.installedVersion(context)
            val expectedSha = if (checksumUrl.isNotEmpty()) {
                val manifest = fetchChecksumManifest(gen, client, checksumUrl, appVersion)
                parseChecksumForAsset(manifest, assetName) ?: throw ChecksumException("checksum_missing")
            } else null

            // Reuse verified cached APK if already downloaded for this version.
            if (finalFile.isFile && finalFile.length() > 0L && hasZipMagic(finalFile)) {
                emitIfCurrent(gen, AppUpdateDownloadState("verifying", version, safeFileName, finalFile.length(), finalFile.length()))
                val cachedSha = computeSha256Hex(finalFile)
                if ((expectedSha == null || cachedSha.equals(expectedSha, ignoreCase = true)) && verifyApkPackage(finalFile)) {
                    markReady(gen, finalFile, version, safeFileName, finalFile.length(), cachedSha)
                    return
                }
                finalFile.delete()
            }

            updatesDir.listFiles()?.forEach { if (it.isFile && it != finalFile) it.delete() }
            partFile.delete()

            val call = client.newCall(
                Request.Builder().url(downloadUrl).header("User-Agent", "AsukaMujica/$appVersion").get().build(),
            )
            if (!registerCall(gen, call)) { call.cancel(); return }

            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            var bytesRead = 0L
            call.execute().use { res ->
                if (!res.isSuccessful) throw IOException("http_${res.code}")
                val contentLength = res.body.contentLength()
                if (contentLength > MAX_APK_BYTES) throw IOException("apk_too_large")
                totalBytes = contentLength.coerceAtLeast(0L)
                emitIfCurrent(gen, AppUpdateDownloadState("downloading", version, safeFileName, 0L, totalBytes))

                var lastEmitAt = 0L
                var lastEmitBytes = 0L
                val buf = ByteArray(16 * 1024)
                res.body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        while (true) {
                            kotlin.coroutines.coroutineContext.ensureActive()
                            if (genCounter.get() != gen) throw CancellationException("superseded")
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            bytesRead += n
                            if (bytesRead > MAX_APK_BYTES) throw IOException("apk_too_large")
                            digest.update(buf, 0, n)
                            output.write(buf, 0, n)
                            val now = System.currentTimeMillis()
                            if (now - lastEmitAt >= PROGRESS_MIN_INTERVAL_MS || bytesRead - lastEmitBytes >= PROGRESS_MIN_BYTES) {
                                lastEmitAt = now
                                lastEmitBytes = bytesRead
                                emitIfCurrent(gen, AppUpdateDownloadState("downloading", version, safeFileName, bytesRead, totalBytes))
                            }
                        }
                        output.fd.sync()
                    }
                }
                if (contentLength >= 0L && bytesRead != contentLength) throw IOException("truncated_download")
                if (bytesRead <= 0L) throw IOException("empty_download")
            }

            val finalTotal = if (totalBytes > 0L) totalBytes else bytesRead
            emitIfCurrent(gen, AppUpdateDownloadState("verifying", version, safeFileName, bytesRead, finalTotal))

            if (!hasZipMagic(partFile)) throw ChecksumException("invalid_apk_archive")
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha != null && !actualSha.equals(expectedSha, ignoreCase = true)) {
                throw ChecksumException("checksum_mismatch")
            }
            if (!verifyApkPackage(partFile)) throw ChecksumException("package_mismatch")

            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            markReady(gen, finalFile, version, safeFileName, bytesRead, actualSha)
        } catch (_: CancellationException) {
            partFile.delete()
        } catch (e: ChecksumException) {
            partFile.delete()
            Log.w(TAG, "update verification failed: ${e.reason}")
            emitFailed(gen, version, safeFileName, "checksum", e.reason)
        } catch (e: Throwable) {
            partFile.delete()
            if (genCounter.get() == gen) {
                Log.w(TAG, "update download failed: ${e.javaClass.simpleName}")
                emitFailed(gen, version, safeFileName, "unavailable", e.message?.take(64).orEmpty())
            }
        } finally {
            clearActiveCall(gen)
        }
    }

    private fun fetchChecksumManifest(gen: Long, client: OkHttpClient, url: String, appVersion: String): String {
        val call = client.newCall(
            Request.Builder().url(url).header("User-Agent", "AsukaMujica/$appVersion").get().build(),
        )
        if (!registerCall(gen, call)) { call.cancel(); throw CancellationException("superseded") }
        return call.execute().use { res ->
            if (!res.isSuccessful) throw IOException("checksum_http_${res.code}")
            val source = res.body.source()
            if (source.request(MAX_CHECKSUM_BYTES + 1L)) throw IOException("checksum_too_large")
            source.buffer.readUtf8()
        }
    }

    private fun registerCall(gen: Long, call: Call): Boolean = synchronized(lock) {
        if (genCounter.get() != gen) return@synchronized false
        activeCall = call
        true
    }

    private fun clearActiveCall(gen: Long) {
        synchronized(lock) { if (genCounter.get() == gen) activeCall = null }
    }

    private fun emitIfCurrent(gen: Long, next: AppUpdateDownloadState) {
        synchronized(lock) { if (genCounter.get() == gen) stateFlow.value = next }
    }

    private fun markReady(gen: Long, file: File, version: String, fileName: String, sizeBytes: Long, sha256: String) {
        synchronized(lock) {
            if (genCounter.get() == gen) {
                readyFile = file
                stateFlow.value = AppUpdateDownloadState("ready", version, fileName, sizeBytes, sizeBytes, sha256)
            }
        }
    }

    private fun emitFailed(gen: Long, version: String, fileName: String, code: String, message: String) {
        synchronized(lock) {
            if (genCounter.get() == gen) {
                readyFile = null
                stateFlow.value = AppUpdateDownloadState("failed", version, fileName, 0L, 0L, "", code, message)
            }
        }
    }

    private class ChecksumException(val reason: String) : IOException(reason)

    // ---- Pure JVM-testable helpers ------------------------------------------------

    internal fun safeApkFileName(version: String, assetName: String): String {
        val candidate = assetName.substringAfterLast('/').substringAfterLast('\\').trim()
        val raw = if (candidate.endsWith(".apk", ignoreCase = true) && candidate.length > 4) candidate
        else "AsukaMujica-${AppUpdateChecker.normalizeTag(version).ifEmpty { "update" }}.apk"
        val cleaned = buildString(raw.length) {
            for (c in raw) if (c.isLetterOrDigit() || c == '.' || c == '-' || c == '_') append(c)
        }.trimStart('.')
        return if (cleaned.endsWith(".apk", ignoreCase = true) && cleaned.length > 4) cleaned else "AsukaMujica-update.apk"
    }

    /** Parses a `sha256sum`-style manifest and returns the lowercase 64-hex digest for [assetName], or null. */
    internal fun parseChecksumForAsset(manifest: String, assetName: String): String? {
        val target = assetName.substringAfterLast('/').substringAfterLast('\\').trim()
        if (target.isEmpty()) return null
        for (rawLine in manifest.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val spaceIdx = line.indexOfFirst { it == ' ' || it == '\t' }
            if (spaceIdx != 64) continue
            val hash = line.substring(0, 64).lowercase()
            if (!isHex64(hash)) continue
            val fileBase = line.substring(spaceIdx).trim().removePrefix("*").trim()
                .substringAfterLast('/').substringAfterLast('\\')
            if (fileBase.equals(target, ignoreCase = true)) return hash
        }
        return null
    }

    internal fun isHex64(s: String): Boolean =
        s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    internal fun hasZipMagic(file: File): Boolean = runCatching {
        if (!file.isFile || file.length() < 4L) return@runCatching false
        val h = ByteArray(4)
        FileInputStream(file).use { if (it.read(h) != 4) return@runCatching false }
        h[0] == 0x50.toByte() && h[1] == 0x4B.toByte() && h[2] == 0x03.toByte() && h[3] == 0x04.toByte()
    }.getOrDefault(false)

    internal fun computeSha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun matchesInstalledPackage(context: Context, apkFile: File): Boolean = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
        }
        info != null && info.packageName == context.packageName
    }.getOrDefault(false)

    internal suspend fun awaitActiveJobForTest() { activeJob?.join() }

    internal fun resetForTest() {
        cancelDownload()
        synchronized(lock) { readyFile = null; stateFlow.value = idleState() }
    }
}

package mygo_core.runtime

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mygo_core.MyGoError
import mygo_core.MyGoException
import mygo_core.runtime.ArtworkCachePaths.Companion.artworkGenDir
import mygo_core.runtime.ArtworkCachePaths.Companion.artworkLocalPathFor
import mygo_core.runtime.ArtworkCachePaths.Companion.downscaleArtworkFile
import mygo_core.runtime.ArtworkCachePaths.Companion.purgeOtherGens
import mygo_core.runtime.ArtworkCachePaths.Companion.sha256
import mygo_core.runtime.BridgeCoordinator.ARTWORK_DIR
import mygo_core.runtime.BridgeCoordinator.ARTWORK_MIN_PX
import mygo_core.runtime.BridgeCoordinator.TAG
import mygo_core.runtime.BridgeErrors.bridgeError
import mygo_core.runtime.BridgeErrors.describeSanitized
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/**
 * MyGoHost.resolveArtwork: covers fetched with their plugin's image headers
 * into [ArtworkCachePaths]' per-generation directories, answered only while
 * the generation they were resolved under is current ([SessionGenTracker]
 * through the sessionGen lambda). Everything else comes in as lambdas read
 * at call time.
 */
internal class ArtworkResolver(
    private val contextOf: () -> Context,
    private val cacheDirOf: () -> File,
    private val pluginsDirOf: () -> File,
    private val pluginDir: (String) -> File?,
    private val sessionGen: (String) -> Long,
    private val headersMap: (String, String, String) -> Map<String, String>,
    private val cache: ArtworkCachePaths,
) {
    private val context: Context get() = contextOf()
    private val cacheDir: File get() = cacheDirOf()
    private val pluginsDir: File get() = pluginsDirOf()

    private val artworkLocks = ConcurrentHashMap<String, Mutex>()

    private val artworkMaxPx: Int by lazy {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        adaptiveArtworkMaxPx(am?.isLowRamDevice ?: true, Build.VERSION.SDK_INT)
    }

    /** MyGoHost.resolveArtwork: a host-validated local path, or "" (never throws). */
    suspend fun resolveArtwork(pluginId: String, url: String, sizePx: Long): String = try {
        resolveArtworkFor(pluginId, url, sizePx, null)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Log.d(TAG, "artwork not resolved: ${describeSanitized(t)}")
        ""
    }

    /**
     * The cover [resolveArtworkFor] already cached for (pluginId, url, sizePx)
     * under the plugin's CURRENT generation, or "": a local file check only,
     * never a fetch, so a synchronous handoff (Listen Together entry/exit) can
     * keep showing a cover the UI resolved before without a blank frame.
     */
    fun cachedArtworkFor(pluginId: String, url: String, sizePx: Long): String = try {
        val targetPx = artworkBucketPx(sizePx, artworkMaxPx)
        val expanded = expandSize(url, targetPx)
        val gen = sessionGen(pluginId)
        when {
            expanded.isEmpty() -> ""
            expanded.toHttpUrlOrNull() == null ->
                artworkLocalPathFor(expanded, pluginId, gen, listOf(File(cacheDir, ARTWORK_DIR)), pluginDir(pluginId), pluginsDir)
            else -> {
                val key = sha256("$expanded|$pluginId|$gen|$targetPx")
                cache.cachedArtwork(pluginId, key) ?: File(artworkGenDir(File(cacheDir, ARTWORK_DIR), pluginId, gen), key)
                    .takeIf { it.isFile && it.length() > 0L }?.absolutePath?.also { cache.rememberArtwork(pluginId, key, it) }.orEmpty()
            }
        }
    } catch (t: Throwable) {
        ""
    }

    private fun expandSize(url: String, targetPx: Int): String = url.trim()
        .replace("{size}", targetPx.toString())
        .replace("%7Bsize%7D", targetPx.toString())
        .replace("%7bsize%7d", targetPx.toString())

    /**
     * Fetches url (its {size} placeholder expanded to the size's bucket) with
     * the plugin's image requestHeaders and returns a local file path, cached
     * per (url, plugin, session generation, size bucket) in that plugin's and
     * generation's own directory (and remembered in memory), so the UI and
     * media notifications share covers without one account's ever showing for
     * another.
     *
     * [sessionGen]: the generation a load captured (its LoadContext); null for
     * the current one. A captured generation that is no longer current yields
     * "" (the cover would belong to a superseded identity), and so does a
     * download during which the generation changed (its file is discarded).
     *
     * A local path is only ever answered when it is a file inside THIS
     * plugin's CURRENT generation's artwork directory, or a regular, readable
     * file inside the plugin's own installed directory ([artworkLocalPathFor]).
     */
    suspend fun resolveArtworkFor(pluginId: String, url: String, sizePx: Long, sessionGen: Long?): String =
        withContext(Dispatchers.IO) {
            val targetPx = artworkBucketPx(sizePx, artworkMaxPx)
            val expanded = expandSize(url, targetPx)
            if (expanded.isEmpty()) return@withContext ""
            val gen = sessionGen(pluginId)
            if (sessionGen != null && sessionGen != gen) return@withContext ""
            // Published only while the generation it was resolved under is still the plugin's.
            val stillCurrent = { sessionGen(pluginId) == gen }
            val httpUrl = expanded.toHttpUrlOrNull()
            if (httpUrl == null) {
                val root = File(cacheDir, ARTWORK_DIR)
                val local = artworkLocalPathFor(expanded, pluginId, gen, listOf(root), pluginDir(pluginId), pluginsDir)
                if (local.isEmpty()) Log.w(TAG, "rejected a local artwork path outside the plugin's directories")
                return@withContext if (local.isNotEmpty() && stillCurrent()) local else ""
            }

            val key = sha256("$expanded|$pluginId|$gen|$targetPx")
            cache.cachedArtwork(pluginId, key)?.let { return@withContext it }
            val dir = artworkGenDir(File(cacheDir, ARTWORK_DIR), pluginId, gen).apply { mkdirs() }
            val file = File(dir, key)
            val publish = {
                if (stillCurrent()) file.absolutePath.also { cache.rememberArtwork(pluginId, key, it) } else ""
            }
            if (file.length() > 0L) return@withContext publish()

            artworkLocks.computeIfAbsent(key) { Mutex() }.withLock {
                try {
                    if (file.length() > 0L) return@withLock publish()
                    if (!fetchArtwork(httpUrl, expanded, pluginId, dir, file, targetPx, stillCurrent)) return@withLock ""
                    // Covers of older generations (written after their purge) go.
                    purgeOtherGens(File(cacheDir, ARTWORK_DIR), pluginId, gen)
                    publish()
                } finally {
                    artworkLocks.remove(key)
                }
            }
        }

    /**
     * Downloads httpUrl into file (through a temp file in dir). The download is
     * only published (renamed into place) while [publish] still says yes (its
     * session generation is still the plugin's); otherwise the temp file is
     * deleted and false answered.
     */
    private fun fetchArtwork(
        httpUrl: HttpUrl,
        expanded: String,
        pluginId: String,
        dir: File,
        file: File,
        targetPx: Int,
        publish: () -> Boolean,
    ): Boolean {
        val client = artworkClientFor(pluginId, httpUrl)
            ?: throw bridgeError(MyGoError.UNAVAILABLE, "marketplace artwork refused from ${httpUrl.scheme}://${httpUrl.host}")
        val headers = if (pluginId.isEmpty()) emptyMap() else headersMap(pluginId, expanded, "image")
        val tmp = File(dir, "${file.name}.${System.nanoTime()}.part")
        try {
            client.newCall(HeadersStay.get(httpUrl, headers)).execute().use { res ->
                if (!res.isSuccessful) {
                    throw bridgeError(MyGoError.UNAVAILABLE, "artwork HTTP ${res.code} for ${httpUrl.host}")
                }
                val body = res.body
                val declared = body.contentLength()
                if (declared > ARTWORK_MAX_BYTES) {
                    throw bridgeError(MyGoError.UNAVAILABLE, "artwork too large ($declared bytes)")
                }
                body.byteStream().use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > ARTWORK_MAX_BYTES) throw IOException("artwork exceeds $ARTWORK_MAX_BYTES bytes")
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            if (tmp.length() == 0L) throw IOException("empty artwork response")
            downscaleArtworkFile(tmp, targetPx)
            // The identity changed during the download: the cover is not this session's.
            if (!publish()) return false
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
            }
            if (!publish()) {
                file.delete()
                return false
            }
            return true
        } catch (e: MyGoException) {
            throw e
        } catch (e: IOException) {
            throw bridgeError(MyGoError.INTERNAL_ERROR, "artwork fetch failed: ${e.message}", e)
        } finally {
            tmp.delete()
        }
    }

    companion object {
        private const val ARTWORK_MAX_BYTES = 20L * 1024L * 1024L

        /** The largest cover dimension worth decoding: smaller on low-RAM devices and before API 28. */
        fun adaptiveArtworkMaxPx(isLowRam: Boolean, sdkInt: Int): Int = if (isLowRam || sdkInt < 28) 480 else 1200

        private val ARTWORK_BUCKETS = longArrayOf(128, 256, 384, 512, 768)

        /** The size bucket of a requested size (<= 0: the largest), so near-identical rows share one cover. */
        fun artworkBucketPx(requestedPx: Long, maxPx: Int): Int {
            if (requestedPx <= 0L) return maxPx
            val bucket = ARTWORK_BUCKETS.firstOrNull { it >= requestedPx } ?: maxPx.toLong()
            return bucket.coerceIn(ARTWORK_MIN_PX.toLong(), maxPx.toLong()).toInt()
        }

        /**
         * The client a cover of [httpUrl] is fetched with: a plugin's artwork
         * ([pluginId] non-empty) always [HeadersStay.client], unchanged; public
         * marketplace avatars [HeadersStay.marketplaceArtworkClient] (HTTPS-only,
         * allowing mirror CDN redirects without credentials), or null for non-HTTPS.
         */
        internal fun artworkClientFor(pluginId: String, httpUrl: HttpUrl): OkHttpClient? {
            if (pluginId.isNotEmpty()) return HeadersStay.client
            return if (httpUrl.isHttps) HeadersStay.marketplaceArtworkClient else null
        }
    }
}

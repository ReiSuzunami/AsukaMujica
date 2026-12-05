package mygo_core.runtime

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.scale
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Authenticated covers on disk: the per-plugin, per-generation cache
 * directories and their local-path whitelist, the cover downscaler, and the
 * in-memory map of resolved paths (the only state here). Knows nothing of
 * session generations' bookkeeping: callers pass the generation.
 */
internal class ArtworkCachePaths {
    /** Resolved cover paths per plugin, by their cache key (sha256 of url|plugin|gen|px). */
    private val artworkPaths = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

    internal fun rememberArtwork(pluginId: String, memoKey: String, path: String) {
        val m = artworkPaths.computeIfAbsent(pluginId) { ConcurrentHashMap() }
        if (m.size >= ARTWORK_MEMO_MAX) m.clear()
        m[memoKey] = path
    }

    internal fun rememberedArtwork(pluginId: String, memoKey: String): String? = artworkPaths[pluginId]?.get(memoKey)

    /**
     * A remembered cover path that is still a non-empty file; one that is gone
     * (the system or the user cleared the cache) is forgotten, to be fetched again.
     */
    internal fun cachedArtwork(pluginId: String, key: String): String? {
        val path = rememberedArtwork(pluginId, key) ?: return null
        if (File(path).let { it.isFile && it.length() > 0L }) return path
        artworkPaths[pluginId]?.remove(key, path)
        return null
    }

    internal fun forgetArtwork(pluginId: String) {
        artworkPaths.remove(pluginId)
    }

    /** [BridgeCoordinator.resetSessionStateForTest]'s part: every remembered cover path forgotten. */
    fun clear() {
        artworkPaths.clear()
    }

    /** Sampling and target dimensions for capping full-res covers before caching. */
    data class DownscalePlan(val inSampleSize: Int, val dstWidth: Int, val dstHeight: Int)

    companion object {
        private const val GEN_PREFIX = "gen_"
        private const val ARTWORK_MEMO_MAX = 512

        /** A file-name-safe, collision-free directory name for pluginId. */
        fun safePluginDirName(pluginId: String): String = sha256("plugin|$pluginId").take(32)

        fun artworkPluginDir(root: File, pluginId: String): File = File(root, safePluginDirName(pluginId))

        /** root/<safePluginId>/gen_<gen>: the only directory pluginId's covers of generation gen live in. */
        fun artworkGenDir(root: File, pluginId: String, gen: Long): File =
            File(artworkPluginDir(root, pluginId), "$GEN_PREFIX$gen")

        /**
         * Deletes every gen_* directory of pluginId under root strictly OLDER than
         * keepGen (as well as unrecognized entries), never touching keepGen or any
         * newer generation that may already have been created concurrently.
         */
        fun purgeOtherGens(root: File, pluginId: String, keepGen: Long) {
            artworkPluginDir(root, pluginId).listFiles()?.forEach { f ->
                val parsed = if (f.name.startsWith(GEN_PREFIX)) f.name.removePrefix(GEN_PREFIX).toLongOrNull() else null
                if (parsed == null || parsed < keepGen) f.deleteRecursively()
            }
        }

        /**
         * [artworkLocalPath] for pluginId under generation gen: the only cache
         * directories it may answer from are pluginId's gen_<gen> under each of
         * [cacheRoots] (never another plugin's, never an older generation's).
         */
        fun artworkLocalPathFor(
            ref: String,
            pluginId: String,
            gen: Long,
            cacheRoots: List<File>,
            pluginDir: File?,
            pluginsRoot: File?,
        ): String = artworkLocalPath(ref, pluginDir, cacheRoots.map { artworkGenDir(it, pluginId, gen) }, pluginsRoot)

        /**
         * The canonical path of a local artwork reference (`file://...`, an
         * absolute path, or a path relative to [pluginDir]) when it is a regular,
         * readable file strictly inside one of [cacheDirs] or inside [pluginDir]
         * (itself inside [pluginsRoot] when given); else "". `..`, symlinks out of
         * the directory and other schemes (content:, data:...) are all rejected.
         */
        fun artworkLocalPath(ref: String, pluginDir: File?, cacheDirs: List<File>, pluginsRoot: File? = null): String {
            val r = ref.trim()
            if (r.isEmpty()) return ""
            val path: String = when {
                r.startsWith("file://", ignoreCase = true) -> try {
                    java.net.URI(r).path ?: return ""
                } catch (_: Exception) {
                    return ""
                }
                r.startsWith("/") -> r
                Regex("^[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(r) -> return "" // another scheme
                else -> {
                    val dir = pluginDir ?: return ""
                    File(dir, r).path
                }
            }
            val file = try {
                File(path).canonicalFile
            } catch (_: IOException) {
                return ""
            }
            if (!file.isFile || !file.canRead()) return ""
            val target = file.path
            for (d in cacheDirs) {
                val base = canonicalOrNull(d) ?: continue
                if (target.startsWith(base + File.separator)) return target
            }
            val plugin = pluginDir?.let(::canonicalOrNull) ?: return ""
            if (pluginsRoot != null) {
                val root = canonicalOrNull(pluginsRoot) ?: return ""
                if (!plugin.startsWith(root + File.separator)) return ""
            }
            return if (target.startsWith(plugin + File.separator)) target else ""
        }

        private fun canonicalOrNull(f: File): String? = try {
            f.canonicalPath
        } catch (_: IOException) {
            null
        }

        /**
         * Computes a power-of-two decode sample factor and aspect-preserving target
         * bounds so oversized covers (e.g. 1500-3000px) never blow up Android 7.0
         * ART Java heap when loaded by the UI image cache. Returns null if the image
         * is already within [maxPx] or dimensions are invalid.
         */
        fun computeDownscalePlan(srcWidth: Int, srcHeight: Int, maxPx: Int): DownscalePlan? {
            if (srcWidth <= 0 || srcHeight <= 0 || maxPx <= 0) return null
            val maxDim = maxOf(srcWidth, srcHeight)
            if (maxDim <= maxPx) return null
            var sample = 1
            while (maxDim / (sample * 2) >= maxPx) {
                sample *= 2
            }
            val dstWidth: Int
            val dstHeight: Int
            if (srcWidth >= srcHeight) {
                dstWidth = maxPx
                dstHeight = maxOf(1, (srcHeight.toLong() * maxPx / srcWidth).toInt())
            } else {
                dstHeight = maxPx
                dstWidth = maxOf(1, (srcWidth.toLong() * maxPx / srcHeight).toInt())
            }
            return DownscalePlan(sample, dstWidth, dstHeight)
        }

        /**
         * Downscales [tmp] in place when its pixel dimensions exceed [maxPx].
         * No-op when BitmapFactory cannot decode the file (unsupported format or JVM tests).
         */
        fun downscaleArtworkFile(tmp: File, maxPx: Int) {
            val resized = File(tmp.parentFile, "${tmp.name}.rsz")
            var decoded: Bitmap? = null
            var scaled: Bitmap? = null
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(tmp.absolutePath, bounds)
                val plan = computeDownscalePlan(bounds.outWidth, bounds.outHeight, maxPx) ?: return
                val decodeOpts = BitmapFactory.Options().apply { inSampleSize = plan.inSampleSize }
                decoded = BitmapFactory.decodeFile(tmp.absolutePath, decodeOpts) ?: return
                val outBitmap = if (decoded.width > maxPx || decoded.height > maxPx) {
                    decoded.scale(plan.dstWidth, plan.dstHeight).also {
                        if (it !== decoded) scaled = it
                    }
                } else {
                    decoded
                }
                val format = if (outBitmap.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                val ok = resized.outputStream().use { out -> outBitmap.compress(format, 85, out) }
                if (ok && resized.length() > 0L) {
                    if (!resized.renameTo(tmp)) {
                        resized.copyTo(tmp, overwrite = true)
                        resized.delete()
                    }
                }
            } catch (_: Throwable) {
                // Keep original bytes if BitmapFactory is unavailable or cannot decode this format.
            } finally {
                scaled?.recycle()
                decoded?.recycle()
                resized.delete()
            }
        }

        fun sha256(s: String): String =
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}

package mygo_core.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import androidx.core.graphics.createBitmap
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException

/**
 * A small thread-safe LRU bounded by entry count and by total weight (a
 * bitmap's bytes). Evicted values are simply dropped, never recycled: a view
 * may still be drawing one, and the GC reclaims it once nothing does.
 */
class BoundedLru<K : Any, V : Any>(
    private val capacity: Int,
    private val maxWeight: Long,
    private val weigh: (V) -> Long,
) {
    private val map = LinkedHashMap<K, V>(capacity, 0.75f, true)
    private var weight = 0L

    @Synchronized fun get(key: K): V? = map[key]

    @Synchronized fun put(key: K, value: V) {
        map.put(key, value)?.let { weight -= weigh(it) }
        weight += weigh(value)
        val it = map.entries.iterator()
        while ((map.size > capacity || weight > maxWeight) && it.hasNext()) {
            val eldest = it.next()
            // The newest entry stays even alone over the weight bound (it is what's shown).
            if (eldest.key == key) break
            weight -= weigh(eldest.value)
            it.remove()
        }
    }

    @Synchronized fun size(): Int = map.size

    /** A snapshot of the keys, eldest first (the access order is left as it is). */
    @Synchronized fun keys(): List<K> = map.keys.toList()

    @Synchronized fun totalWeight(): Long = weight

    /** Drops eldest entries until size <= maxEntries and totalWeight <= maxTargetWeight. */
    @Synchronized fun trimTo(maxEntries: Int, maxTargetWeight: Long) {
        val targetCount = max(0, maxEntries)
        val targetWeight = max(0L, maxTargetWeight)
        if (targetCount == 0 || targetWeight == 0L) {
            clear()
            return
        }
        val it = map.entries.iterator()
        while ((map.size > targetCount || weight > targetWeight) && it.hasNext()) {
            val eldest = it.next()
            weight -= weigh(eldest.value)
            it.remove()
        }
    }

    @Synchronized fun clear() {
        map.clear()
        weight = 0L
    }
}

/**
 * Artwork decoding for the native image components: only host-validated files
 * (see [ThemePalette.validArtwork]: strictly inside `MyGoHost.resolveArtwork`'s
 * roots), subsampled within a pixel budget before any full decode, then
 * center-cropped into an exact square. The arithmetic is plain JVM code.
 */
object ArtworkBitmaps {
    /** The largest axis a frame's decoded artwork may have (px). */
    const val FRAME_MAX_DIM_PX = 1024
    /** The intermediate (subsampled) decode's pixel budget: 2048×2048. */
    const val MAX_INTERMEDIATE_PIXELS = 4_194_304L

    /**
     * A validated, decoded artwork: its square bitmap, the file it came from,
     * and any tones its processing measured (see [AmbientBackdropMath.tones]).
     */
    class Entry(val bitmap: Bitmap, val canonicalPath: String, val lastModified: Long, val tones: IntArray = IntArray(0))

    /** A decoded square after its component's processing (blur, tones). */
    class Processed(val bitmap: Bitmap, val tones: IntArray = IntArray(0))

    /**
     * Cache key: the VALIDATED file (canonical path and mtime, read just now)
     * and the square side it was decoded to; never the raw path a view was
     * given, so nothing can be looked up before the file is re-validated.
     */
    data class Key(val canonicalPath: String, val lastModified: Long, val sidePx: Int, val variant: Int = 0)

    /** A load's result: whether it came straight from the cache (no decode: nothing to fade in). */
    class Loaded<V : Any>(val value: V, val cached: Boolean)

    /**
     * The power-of-two inSampleSize for a w×h image that will be
     * center-cropped into a targetPx square: as coarse as keeps its SMALLER
     * axis at or above targetPx (crisp after the crop), then coarser until
     * its LARGER axis is within capPx (elongated images stay bounded); 0 for
     * invalid input.
     */
    fun cropSampleSize(width: Int, height: Int, targetPx: Int, capPx: Int): Int {
        if (width <= 0 || height <= 0 || targetPx <= 0 || capPx <= 0) return 0
        val smaller = min(width, height).toLong()
        val larger = max(width, height).toLong()
        var sample = 1L
        while ((smaller + 2 * sample - 1) / (2 * sample) >= targetPx && sample < (1L shl 30)) sample *= 2
        while ((larger + sample - 1) / sample > capPx && sample < (1L shl 30)) sample *= 2
        return sample.toInt()
    }

    /** The centered square (left, top, side) of a w×h image. */
    fun centerSquare(width: Int, height: Int): IntArray {
        val side = min(width, height)
        return intArrayOf((width - side) / 2, (height - side) / 2, side)
    }

    /**
     * Decodes a validated file into a sidePx×sidePx ARGB_8888 square
     * (center-cropped, bilinear), or null when it can't within the budgets.
     * Call off the main thread.
     */
    fun decodeSquare(file: File, sidePx: Int, capPx: Int): Bitmap? {
        if (sidePx <= 0) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val sample = cropSampleSize(bounds.outWidth, bounds.outHeight, sidePx, capPx)
        if (sample <= 0 ||
            !ThemePalette.isWithinPixelBudget(bounds.outWidth, bounds.outHeight, sample, MAX_INTERMEDIATE_PIXELS)
        ) {
            return null
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val src = BitmapFactory.decodeFile(file.path, opts) ?: return null
        try {
            val w = src.width
            val h = src.height
            // A decoder that ignored inSampleSize must not go past the budget either.
            if (w <= 0 || h <= 0 || w.toLong() * h.toLong() > MAX_INTERMEDIATE_PIXELS) return null
            val (left, top, side) = centerSquare(w, h).let { Triple(it[0], it[1], it[2]) }
            val out = createBitmap(sidePx, sidePx)
            Canvas(out).drawBitmap(
                src,
                Rect(left, top, left + side, top + side),
                Rect(0, 0, sidePx, sidePx),
                Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG),
            )
            // Mipmaps keep a large decode sharp (no shimmer) when the GPU draws it far smaller (306dp -> 48dp).
            out.setHasMipMap(true)
            return out
        } finally {
            src.recycle()
        }
    }

    /**
     * The value for the artwork at path: validated now, every time (strictly
     * inside [ThemePalette.artworkRoots], an existing readable regular file),
     * and only then looked up in cache by (canonical path, mtime, sidePx,
     * variant), else decoded and stored; null for an invalid, deleted or
     * purged file (whatever the cache still holds) or a failed decode. Call
     * off the main thread.
     */
    fun <V : Any> loadValidated(
        path: String,
        sidePx: Int,
        variant: Int,
        cache: BoundedLru<Key, V>,
        decode: (File, Key) -> V?,
    ): Loaded<V>? = loadValidated(path, sidePx, variant, ExactArtworkStore(cache), decode)

    /** [loadValidated] through any [ArtworkCacheStore] (e.g. [ArtworkTieredCache]): validated first, every time. */
    fun <V : Any> loadValidated(
        path: String,
        sidePx: Int,
        variant: Int,
        cache: ArtworkCacheStore<V>,
        decode: (File, Key) -> V?,
    ): Loaded<V>? = try {
        val file = ThemePalette.validArtwork(path, ThemePalette.artworkRoots())
        if (file == null) {
            null
        } else {
            val key = Key(file.path, file.lastModified(), sidePx, variant)
            val cached = cache.lookup(key)
            if (cached != null) {
                Loaded(cached, cached = true)
            } else {
                decode(file, key)?.let { v ->
                    cache.store(key, v)
                    Loaded(v, cached = false)
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }

    /** [loadValidated] for a decoded (and post-processed) square of sidePx; capPx bounds the subsampled decode. */
    fun load(
        path: String,
        sidePx: Int,
        variant: Int,
        cache: BoundedLru<Key, Entry>,
        capPx: Int,
        process: (Bitmap) -> Processed = { Processed(it) },
    ): Loaded<Entry>? = load(path, sidePx, variant, ExactArtworkStore(cache), capPx, process)

    /** [load] through any [ArtworkCacheStore]. */
    fun load(
        path: String,
        sidePx: Int,
        variant: Int,
        cache: ArtworkCacheStore<Entry>,
        capPx: Int,
        process: (Bitmap) -> Processed = { Processed(it) },
    ): Loaded<Entry>? = loadValidated(path, sidePx, variant, cache) { file, key ->
        decodeSquare(file, key.sidePx, capPx)?.let { process(it) }?.let { p ->
            Entry(p.bitmap, file.path, key.lastModified, p.tones)
        }
    }
}

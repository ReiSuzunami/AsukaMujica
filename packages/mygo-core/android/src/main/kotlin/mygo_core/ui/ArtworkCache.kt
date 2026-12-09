package mygo_core.ui

import kotlin.math.max
import kotlin.math.min

/**
 * A cache [ArtworkBitmaps.loadValidated] consults, only ever with a key built
 * from a file validated just now (canonical path and mtime).
 */
interface ArtworkCacheStore<V : Any> {
    /** The value for key, or one that serves it (see [ArtworkTieredCache]); null for none. */
    fun lookup(key: ArtworkBitmaps.Key): V?
    fun store(key: ArtworkBitmaps.Key, value: V)
}

/** A plain LRU as a cache store: exact keys only. */
internal class ExactArtworkStore<V : Any>(private val lru: BoundedLru<ArtworkBitmaps.Key, V>) : ArtworkCacheStore<V> {
    override fun lookup(key: ArtworkBitmaps.Key): V? = lru.get(key)
    override fun store(key: ArtworkBitmaps.Key, value: V) = lru.put(key, value)
}

/**
 * The artwork frames' decoded covers in two LRU tiers, so a few large hero
 * covers never push out the many list thumbnails: thumbnails (sides up to
 * [THUMB_MAX_SIDE_PX], [THUMB_CAPACITY] entries) and heroes (larger sides,
 * [HERO_CAPACITY] entries), each also bounded by bytes ([thumbMaxBytes],
 * [heroMaxBytes]). A lookup takes the exact side, else the smallest cached
 * decode of the same validated file and variant at least as large (a hero
 * already decoded serves a thumbnail of it at once).
 */
class ArtworkTieredCache<V : Any>(
    private val thumbBytes: Long,
    private val heroBytes: Long,
    weigh: (V) -> Long,
) : ArtworkCacheStore<V> {
    private val thumbs = BoundedLru<ArtworkBitmaps.Key, V>(THUMB_CAPACITY, thumbBytes, weigh)
    private val heroes = BoundedLru<ArtworkBitmaps.Key, V>(HERO_CAPACITY, heroBytes, weigh)
    private val thumbHits = java.util.concurrent.atomic.AtomicLong(0L)
    private val heroHits = java.util.concurrent.atomic.AtomicLong(0L)
    private val misses = java.util.concurrent.atomic.AtomicLong(0L)

    private fun tierFor(key: ArtworkBitmaps.Key): BoundedLru<ArtworkBitmaps.Key, V> =
        if (key.sidePx <= THUMB_MAX_SIDE_PX) thumbs else heroes

    override fun lookup(key: ArtworkBitmaps.Key): V? {
        val primary = tierFor(key)
        primary.get(key)?.let {
            if (primary === thumbs) thumbHits.incrementAndGet() else heroHits.incrementAndGet()
            return it
        }
        var best: ArtworkBitmaps.Key? = null
        var bestTier: BoundedLru<ArtworkBitmaps.Key, V>? = null
        for (tier in arrayOf(thumbs, heroes)) {
            for (k in tier.keys()) {
                if (k.canonicalPath != key.canonicalPath || k.lastModified != key.lastModified || k.variant != key.variant) continue
                if (k.sidePx < key.sidePx || (best != null && k.sidePx >= best.sidePx)) continue
                best = k
                bestTier = tier
            }
        }
        // Read through the tier: the larger entry counts as just used.
        val found = best?.let { bestTier?.get(it) }
        if (found != null) {
            if (bestTier === thumbs) thumbHits.incrementAndGet() else heroHits.incrementAndGet()
        } else {
            misses.incrementAndGet()
        }
        return found
    }

    override fun store(key: ArtworkBitmaps.Key, value: V) = tierFor(key).put(key, value)

    fun thumbSize(): Int = thumbs.size()
    fun heroSize(): Int = heroes.size()
    fun thumbWeightBytes(): Long = thumbs.totalWeight()
    fun heroWeightBytes(): Long = heroes.totalWeight()

    /** Trims UI-hidden bitmaps: keeps the latest hero (no flash on return) and shrinks thumbs to 25%. */
    fun trimForUiHidden() {
        heroes.trimTo(1, heroBytes)
        thumbs.trimTo(THUMB_CAPACITY / 4, thumbBytes / 4)
    }

    /** Clears both tiers on background memory pressure. */
    fun clearAll() {
        heroes.clear()
        thumbs.clear()
    }

    fun statsSummary(): String =
        "thumbs=${thumbs.size()}/${thumbs.totalWeight() / 1024}KB(hits=${thumbHits.get()}) " +
            "heroes=${heroes.size()}/${heroes.totalWeight() / 1024}KB(hits=${heroHits.get()}) misses=${misses.get()}"

    companion object {
        /** Decodes up to this side (px) are thumbnails (covers list rows and 144dp 3.5x cards); larger ones are heroes. */
        const val THUMB_MAX_SIDE_PX = 512
        const val THUMB_CAPACITY = 96
        const val HERO_CAPACITY = 4
        private const val MIB = 1024L * 1024L

        /** The thumbnail tier's bytes: 16 MiB, at most 1/16 of the heap, never under 4 MiB. */
        fun thumbMaxBytes(maxMemory: Long): Long = max(4 * MIB, min(16 * MIB, maxMemory / 16))

        /** The hero tier's bytes: 20 MiB, at most 1/12 of the heap, never under 8 MiB. */
        fun heroMaxBytes(maxMemory: Long): Long = max(8 * MIB, min(20 * MIB, maxMemory / 12))
    }
}

/**
 * How an artwork frame moves from one cover to the next, as plain JVM code:
 * on a track skip the current cover stays for up to [GRACE_CLEAR_MS] so a
 * quick decode crossfades straight into the new one (no flash of the
 * fallback); a blank path (a Listen Together handoff) holds it the same way,
 * so a path that follows within the window never flashes the fallback; a
 * failed load or an expired grace clears to the fallback at once.
 */
internal object ArtworkSwap {
    const val GRACE_CLEAR_MS = 150L

    /** What a finished load does to the frame. */
    enum class Arrival { CLEAR, KEEP, CROSSFADE, FADE_IN, APPEAR }

    /** A new or momentarily blank path: keep the shown cover through the grace window (only attached and with one shown). */
    fun holdDuringGrace(attached: Boolean, hasCover: Boolean): Boolean = attached && hasCover

    /** Detaching keeps the shown cover (re-validated on attach) unless it was only held through the grace window. */
    fun keepOnDetach(inGrace: Boolean): Boolean = !inGrace

    /**
     * loadedOk: validated and decoded; sameBitmap: the shown cover again;
     * inGrace: the previous path's cover still held; hasCover: one is shown;
     * cached: no decode happened; canAnimate: shown with animators on.
     */
    fun arrival(loadedOk: Boolean, sameBitmap: Boolean, inGrace: Boolean, hasCover: Boolean, cached: Boolean, canAnimate: Boolean): Arrival = when {
        !loadedOk -> Arrival.CLEAR
        sameBitmap -> Arrival.KEEP
        inGrace && hasCover -> if (canAnimate) Arrival.CROSSFADE else Arrival.APPEAR
        !hasCover && !cached && canAnimate -> Arrival.FADE_IN
        else -> Arrival.APPEAR
    }

    /**
     * A crossfade starting while another runs: the cover left underneath is
     * whichever of the two is more visible now (the incoming one from half way).
     */
    fun outgoingIsCurrent(fadeAlpha: Float, hasOutgoing: Boolean): Boolean = !hasOutgoing || fadeAlpha >= 0.5f
}

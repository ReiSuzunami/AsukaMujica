package mygo_core.ui

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/**
 * A lyric share card's geometry and colors as plain JVM math (see
 * [LyricsShareCard] for the drawing): a 1080 × 1350 (4:5) canvas, taller when the
 * picked lines need it ([cardHeight]), laid out at a fixed 3× density (360dp wide),
 * whatever the device, so every phone makes the same card.
 */
internal object LyricsShareLayout {
    const val WIDTH = 1080
    /** The least height; the card grows past it rather than leave out or cut a picked line or its translation. */
    const val HEIGHT = 1350
    /** px per dp on the card. */
    const val DENSITY = 3f
    const val PAD = 96f
    /** The cover's side, and the most the QR code across from it may take ([LyricsShareQr.modulePx]). */
    const val COVER = 208f
    const val COVER_RADIUS = 40f
    const val HEADER_GAP = 36f
    const val TITLE_PX = 48f
    const val ARTIST_PX = 38f
    const val TITLE_ARTIST_GAP = 8f
    /** The lyrics' room starts this far below the header and ends above the footer. */
    const val BLOCK_GAP = 80f
    /** The app icon before the wordmark: its side and corner radius, and the gap after it. */
    const val ICON = 80f
    const val ICON_RADIUS = 18f
    const val ICON_GAP = 24f
    /** The wordmark's "Asuka" size. */
    const val WORDMARK_PX = 56f
    /** Capital heights of the wordmark's fonts (em): the Mincho's A, the blackletter's M. */
    const val MINCHO_CAP = 0.752f
    const val BLACKLETTER_CAP = 0.701f
    /** "Mujica"'s size: its capital as tall as "Asuka"'s, so both words share their top and baseline. */
    const val WORDMARK_MUJICA_PX = WORDMARK_PX * MINCHO_CAP / BLACKLETTER_CAP
    const val MAIN_MAX_PX = 76f
    /** Still easy to read on a phone: longer lyrics make the card taller, not the text smaller. */
    const val MAIN_MIN_PX = 52f
    /** Shrink step while the lyrics overflow (each try is this much smaller). */
    const val SHRINK = 0.94f
    /** A translation's size against its line's (the lyrics view's own ratio). */
    const val TRANSLATION_RATIO = 0.76f
    /** A translation's gap under its line, as a fraction of the line's size (kept within 10..16px). */
    const val TRANSLATION_GAP_RATIO = 0.22f
    /** The translation's weight: SemiBold (Medium before API 28), clearly under the lines' Black. */
    const val TRANSLATION_WEIGHT = 600
    /** Between picked lines, as a fraction of the main size: clearly more than between a line and its translation. */
    const val LINE_GAP_RATIO = 0.9f
    const val WHITE = 0xFFFFFFFF.toInt()
    const val BLACK = 0xFF000000.toInt()
    /** Fallback card colors when the palette is unset (a deep neutral, like the app's dark theme). */
    const val FALLBACK_TOP = 0xFF2B2930.toInt()
    const val FALLBACK_BOTTOM = 0xFF141218.toInt()

    /** The lyrics' room: top and bottom (px) on a card height tall. */
    val blockTop: Float get() = PAD + COVER + BLOCK_GAP
    /** With a QR code the footer is as tall as the cover, whatever the code's size: the lyrics keep still from song to song. */
    fun blockBottom(hasQr: Boolean, height: Int = HEIGHT): Float = height - PAD - (if (hasQr) COVER else ICON) - BLOCK_GAP

    /**
     * Whether a QR code of size (std/qrcode: 21..177 modules a side) came with its size² modules and
     * can be drawn large enough to scan; a very long title and artist's can't, and is left out.
     */
    fun qrValid(size: Int, moduleCount: Int): Boolean =
        size in 21..177 && moduleCount == size * size && LyricsShareQr.modulePx(size) >= LyricsShareQr.MODULE_MIN

    /** Whether module (r, c) of a size-module code lies in one of its three 7x7 finder patterns. */
    fun inFinder(r: Int, c: Int, size: Int): Boolean =
        (r < 7 && c < 7) || (r < 7 && c >= size - 7) || (r >= size - 7 && c < 7)

    /** The card's height for a lyrics block blockHeight tall: 4:5, or as much taller as the block needs. */
    fun cardHeight(blockHeight: Float, hasQr: Boolean): Int =
        HEIGHT + ceil(max(0f, blockHeight - (blockBottom(hasQr) - blockTop))).toInt()

    /** The wordmark's baseline: its capitals centered on the icon, which stands on the bottom padding line. */
    fun wordmarkBaseline(height: Int = HEIGHT): Float = height - PAD - (ICON - WORDMARK_PX * MINCHO_CAP) / 2f

    val textWidth: Int get() = (WIDTH - 2 * PAD).toInt()
    val headerTextWidth: Int get() = (WIDTH - 2 * PAD - COVER - HEADER_GAP).toInt()

    /** The main sizes tried, largest first: MAIN_MAX_PX shrinking by SHRINK, ending exactly at MAIN_MIN_PX. */
    fun sizeSteps(): List<Float> {
        val out = ArrayList<Float>()
        var s = MAIN_MAX_PX
        while (s > MAIN_MIN_PX) {
            out += s
            s *= SHRINK
        }
        out += MAIN_MIN_PX
        return out
    }

    /**
     * The first size whose lyrics block (height measured by [blockHeight])
     * fits [room]; the smallest when none does (the card then grows, see [cardHeight]).
     */
    fun fitSize(room: Float, blockHeight: (Float) -> Float): Float =
        sizeSteps().firstOrNull { blockHeight(it) <= room } ?: MAIN_MIN_PX

    /** The total height of lines' heights with gap between them. */
    fun stackHeight(heights: List<Float>, gap: Float): Float =
        if (heights.isEmpty()) 0f else heights.sum() + gap * (heights.size - 1)

    fun translationGap(mainPx: Float): Float = (mainPx * TRANSLATION_GAP_RATIO).coerceIn(10f, 16f)

    /**
     * The translation's color when the palette offers none distinct from the lines':
     * the lines' own, at 76% (it already holds >= 7:1, so this stays readable).
     */
    fun quieter(main: Int): Int = (main and 0x00FFFFFF) or (0xC2 shl 24)

    /**
     * Text color for the palette gradient: preferred when it keeps
     * [minContrast] against both gradient ends, else white or black,
     * whichever holds more against the worse end.
     */
    fun readableOn(preferred: Int, top: Int, bottom: Int, minContrast: Double): Int {
        fun worst(c: Int) = minOf(AlbumColorMath.contrastRatio(c, top), AlbumColorMath.contrastRatio(c, bottom))
        if (worst(preferred) >= minContrast) return preferred
        return if (worst(WHITE) >= worst(BLACK)) WHITE else BLACK
    }

    /** Older cards to delete: all but the newest keep (names sort by time). */
    fun stale(names: List<String>, keep: Int): List<String> =
        names.filter { it.startsWith(FILE_PREFIX) && it.endsWith(".png") }.sortedDescending().drop(keep)

    const val FILE_PREFIX = "card-"
    const val DIR = "lyrics-share"
    /** Cards kept besides the new one: a share sheet may still be reading the last few. */
    const val KEEP = 3
}

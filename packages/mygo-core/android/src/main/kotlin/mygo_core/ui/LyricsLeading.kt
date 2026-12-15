package mygo_core.ui

import android.text.TextPaint

/**
 * Lyrics leading after Apple's text styles: the larger the text, the tighter its
 * line height in proportion. Latin follows SF Pro's Dynamic Type ladder (17/22,
 * 22/28, 28/34, 34/41 ≈ 1.1·size + 4); CJK sits a hair looser (1.12·size + 3.5),
 * well under PingFang's body 17/28 … 34/48: a wrapped lyric is one display line,
 * so its wrap must sit closer than the line does to its translation. Sizes are
 * the rendered text (px, after any non-linear font scale); offsets are dp, so a
 * scaled-up line still tightens. Pure, so it is unit-tested.
 */
object LyricsLeading {
    const val LATIN_SLOPE = 1.1f
    const val LATIN_OFFSET_DP = 4f
    const val CJK_SLOPE = 1.12f
    const val CJK_OFFSET_DP = 3.5f
    /** Floor of a line's height (× its text size), so an odd font's tall metrics never overlap lines. */
    const val MIN_RATIO = 1.15f

    /** Line height of text rendered at [size] (dp in, dp out); [cjk] when it holds CJK letters. */
    fun lineHeightSp(size: Float, cjk: Boolean): Float = lineHeightPx(size, 1f, cjk)

    /** Line height (px) of text rendered at [textPx], [dpPx] px per dp. */
    fun lineHeightPx(textPx: Float, dpPx: Float, cjk: Boolean): Float {
        val target = if (cjk) CJK_SLOPE * textPx + CJK_OFFSET_DP * dpPx else LATIN_SLOPE * textPx + LATIN_OFFSET_DP * dpPx
        return maxOf(target, MIN_RATIO * textPx)
    }

    /** The extra space between wrapped lines (px) that turns a font's own line height [naturalPx] into the target. */
    fun extraPx(textPx: Float, dpPx: Float, naturalPx: Float, cjk: Boolean): Float =
        lineHeightPx(textPx, dpPx, cjk) - naturalPx

    /**
     * Han, kana and Hangul letters (Jamo, compatibility Jamo, syllables, half-width
     * katakana, supplementary-plane ideographs). Punctuation and full-width ASCII are
     * not letters: an English line with one `，` or `（` keeps its Latin leading.
     */
    fun hasCjk(s: CharSequence): Boolean {
        var i = 0
        while (i < s.length) {
            val u = Character.codePointAt(s, i)
            // Kana minus the middle dot (U+30FB), which also punctuates Latin text.
            if (u in 0x1100..0x11FF || u in 0x3040..0x30FA || u in 0x30FC..0x30FF || u in 0x3130..0x318F || u in 0x31F0..0x31FF ||
                u in 0x3400..0x4DBF || u in 0x4E00..0x9FFF || u in 0xAC00..0xD7AF || u in 0xF900..0xFAFF ||
                u in 0xFF66..0xFF9F || u in 0x20000..0x3134F
            ) return true
            i += Character.charCount(u)
        }
        return false
    }
}

/** The widest `\n`-delimited segment (trailing whitespace never wraps, so it is not counted). */
internal fun widestSegmentPx(s: CharSequence, paint: TextPaint): Float {
    var widest = 0f
    var start = 0
    while (start <= s.length) {
        var end = start
        while (end < s.length && s[end] != '\n') end++
        var e = end
        while (e > start && s[e - 1].isWhitespace()) e--
        if (e > start) widest = maxOf(widest, paint.measureText(s, start, e))
        start = end + 1
    }
    return widest
}

package mygo_core

import mygo_core.ui.LyricsController
import mygo_core.ui.LyricsLeading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsLeadingTest {
    @Test
    fun largerTextGetsProportionallyTighterLeading() {
        for (cjk in listOf(false, true)) {
            val sizes = listOf(14f, 18f, 22f, 25f, 28f, 31f)
            val ratios = sizes.map { LyricsLeading.lineHeightSp(it, cjk) / it }
            for (i in 1 until ratios.size) assertTrue("cjk=$cjk ${sizes[i]}", ratios[i] < ratios[i - 1])
        }
    }

    @Test
    fun followsApplesLadders() {
        // SF Pro: Body 17/22, Title 1 28/34, Large Title 34/41 (within 1.5).
        for ((size, lh) in listOf(17f to 22f, 28f to 34f, 34f to 41f)) {
            assertEquals(lh, LyricsLeading.lineHeightSp(size, cjk = false), 1.5f)
        }
        // CJK: within 1 of SF Pro (a hair looser at display sizes), far under PingFang's body (17/28, 24/36, 34/48).
        for ((size, pingFang) in listOf(17f to 28f, 24f to 36f, 34f to 48f)) {
            val cjk = LyricsLeading.lineHeightSp(size, cjk = true)
            assertEquals("$size", LyricsLeading.lineHeightSp(size, cjk = false), cjk, 1f)
            assertTrue("$size", cjk < pingFang - 4f)
        }
        assertTrue(LyricsLeading.lineHeightSp(31f, true) > LyricsLeading.lineHeightSp(31f, false))
        assertEquals(34.86f, LyricsLeading.lineHeightSp(28f, cjk = true), 0.01f)
    }

    @Test
    fun aWrapSitsCloserThanTheTranslation() {
        // Ink gap of a CJK wrap (line height − ~0.88em glyph) stays under the line→translation gap.
        for (style in LyricsController.Style.values()) {
            val size = LyricsController.textSizeSp(style, credit = false)
            val wrapInk = LyricsLeading.lineHeightSp(size, cjk = true) - 0.88f * size
            assertTrue("$style wrap $wrapInk", wrapInk < LyricsController.translationGapDp(style) + 4f)
        }
    }

    @Test
    fun extraSpaceTopsTheFontsOwnHeightUpToTheTarget() {
        // 28sp at 3x (84px text, 3px per dp), a font whose own line is 98px.
        val extra = LyricsLeading.extraPx(84f, 3f, 98f, cjk = false)
        assertEquals(LyricsLeading.lineHeightSp(28f, false) * 3f, 98f + extra, 0.01f)
    }

    @Test
    fun theOffsetIsDpSoAScaledUpLineStillTightens() {
        // fontScale 2 on API 34+ renders 28sp near 40dp, not 56: the offset must not double with it.
        val atOne = LyricsLeading.lineHeightPx(28f, 1f, cjk = true) / 28f
        val scaledUp = LyricsLeading.lineHeightPx(40f, 1f, cjk = true) / 40f
        assertTrue(scaledUp < atOne)
    }

    @Test
    fun anOddFontNeverOverlapsLines() {
        // A floor of 1.15× the text size, whatever the curve gives.
        assertEquals(1.15f * 200f, LyricsLeading.lineHeightPx(200f, 0f, cjk = false), 0.01f)
        assertTrue(LyricsLeading.extraPx(84f, 3f, 130f, cjk = true) >= 1.15f * 84f - 130f)
    }

    @Test
    fun detectsCjkLettersNotPunctuation() {
        assertTrue(LyricsLeading.hasCjk("通り過ぎる時を"))
        assertTrue(LyricsLeading.hasCjk("我不愿再空等"))
        assertTrue(LyricsLeading.hasCjk("사랑해"))
        assertTrue(LyricsLeading.hasCjk("ㅋㅋㅋ"))
        assertTrue(LyricsLeading.hasCjk("ｶﾀｶﾅ"))
        assertTrue(LyricsLeading.hasCjk("𠮷野家"))
        assertFalse(LyricsLeading.hasCjk("Hello（hi），yeah～"))
        assertFalse(LyricsLeading.hasCjk("hello・world"))
        assertTrue(LyricsLeading.hasCjk("ラーメン"))
        assertFalse(LyricsLeading.hasCjk("Lanterns drift above the water"))
        assertFalse(LyricsLeading.hasCjk("Sayōnara dake datta"))
        assertFalse(LyricsLeading.hasCjk(""))
    }
}

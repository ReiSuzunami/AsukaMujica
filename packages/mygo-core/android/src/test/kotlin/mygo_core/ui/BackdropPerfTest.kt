package mygo_core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wave 1/2 backdrop work: 1/8-scale blur layers, allocation-free veil alphas, the crossfade scale table. */
class BackdropPerfTest {
    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()
    private val darkCover = 0xFF101418.toInt()

    private fun surface(dark: Boolean): AmbientBackdropMath.Surface {
        val p = if (dark) AlbumColorMath.neutral(true) else AlbumColorMath.synthesize(AlbumColorMath.Seed(0.6, 0.14, 20.0, false), false)
        val (on, variant) = if (dark) 0xFFE6E0E9.toInt() to 0xFFCAC4D0.toInt() else 0xFF1D1B20.toInt() to 0xFF49454F.toInt()
        val roles = AmbientBackdropMath.worstCaseTextRoles(dark, on, variant)
        return AmbientBackdropMath.surface(p.bgTop, p.bgBottom, p.primary, AmbientBackdropMath.tintAlpha(dark), roles)
    }

    @Test
    fun blurLayersAreAnEighthAndScaleBackWithoutASeam() {
        assertEquals(8, AmbientBackdropMath.DOWNSCALE)
        // The same visual blur: 48px at full size is 6px on the 1/8 layer.
        assertEquals(6f, AmbientBackdropMath.DOWNSCALED_RENDER_EFFECT_RADIUS_PX, 0f)
        assertEquals(48f, AmbientBackdropMath.RENDER_EFFECT_RADIUS_PX, 0f)
        assertEquals(6, AmbientBackdropMath.LEGACY_BLUR_RADIUS)
        for ((w, expected) in listOf(1080 to 135, 1081 to 136, 1087 to 136, 7 to 1, 1 to 1, 0 to 1, -5 to 1)) {
            assertEquals("w=$w", expected, AmbientBackdropMath.downscaledSide(w))
        }
        // Scaled from the top-left corner, the layer covers exactly w × h: no right / bottom seam.
        for (w in listOf(1080, 1081, 1083, 2400, 2401, 9, 1)) {
            val lw = AmbientBackdropMath.downscaledSide(w)
            assertEquals("w=$w", w.toFloat(), lw * AmbientBackdropMath.upscale(w, lw), 1e-3f)
        }
        assertEquals(1f, AmbientBackdropMath.upscale(0, 1), 0f)
    }

    @Test
    fun scalarLegibilityAlphasMatchTheArrayForm() {
        for (s in listOf(Float.NaN, -1f, 0f, 0.2f, 0.55f, 0.9f, 2f)) {
            val a = AmbientBackdropMath.legibilityAlphas(s)
            assertEquals(a[0], AmbientBackdropMath.legibilityTopAlpha(s), 0f)
            assertEquals(a[1], AmbientBackdropMath.legibilityBottomAlpha(s), 0f)
        }
        assertEquals(0.30f, AmbientBackdropMath.legibilityTopAlpha(0f), 1e-6f)
        assertEquals(0.70f, AmbientBackdropMath.legibilityBottomAlpha(0.55f), 1e-6f)
    }

    @Test
    fun crossfadeTableSamplesTheExactScale() {
        val s = surface(true)
        val bottom = intArrayOf(white, white)
        val top = intArrayOf(darkCover, darkCover)
        val table = AmbientBackdropMath.crossfadeScaleTable(bottom, 0.5f, top, 0.58f, s)
        assertEquals(AmbientBackdropMath.CROSSFADE_TABLE_STEPS + 1, table.size)
        for (i in table.indices) {
            val t = i.toFloat() / AmbientBackdropMath.CROSSFADE_TABLE_STEPS
            assertEquals(AmbientBackdropMath.crossfadeScale(bottom, 0.5f * (1 - t), top, 0.58f * t, s), table[i], 0f)
            // On a sample the lookup is that sample's value (its neighbors never loosen it).
            assertTrue(AmbientBackdropMath.crossfadeScaleAt(table, t) <= table[i])
        }
        // Only one layer at either end: no shared scale.
        assertEquals(1f, table.first(), 0f)
        assertEquals(1f, table.last(), 0f)
        // Between samples: the stricter neighbor.
        val mid = (0.5f + 0.5f / AmbientBackdropMath.CROSSFADE_TABLE_STEPS) / 1f
        val lo = AmbientBackdropMath.CROSSFADE_TABLE_STEPS / 2
        assertEquals(minOf(table[lo], table[lo + 1]), AmbientBackdropMath.crossfadeScaleAt(table, mid - 0.01f), 0f)
        assertEquals(1f, AmbientBackdropMath.crossfadeScaleAt(FloatArray(0), 0.5f), 0f)
        assertEquals(table[0], AmbientBackdropMath.crossfadeScaleAt(table, Float.NaN), 0f)
    }

    @Test
    fun tableLookupKeepsEveryRoleAcrossTheWholeCrossfade() {
        val pairs = listOf(white to darkCover, darkCover to white, white to white, black to white, white to black)
        for (dark in listOf(true, false)) {
            val s = surface(dark)
            for ((from, to) in pairs) {
                val leaving = intArrayOf(from, from)
                val arriving = intArrayOf(to, to)
                val backMax = AmbientBackdropMath.shownArtworkAlpha(dark, 0f, AmbientBackdropMath.contrastSafeCap(leaving, s))
                val frontMax = AmbientBackdropMath.shownArtworkAlpha(dark, 0f, AmbientBackdropMath.contrastSafeCap(arriving, s))
                val table = AmbientBackdropMath.crossfadeScaleTable(leaving, backMax, arriving, frontMax, s)
                for (step in 0..100) {
                    val t = step / 100f
                    val k = AmbientBackdropMath.crossfadeScaleAt(table, t)
                    val alphas = floatArrayOf(backMax * (1 - t) * k, frontMax * t * k)
                    assertTrue(
                        "dark=$dark ${Integer.toHexString(from)}→${Integer.toHexString(to)} t=$t k=$k",
                        AmbientBackdropMath.passes(s, intArrayOf(from, to), alphas),
                    )
                }
            }
        }
    }

    @Test
    fun crossfadeTableAnswersOnlyForItsInputs() {
        val s = surface(true)
        val a = intArrayOf(white, white)
        val b = intArrayOf(darkCover, black)
        val table = CrossfadeScaleTable.build(a, 0.4f, b, 0.5f, s)
        assertTrue(table.matches(a.copyOf(), 0.4f, b.copyOf(), 0.5f, s))
        assertFalse(table.matches(a, 0.41f, b, 0.5f, s)) // a scrim change moved a peak
        assertFalse(table.matches(b, 0.4f, a, 0.5f, s)) // the layers swapped
        assertFalse(table.matches(a, 0.4f, b, 0.5f, surface(true))) // another surface (a palette change)
        assertEquals(AmbientBackdropMath.crossfadeScaleAt(AmbientBackdropMath.crossfadeScaleTable(a, 0.4f, b, 0.5f, s), 0.3f), table.scaleAt(0.3f), 0f)
    }

    @Test
    fun backdropPrepOrdersTheLayersAsTheViewDrawsThem() {
        val s = surface(true)
        val tones = intArrayOf(white, white)
        val outgoing = intArrayOf(darkCover, darkCover)
        val cap = AmbientBackdropMath.contrastSafeCap(tones, s, AmbientBackdropMath.artworkAlpha(true, 0f))
        val incomingMax = AmbientBackdropMath.shownArtworkAlpha(true, 0f, cap)
        val (onTopCap, onTop) = BackdropPrep.plan(tones, s, true, 0f, outgoing, 0.5f, incomingOnTop = true)
        assertEquals(cap, onTopCap, 0f)
        assertNotNull(onTop)
        assertTrue(onTop!!.matches(outgoing, 0.5f, tones, incomingMax, s))
        val under = BackdropPrep.plan(tones, s, true, 0f, outgoing, 0.5f, incomingOnTop = false).second
        assertTrue(under!!.matches(tones, incomingMax, outgoing, 0.5f, s))
        // Nothing leaving (first cover, reduce motion): no table, the cap still precomputed.
        assertNull(BackdropPrep.plan(tones, s, true, 0f, null, 0f, incomingOnTop = true).second)
    }
}

package mygo_core

import mygo_core.ui.AlbumColorMath
import mygo_core.ui.AmbientBackdropMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackdropLogicTest {
    // ---- M1.7: ambient backdrop ---------------------------------------------------------------------------

    @Test
    fun boxBlurKeepsUniformImagesAndSpreadsLightSymmetrically() {
        val n = AmbientBackdropMath.SAMPLE_MAX_DIM_PX
        val flat = IntArray(n * n) { 0xFF336699.toInt() }
        assertTrue(flat.contentEquals(AmbientBackdropMath.boxBlur(flat, n, n, AmbientBackdropMath.LEGACY_BLUR_RADIUS)))
        // Radius 0 is a copy (never the same array).
        val src = IntArray(16) { 0xFF000000.toInt() or it }
        val copy = AmbientBackdropMath.boxBlur(src, 4, 4, 0)
        assertTrue(src.contentEquals(copy))
        assertTrue(src !== copy)
        // One white pixel in the middle of black spreads evenly in all four directions.
        val img = IntArray(n * n) { 0xFF000000.toInt() }
        img[32 * n + 32] = 0xFFFFFFFF.toInt()
        val out = AmbientBackdropMath.boxBlur(img, n, n, 6)
        fun red(x: Int, y: Int) = (out[y * n + x] shr 16) and 0xFF
        assertTrue(red(32, 32) > 0)
        assertEquals(red(32 - 3, 32), red(32 + 3, 32))
        assertEquals(red(32, 32 - 3), red(32, 32 + 3))
        assertEquals(red(32 - 3, 32), red(32, 32 - 3))
        assertTrue(red(32, 32) >= red(32 + 5, 32))
        assertEquals(0, red(0, 0)) // beyond two radii: untouched
        for (p in out) assertEquals(0xFF, p ushr 24) // opaque stays opaque
        // Degenerate input.
        assertEquals(0, AmbientBackdropMath.boxBlur(IntArray(0), 0, 0, 6).size)
        // Cheap: 64×64 at radius 6 in well under a frame (generous bound for CI).
        val t0 = System.nanoTime()
        repeat(10) { AmbientBackdropMath.boxBlur(img, n, n, 6) }
        assertTrue((System.nanoTime() - t0) / 10 < 16_000_000L)
    }

    @Test
    fun backdropAlphasFollowTheScrim() {
        // Airy at 0, translucent (never an opaque wall) at the lyrics / queue strength.
        assertEquals(0.58f, AmbientBackdropMath.artworkAlpha(dark = true, scrimStrength = 0f), 1e-6f)
        assertEquals(0.34f, AmbientBackdropMath.artworkAlpha(dark = true, scrimStrength = 0.55f), 1e-6f)
        assertEquals(0.36f, AmbientBackdropMath.artworkAlpha(dark = false, scrimStrength = 0f), 1e-6f)
        assertEquals(0.20f, AmbientBackdropMath.artworkAlpha(dark = false, scrimStrength = 0.55f), 1e-6f)
        assertEquals(0.46f, AmbientBackdropMath.artworkAlpha(dark = true, scrimStrength = 0.275f), 1e-6f)
        // Clamped beyond the stops; NaN / negative are no scrim.
        assertEquals(0.34f, AmbientBackdropMath.artworkAlpha(dark = true, scrimStrength = 1f), 1e-6f)
        assertEquals(0.58f, AmbientBackdropMath.artworkAlpha(dark = true, scrimStrength = -1f), 1e-6f)
        assertEquals(0.58f, AmbientBackdropMath.artworkAlpha(dark = true, scrimStrength = Float.NaN), 1e-6f)
        // Monotonic in the scrim, and the artwork is always present (never fully hidden).
        var last = 2f
        var s = 0f
        while (s <= 0.8f) {
            val a = AmbientBackdropMath.artworkAlpha(dark = false, scrimStrength = s)
            assertTrue(a <= last && a >= 0.2f - 1e-6f)
            last = a
            s += 0.05f
        }
        val (top0, bottom0) = AmbientBackdropMath.legibilityAlphas(0f).let { it[0] to it[1] }
        val (top1, bottom1) = AmbientBackdropMath.legibilityAlphas(0.55f).let { it[0] to it[1] }
        assertTrue(top1 > top0 && bottom1 > bottom0)
        assertTrue("never an opaque wall", bottom1 < 0.8f)
        assertEquals(320L, AmbientBackdropMath.crossfadeMs(reduceMotion = false))
        assertEquals(0L, AmbientBackdropMath.crossfadeMs(reduceMotion = true))
        assertEquals(6, AmbientBackdropMath.bitmapBlurRadius(30))
        assertEquals(6, AmbientBackdropMath.bitmapBlurRadius(24))
        assertEquals(2, AmbientBackdropMath.bitmapBlurRadius(31))
        assertEquals(2, AmbientBackdropMath.bitmapBlurRadius(36))
        assertEquals(64, AmbientBackdropMath.SAMPLE_MAX_DIM_PX)
        assertEquals(8, AmbientBackdropMath.BLUR_CACHE_CAPACITY)
    }

    // ---- M1.7: backdrop contrast over the composed surface ------------------------------------------------

    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()

    /** Material 3 baseline onSurface / onSurfaceVariant (the shell theme without Monet). */
    private fun themeText(dark: Boolean): Pair<Int, Int> =
        if (dark) 0xFFE6E0E9.toInt() to 0xFFCAC4D0.toInt() else 0xFF1D1B20.toInt() to 0xFF49454F.toInt()

    private fun roles(dark: Boolean): List<AmbientBackdropMath.TextRole> =
        themeText(dark).let { (on, variant) -> AmbientBackdropMath.worstCaseTextRoles(dark, on, variant) }

    private fun surfaceOf(p: AlbumColorMath.Roles, dark: Boolean): AmbientBackdropMath.Surface =
        AmbientBackdropMath.surface(p.bgTop, p.bgBottom, p.primary, AmbientBackdropMath.tintAlpha(dark), roles(dark))

    /**
     * An independent, dense reference of what the backdrop draws: the whole
     * gradient (t in 0.05 steps), the tint from none to its peak, the layers
     * (bottom first) and the veil from the veil-free band (0) to its strongest
     * edge (0.05 steps), each pixel checked for every role with the pow-based
     * WCAG math.
     */
    private fun assertReadable(label: String, p: AlbumColorMath.Roles, dark: Boolean, layers: List<Pair<Int, Float>>) {
        val ta = AmbientBackdropMath.tintAlpha(dark).toDouble()
        val rs = roles(dark)
        for (ts in 0..20) for (tint in doubleArrayOf(0.0, ta / 2, ta)) {
            var x = AlbumColorMath.compositeOver(p.bgBottom, ts / 20.0, p.bgTop)
            x = AlbumColorMath.compositeOver(p.primary, tint, x)
            for ((spot, a) in layers) x = AlbumColorMath.compositeOver(spot, a.toDouble(), x)
            for (vs in 0..14) {
                val bg = AlbumColorMath.compositeOver(p.bgBottom, vs * 0.05, x)
                for (role in rs) {
                    val fg = AlbumColorMath.compositeOver(role.color, role.alpha.toDouble(), bg)
                    val ratio = AlbumColorMath.contrastRatio(fg, bg)
                    assertTrue(
                        "$label t=${ts / 20.0} tint=$tint veil=${vs * 0.05} alpha=${role.alpha} needs ${role.minRatio}: ${"%.2f".format(ratio)}",
                        ratio >= role.minRatio,
                    )
                }
            }
        }
    }

    @Test
    fun backdropRolesCoverEveryForegroundDrawnOverIt() {
        val r = roles(dark = true)
        assertEquals(8, r.size)
        fun need(alpha: Float) = r.filter { it.alpha == alpha }.map { it.minRatio }.toSet()
        assertEquals(setOf(AlbumColorMath.TEXT_STRONG, AlbumColorMath.TEXT_MIN), need(1f)) // onSurface 7, onSurfaceVariant 4.5
        assertEquals(setOf(AlbumColorMath.TEXT_MIN), need(0.88f)) // unsynced lyrics
        assertEquals(setOf(AlbumColorMath.NON_TEXT_MIN), need(0.72f)) // the active credit line
        assertEquals(7.0, AlbumColorMath.TEXT_STRONG, 0.0)
        // tones(): (brightest, darkest), translucent pixels skipped.
        val t = AmbientBackdropMath.tones(intArrayOf(0xFF808080.toInt(), white, black, 0x00FFFFFF))
        assertEquals(white, t[0])
        assertEquals(black, t[1])
        // The tabulated luminance is the WCAG one.
        for (c in listOf(white, black, 0xFF336699.toInt(), 0xFFFFEB3B.toInt(), 0xFF0A0B0C.toInt())) {
            assertEquals(AlbumColorMath.relativeLuminance(c), AmbientBackdropMath.luminance(c), 1e-12)
        }
        val (topA, bottomA) = AmbientBackdropMath.legibilityAlphas(1f).let { it[0] to it[1] }
        assertTrue(topA <= AmbientBackdropMath.MAX_VEIL_ALPHA && bottomA <= AmbientBackdropMath.MAX_VEIL_ALPHA + 1e-6f)
        // The wash samples include both stops and the tinted peak; the veil-free band is checked.
        val p = AlbumColorMath.neutral(dark = true)
        val s = surfaceOf(p, dark = true)
        assertTrue(s.washes.contains(p.bgTop) && s.washes.contains(p.bgBottom))
        assertTrue(s.washes.contains(AlbumColorMath.compositeOver(p.primary, AmbientBackdropMath.tintAlpha(true).toDouble(), p.bgTop)))
        assertTrue(s.veilAlphas.any { it == 0f })
        // No tones measured: never shown over text.
        assertEquals(0f, AmbientBackdropMath.contrastSafeCap(IntArray(0), s), 0f)
        // The cap never raises the nominal alpha.
        assertEquals(0.34f, AmbientBackdropMath.shownArtworkAlpha(true, 0.55f, 1f), 1e-6f)
    }

    @Test
    fun flatWashKeepsEveryRoleInLightAndDark() {
        val palettes = buildList {
            for (dark in listOf(true, false)) {
                add(dark to AlbumColorMath.neutral(dark))
                for (h in 0 until 360 step 30) {
                    add(dark to AlbumColorMath.synthesize(AlbumColorMath.Seed(0.6, 0.16, h.toDouble(), false), dark))
                }
                // The shell's Material 3 baseline surfaces (no artwork, no album palette).
                add(
                    dark to AlbumColorMath.neutral(dark).copy(
                        bgTop = if (dark) 0xFF211F26.toInt() else 0xFFF3EDF7.toInt(),
                        bgBottom = if (dark) 0xFF141218.toInt() else 0xFFFEF7FF.toInt(),
                        primary = if (dark) 0xFFD0BCFF.toInt() else 0xFF6750A4.toInt(),
                    ),
                )
            }
        }
        for ((dark, p) in palettes) {
            val s = surfaceOf(p, dark)
            // artworkPath = "": the wash and its tint alone.
            assertTrue(AmbientBackdropMath.passes(s, IntArray(0), FloatArray(0)))
            assertReadable("flat dark=$dark ${Integer.toHexString(p.bgTop)}", p, dark, emptyList())
        }
    }

    @Test
    fun pureWhiteCoverOnNeutralDarkIsHeldBackInTheVeilFreeBand() {
        val dark = true
        val p = AlbumColorMath.neutral(dark)
        val s = surfaceOf(p, dark)
        val cap = AmbientBackdropMath.contrastSafeCap(intArrayOf(white, white), s)
        assertTrue("cap $cap", cap > 0f && cap < AmbientBackdropMath.artworkAlpha(dark, 0f))
        for (scrim in listOf(0f, 0.3f, 0.55f)) {
            val shown = AmbientBackdropMath.shownArtworkAlpha(dark, scrim, cap)
            // A fade-in passes through every lower alpha too.
            for (f in listOf(0.25f, 0.5f, 0.75f, 1f)) assertReadable("white scrim=$scrim f=$f", p, dark, listOf(white to shown * f))
        }
        // Just over the cap some role fails on the composed surface: the cap is tight, not arbitrary.
        assertFalse(AmbientBackdropMath.passes(s, intArrayOf(white), floatArrayOf(cap + 0.02f)))
    }

    @Test
    fun pureBlackCoverOnLightPalettesIsHeldBackInTheVeilFreeBand() {
        val dark = false
        val palettes = listOf(AlbumColorMath.neutral(dark)) +
            (0 until 360 step 45).map { AlbumColorMath.synthesize(AlbumColorMath.Seed(0.6, 0.16, it.toDouble(), false), dark) }
        for (p in palettes) {
            val s = surfaceOf(p, dark)
            val cap = AmbientBackdropMath.contrastSafeCap(intArrayOf(black, black), s)
            assertTrue("cap $cap", cap > 0f && cap < AmbientBackdropMath.artworkAlpha(dark, 0f))
            for (scrim in listOf(0f, 0.55f)) {
                val shown = AmbientBackdropMath.shownArtworkAlpha(dark, scrim, cap)
                for (f in listOf(0.5f, 1f)) {
                    assertReadable("black ${Integer.toHexString(p.bgTop)} scrim=$scrim f=$f", p, dark, listOf(black to shown * f))
                }
            }
            assertFalse(AmbientBackdropMath.passes(s, intArrayOf(black), floatArrayOf(cap + 0.02f)))
        }
    }

    @Test
    fun anyCoverToneKeepsEveryRoleInBothModes() {
        val spots = listOf(white, black, 0xFFFFEB3B.toInt(), 0xFF00FFFF.toInt(), 0xFF0000FF.toInt(), 0xFF8B0A1A.toInt(), 0xFF39FF14.toInt())
        for (dark in listOf(true, false)) {
            val p = AlbumColorMath.synthesize(AlbumColorMath.Seed(0.6, 0.14, 300.0, false), dark)
            val s = surfaceOf(p, dark)
            for (a in spots) for (b in spots) {
                val cap = AmbientBackdropMath.contrastSafeCap(intArrayOf(a, b), s)
                val shown = AmbientBackdropMath.shownArtworkAlpha(dark, 0f, cap)
                assertReadable("dark=$dark ${Integer.toHexString(a)}", p, dark, listOf(a to shown))
                assertReadable("dark=$dark ${Integer.toHexString(b)}", p, dark, listOf(b to shown))
            }
            // A dark cover in dark mode (a light one in light mode) keeps its full nominal alpha.
            val easy = if (dark) black else white
            assertTrue(AmbientBackdropMath.contrastSafeCap(intArrayOf(easy, easy), s) >= AmbientBackdropMath.artworkAlpha(dark, 0f))
        }
    }

    /** The backdrop's alphas mid-crossfade (bottom = leaving, top = arriving), as AmbientBackdropView.applyAlphas computes them. */
    private fun crossfade(
        s: AmbientBackdropMath.Surface,
        dark: Boolean,
        leaving: IntArray,
        arriving: IntArray,
        mix: Float,
    ): Pair<Float, Float> {
        val capLeaving = AmbientBackdropMath.contrastSafeCap(leaving, s)
        val capArriving = AmbientBackdropMath.contrastSafeCap(arriving, s)
        val outgoingStart = AmbientBackdropMath.shownArtworkAlpha(dark, 0f, capLeaving)
        val back = minOf(outgoingStart, capLeaving) * (1f - mix)
        val front = AmbientBackdropMath.shownArtworkAlpha(dark, 0f, capArriving) * mix
        val k = AmbientBackdropMath.crossfadeScale(leaving, back, arriving, front, s)
        return back * k to front * k
    }

    @Test
    fun midCrossfadeBetweenWhiteAndDarkCoversKeepsEveryRole() {
        val darkCover = 0xFF101418.toInt()
        for (dark in listOf(true, false)) {
            val p = if (dark) {
                AlbumColorMath.neutral(true)
            } else {
                AlbumColorMath.synthesize(AlbumColorMath.Seed(0.6, 0.14, 20.0, false), false)
            }
            val s = surfaceOf(p, dark)
            for ((from, to) in listOf(white to darkCover, darkCover to white, white to white, black to white, white to black)) {
                for (mix in listOf(0.1f, 0.5f, 0.9f)) {
                    val (back, front) = crossfade(s, dark, intArrayOf(from, from), intArrayOf(to, to), mix)
                    assertReadable(
                        "dark=$dark ${Integer.toHexString(from)}→${Integer.toHexString(to)} t=$mix",
                        p, dark, listOf(from to back, to to front),
                    )
                }
            }
        }
        // A single layer needs no shared scale.
        val s = surfaceOf(AlbumColorMath.neutral(true), true)
        assertEquals(1f, AmbientBackdropMath.crossfadeScale(intArrayOf(white), 0f, intArrayOf(white), 0.3f, s), 0f)
    }
}

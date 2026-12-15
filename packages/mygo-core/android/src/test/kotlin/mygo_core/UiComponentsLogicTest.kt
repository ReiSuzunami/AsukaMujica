package mygo_core

import kotlin.random.Random
import mygo_core.player.PlayQueue
import mygo_core.ui.LoadingIndicatorSpec
import mygo_core.ui.MyGoIconSpec
import mygo_core.ui.PlayButtonMotion
import mygo_core.ui.StackMotionMath
import mygo_core.ui.WindowPolish
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiComponentsLogicTest {
    // ---- MyGoIcon / WindowPolish -----------------------------------------------------------------------

    @Test
    fun iconNamesResolveWithAliases() {
        for (n in listOf("lyrics", "shuffle", "sequence", "repeat", "repeat_one", "queue_add", "album", "music_note", "headphones", "bluetooth", "comment", "queue_music")) {
            assertEquals(n, MyGoIconSpec.resolveMyGoIconName(n))
        }
        assertEquals(12, MyGoIconSpec.NAMES.size)
        assertEquals("repeat_one", MyGoIconSpec.resolveMyGoIconName("repeat.1"))
        assertEquals("queue_add", MyGoIconSpec.resolveMyGoIconName("playlist_add"))
        assertEquals("music_note", MyGoIconSpec.resolveMyGoIconName("music.note"))
        assertEquals("shuffle", MyGoIconSpec.resolveMyGoIconName("  Shuffle "))
        for (bad in listOf("", " ", "play", "repeat.2", "music.note.list", "lyric", "albums", "queue")) {
            assertNull(bad, MyGoIconSpec.resolveMyGoIconName(bad))
        }
    }

    @Test
    fun iconMeasuresToItsSizeUnderEveryMode() {
        assertEquals(24f, MyGoIconSpec.sizeDp(24.0))
        assertEquals(20f, MyGoIconSpec.sizeDp(20.0))
        assertEquals(24f, MyGoIconSpec.sizeDp(0.0))
        assertEquals(24f, MyGoIconSpec.sizeDp(-3.0))
        assertEquals(24f, MyGoIconSpec.sizeDp(Double.NaN))
        assertEquals(512f, MyGoIconSpec.sizeDp(10_000.0))
        // 24dp at xxhdpi = 72px.
        assertEquals(72, MyGoIconSpec.measure(72, MyGoIconSpec.MODE_UNSPECIFIED, 0))
        assertEquals(72, MyGoIconSpec.measure(72, MyGoIconSpec.MODE_AT_MOST, 1_000))
        assertEquals(48, MyGoIconSpec.measure(72, MyGoIconSpec.MODE_AT_MOST, 48))
        assertEquals(144, MyGoIconSpec.measure(72, MyGoIconSpec.MODE_EXACTLY, 144))
        assertEquals(40, MyGoIconSpec.measure(72, MyGoIconSpec.MODE_EXACTLY, 40))
        // The literal modes are View.MeasureSpec's.
        assertEquals(1 shl 30, MyGoIconSpec.MODE_EXACTLY)
        assertEquals(Int.MIN_VALUE, MyGoIconSpec.MODE_AT_MOST)
        assertEquals(0, MyGoIconSpec.MODE_UNSPECIFIED)
    }

    @Test
    fun iconTintFallsBackToTheThemeAndLabelsGateTalkBack() {
        val onSurface = 0xFF1D1B20.toInt()
        assertEquals(0xFF7C3AED.toInt(), MyGoIconSpec.tint("#7c3aed", onSurface))
        assertEquals(0x807C3AED, MyGoIconSpec.tint("#7c3aed80", onSurface).toLong() and 0xFFFFFFFFL)
        assertEquals(onSurface, MyGoIconSpec.tint("", onSurface))
        assertEquals(onSurface, MyGoIconSpec.tint("not a color", onSurface))
        assertFalse(MyGoIconSpec.announced(""))
        assertFalse(MyGoIconSpec.announced("   "))
        assertTrue(MyGoIconSpec.announced("Lyrics"))
    }

    @Test
    fun opaqueNavBarOnlyBeforeAndroid81() {
        for (sdk in 24..26) assertTrue("API $sdk", WindowPolish.shouldForceOpaqueNavBar(sdk))
        for (sdk in 27..36) assertFalse("API $sdk", WindowPolish.shouldForceOpaqueNavBar(sdk))
        // Headless (no Asuka host): installing, polishing, and theme fade prep are no-ops, never a throw.
        WindowPolish.install()
        WindowPolish.polishWindow()
        WindowPolish.prepareThemeTransition()
    }

    @Test
    fun componentSpecsMatchTheDesign() {
        assertEquals(38f, PlayButtonMotion.targetCornerDp(playing = false, pressed = false))
        assertEquals(24f, PlayButtonMotion.targetCornerDp(playing = true, pressed = false))
        assertEquals(16f, PlayButtonMotion.targetCornerDp(playing = true, pressed = true))
        assertEquals(16f, PlayButtonMotion.targetCornerDp(playing = false, pressed = true))
        assertEquals(48f, LoadingIndicatorSpec.sizeDp(0.0))
        assertEquals(48f, LoadingIndicatorSpec.sizeDp(Double.NaN))
        assertEquals(24f, LoadingIndicatorSpec.sizeDp(24.0))
        assertEquals(240f, LoadingIndicatorSpec.sizeDp(10_000.0))
    }

    @Test
    fun playButtonScalesCornersAndGlyphWithItsBounds() {
        val d = 2.75f
        val base = PlayButtonMotion.SIZE_DP * d
        fun cornerDp(corner: Float, sizeDp: Float) =
            PlayButtonMotion.effectiveCornerPx(corner, sizeDp * d, sizeDp * d, d) / d

        // Base 76dp: unscaled.
        assertEquals(1f, PlayButtonMotion.sizeScale(base, base, base), 0f)
        assertEquals(38f, cornerDp(PlayButtonMotion.PAUSED_CORNER_DP, 76f), 1e-4f)
        assertEquals(24f, cornerDp(PlayButtonMotion.PLAYING_CORNER_DP, 76f), 1e-4f)
        assertEquals(16f, cornerDp(PlayButtonMotion.PRESSED_CORNER_DP, 76f), 1e-4f)

        // Lyrics 58dp: everything shrinks by 58/76; paused stays a perfect circle.
        val s58 = PlayButtonMotion.sizeScale(58f * d, 58f * d, base)
        assertEquals(58f / 76f, s58, 1e-5f)
        assertEquals(29f, cornerDp(PlayButtonMotion.PAUSED_CORNER_DP, 58f), 1e-4f)
        assertEquals(24f * 58f / 76f, cornerDp(PlayButtonMotion.PLAYING_CORNER_DP, 58f), 1e-4f)
        assertEquals(18.3f, cornerDp(PlayButtonMotion.PLAYING_CORNER_DP, 58f), 0.05f)
        assertEquals(12.2f, cornerDp(PlayButtonMotion.PRESSED_CORNER_DP, 58f), 0.05f)
        // Glyph keeps the same padding ratio: icon / size is constant.
        val icon58 = PlayButtonMotion.ICON_BASE_DP * s58
        assertEquals(PlayButtonMotion.ICON_BASE_DP / 76f, icon58 / 58f, 1e-5f)
        assertEquals(PlayButtonMotion.PLAY_OPTICAL_OFFSET_DP / 76f, PlayButtonMotion.PLAY_OPTICAL_OFFSET_DP * s58 / 58f, 1e-6f)

        // Compact landscape 68dp.
        assertEquals(34f, cornerDp(PlayButtonMotion.PAUSED_CORNER_DP, 68f), 1e-4f)

        // Non-square: the short side drives the scale and caps the corner at a capsule.
        val wide = PlayButtonMotion.effectiveCornerPx(PlayButtonMotion.PAUSED_CORNER_DP, 120f * d, 58f * d, d)
        assertEquals(29f * d, wide, 1e-3f)
        assertEquals(58f / 76f, PlayButtonMotion.sizeScale(120f * d, 58f * d, base), 1e-5f)

        // Scale is clamped to [0.4, 1.5].
        assertEquals(0.4f, PlayButtonMotion.sizeScale(1f, 1f, base), 0f)
        assertEquals(1.5f, PlayButtonMotion.sizeScale(10_000f, 10_000f, base), 0f)
        // Tiny bounds still never exceed half the short side.
        val tiny = PlayButtonMotion.effectiveCornerPx(PlayButtonMotion.PAUSED_CORNER_DP, 10f, 10f, d)
        assertTrue(tiny in 0f..5f)

        // Zero / negative / degenerate inputs: finite, non-negative fallbacks.
        assertEquals(1f, PlayButtonMotion.sizeScale(0f, 100f, base), 0f)
        assertEquals(1f, PlayButtonMotion.sizeScale(100f, 0f, base), 0f)
        assertEquals(1f, PlayButtonMotion.sizeScale(100f, 100f, 0f), 0f)
        assertEquals(1f, PlayButtonMotion.sizeScale(-5f, 100f, base), 0f)
        assertEquals(38f * d, PlayButtonMotion.effectiveCornerPx(38f, 0f, 0f, d), 1e-4f)
        assertEquals(0f, PlayButtonMotion.effectiveCornerPx(-4f, 0f, 0f, d), 0f)
        assertEquals(0f, PlayButtonMotion.effectiveCornerPx(38f, 100f, 100f, 0f), 0f)
        assertEquals(0f, PlayButtonMotion.effectiveCornerPx(-4f, 100f, 100f, d), 0f)
        for (v in listOf(
            PlayButtonMotion.effectiveCornerPx(38f, 0f, 50f, d),
            PlayButtonMotion.effectiveCornerPx(38f, 1f, 1f, d),
            PlayButtonMotion.sizeScale(Float.MIN_VALUE, Float.MIN_VALUE, base),
        )) {
            assertFalse(v.isNaN())
            assertTrue(v >= 0f)
        }
    }

    // ---- PlayQueue.insertAt ---------------------------------------------------------------------------------

    private var ids = 0
    private fun queue(seed: Int = 7) = PlayQueue(Random(seed)) { "id${ids++}" }
    private fun t(trackId: String, itemId: String = "") = QueueTrack(itemId = itemId, pluginId = "p", trackId = trackId, title = trackId)
    private fun PlayQueue.trackIds() = tracks.map { it.trackId }
    private fun PlayQueue.orderTrackIds() = playOrder.map { item(it)!!.trackId }

    @Test
    fun insertAtHeadMiddleAndTail() {
        val q = queue()
        q.set(listOf(t("a"), t("b"), t("c")), 1)
        val current = q.currentItemId
        val v = q.version
        q.insertAt(t("h"), 0)
        q.insertAt(t("m"), 2)
        q.insertAt(t("z"), q.size)
        assertEquals(listOf("h", "a", "m", "b", "c", "z"), q.trackIds())
        assertEquals(q.trackIds(), q.orderTrackIds())
        assertEquals(current, q.currentItemId) // never moves playback
        assertEquals(v + 3, q.version)
    }

    @Test
    fun insertAtClampsOutOfBoundsIndexes() {
        val q = queue()
        q.set(listOf(t("a"), t("b")), 0)
        q.insertAt(t("neg"), -5)
        q.insertAt(t("big"), 99)
        assertEquals(listOf("neg", "a", "b", "big"), q.trackIds())
        assertEquals(q.trackIds(), q.orderTrackIds())
    }

    @Test
    fun insertAtIntoAnEmptyQueueBecomesCurrent() {
        val q = queue()
        val added = q.insertAt(t("only"), 3)
        assertEquals(listOf("only"), q.trackIds())
        assertEquals(added.itemId, q.currentItemId)
        assertEquals(listOf(added.itemId), q.playOrder)
        assertEquals(1L, q.version)
    }

    @Test
    fun insertAtWithShufflePlaysNext() {
        val q = queue()
        q.set(listOf(t("a"), t("b"), t("c"), t("d")), 2)
        q.setShuffle(true)
        val pos = q.orderPos(q.currentItemId)
        val added = q.insertAt(t("undo"), 0)
        assertEquals("undo", q.trackIds()[0]) // its display place is kept
        assertEquals(pos + 1, q.orderPos(added.itemId)) // and it plays right after the current entry
        assertEquals(q.tracks.map { it.itemId }.toSet(), q.playOrder.toSet())
        assertEquals(q.size, q.playOrder.size)
    }

    @Test
    fun insertAtPreservesAUniqueItemIdAndMintsForDuplicates() {
        val q = queue()
        q.set(listOf(t("a", itemId = "keep-a"), t("b", itemId = "keep-b")), 0)
        val removed = q.tracks[1]
        q.remove(removed.itemId)
        // Undo: the same entry comes back with its itemId.
        val restored = q.insertAt(removed, 1)
        assertEquals("keep-b", restored.itemId)
        assertEquals(listOf("keep-a", "keep-b"), q.tracks.map { it.itemId })
        // A duplicate itemId gets a fresh one.
        val dup = q.insertAt(t("c", itemId = "keep-a"), 1)
        assertNotEquals("keep-a", dup.itemId)
        assertEquals(3, q.tracks.map { it.itemId }.toSet().size)
        // A blank itemId gets one too.
        val blank = q.insertAt(t("d", itemId = "  "), 0)
        assertTrue(blank.itemId.isNotBlank())
        assertEquals(4, q.tracks.map { it.itemId }.toSet().size)
        assertEquals(q.tracks.map { it.itemId }, q.playOrder)
    }

    @Test
    fun insertAtPersistsAndRestores() {
        val q = queue()
        q.set(listOf(t("a"), t("b")), 1)
        q.insertAt(t("x"), 1)
        val restored = queue().apply { restore(q.toJson(0L)) }
        assertEquals(q.trackIds(), restored.trackIds())
        assertEquals(q.playOrder, restored.playOrder)
        assertEquals(q.currentItemId, restored.currentItemId)
    }

    @Test
    fun dynamicColorsOnlyOnAndroid12WithMonet() {
        for (sdk in 24..30) assertFalse("API $sdk", WindowPolish.shouldApplyDynamicColors(sdk, dynamicColorAvailable = true))
        for (sdk in 31..36) assertTrue("API $sdk", WindowPolish.shouldApplyDynamicColors(sdk, dynamicColorAvailable = true))
        assertFalse(WindowPolish.shouldApplyDynamicColors(34, dynamicColorAvailable = false))
    }

    @Test
    fun bottomNavMetricsScaleToMaterial3Standard() {
        // High-density phone (3.5x) -> 80dp (280px), 12dp top (42px), 16dp bottom (56px)
        assertEquals(Triple(280, 42, 56), WindowPolish.bottomNavMetricsPx(3.5f))
        // Non-positive density clamps cleanly to 0.5x floor
        assertEquals(Triple(40, 6, 8), WindowPolish.bottomNavMetricsPx(0f))
        // Floating rounded snackbar metrics: 16dp radius, 16dp side margin, 16dp bottom margin.
        assertEquals(Triple(56f, 56, 56), WindowPolish.snackbarMetricsPx(3.5f))
        assertEquals(Triple(8f, 8, 8), WindowPolish.snackbarMetricsPx(0f))
        // Root tab with uncovered BottomNavigationView (280px tall above safe inset) lifts snackbar 16dp above the bar.
        assertEquals(336, WindowPolish.snackbarBottomMarginPx(56, coveredByModalOverlay = false, overlayUsableBottomPx = 2688, bottomNavTopPx = 2408))
        // IME open above BottomNavigationView clamps clearance to 0 so snackbar sits 16dp above keyboard.
        assertEquals(56, WindowPolish.snackbarBottomMarginPx(56, coveredByModalOverlay = false, overlayUsableBottomPx = 1872, bottomNavTopPx = 2408))
        // Modal overlay (Settings / Now Playing / About) covers BottomNavigationView -> ignore phantom anchor.
        assertEquals(56, WindowPolish.snackbarBottomMarginPx(56, coveredByModalOverlay = true, overlayUsableBottomPx = 2688, bottomNavTopPx = 2408))
        // Wide/tablet layout without BottomNavigationView -> base 16dp bottom margin.
        assertEquals(56, WindowPolish.snackbarBottomMarginPx(56, coveredByModalOverlay = false, overlayUsableBottomPx = 2688, bottomNavTopPx = null))
        // Floating MiniPlayer visible above BottomNavigationView -> lifts 16dp above MiniPlayer top (2140px).
        assertEquals(604, WindowPolish.snackbarBottomMarginPx(56, coveredByModalOverlay = false, overlayUsableBottomPx = 2688, bottomNavTopPx = 2408, miniPlayerTopPx = 2140))
        // Wide/tablet layout with floating MiniPlayer (no BottomNavigationView) -> still lifts above MiniPlayer.
        assertEquals(304, WindowPolish.snackbarBottomMarginPx(56, coveredByModalOverlay = false, overlayUsableBottomPx = 2688, bottomNavTopPx = null, miniPlayerTopPx = 2440))
        // Modal overlay covers root tabs & MiniPlayer -> falls back to base 16dp margin.
        assertEquals(56, WindowPolish.snackbarBottomMarginPx(56, coveredByModalOverlay = true, overlayUsableBottomPx = 2688, bottomNavTopPx = 2408, miniPlayerTopPx = 2140))
    }

    @Test
    fun sheetSnackbarSitsAboveTheSheetNotOnItsButtons() {
        // 2400px window, a fit sheet from 1010px down, a 168px toast: its bottom edge is 16dp (42px) above the sheet.
        val margin = WindowPolish.sheetSnackbarBottomMarginPx(42, 2400, 1010, 168, 63)
        assertEquals(1010 - 42, 2400 - margin)
        // A sheet up to the status bar: the toast stays on screen, over the sheet's top and far from its buttons.
        val tall = WindowPolish.sheetSnackbarBottomMarginPx(42, 2400, 63, 168, 63)
        assertEquals(63 + 42, 2400 - tall - 168)
        // A sheet sliding out, below the window: the plain margin.
        assertEquals(42, WindowPolish.sheetSnackbarBottomMarginPx(42, 2400, 2500, 168, 63))
    }

    @Test
    fun stackMotionMathIsSymmetricalForLtrAndRtl() {
        assertEquals(1000f, StackMotionMath.pushEnterStartX(1000f, rtl = false), 0.01f)
        assertEquals(-1000f, StackMotionMath.pushEnterStartX(1000f, rtl = true), 0.01f)
        assertEquals(-220f, StackMotionMath.parallaxOffsetX(1000f, rtl = false), 0.01f)
        assertEquals(220f, StackMotionMath.parallaxOffsetX(1000f, rtl = true), 0.01f)
        assertEquals(1000f, StackMotionMath.popExitEndX(1000f, rtl = false), 0.01f)
        assertEquals(-1000f, StackMotionMath.popExitEndX(1000f, rtl = true), 0.01f)
        assertEquals(0f, StackMotionMath.pushEnterStartX(0f, rtl = false), 0.01f)
        assertEquals(54f, StackMotionMath.barShiftPx(3f, push = true, rtl = false), 0.01f)
        assertEquals(-54f, StackMotionMath.barShiftPx(3f, push = false, rtl = false), 0.01f)
        assertEquals(-54f, StackMotionMath.barShiftPx(3f, push = true, rtl = true), 0.01f)
        assertEquals(54f, StackMotionMath.barShiftPx(3f, push = false, rtl = true), 0.01f)
        // Predictive-back drag detection and monotonic exit scale clamping.
        assertFalse(StackMotionMath.isPredictiveBackDrag(1.0f))
        assertFalse(StackMotionMath.isPredictiveBackDrag(0.995f))
        assertTrue(StackMotionMath.isPredictiveBackDrag(0.96f))
        assertEquals(0.94f, StackMotionMath.predictiveBackEndScale(0.98f), 0.001f)
        assertEquals(0.90f, StackMotionMath.predictiveBackEndScale(0.90f), 0.001f)
        assertEquals(0.50f, StackMotionMath.predictiveBackEndScale(0.20f), 0.001f)
    }
}

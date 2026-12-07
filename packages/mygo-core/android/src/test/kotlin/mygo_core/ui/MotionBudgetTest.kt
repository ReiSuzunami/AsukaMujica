package mygo_core.ui

import mygo_core.player.PositionTickPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 1/2: the interlude dots' leaf view, the foreground-gated position
 * ticker, the instant re-center on lyrics becoming visible, the play button's
 * loading reveal, and the tabs' idle warm-up / mid-flight catch.
 */
class MotionBudgetTest {
    @After
    fun resetVisibility() = AppVisibility.resetForTest()

    // ---- interlude dots ------------------------------------------------------------------------------------

    private val d = 3f // px per dp
    private fun place(laneY: Float, rtl: Boolean = false, listW: Int = 1080, listH: Int = 2000) = InterludeDotsGeometry.place(
        laneY, listW, listH, (InterludeDotsGeometry.widthDp() * d).toInt(), (InterludeDotsGeometry.HEIGHT_DP * d).toInt(),
        InterludeDotsGeometry.INSET_DP * d, InterludeDotsGeometry.RADIUS_DP * d, InterludeDotsGeometry.PAD_DP * d, rtl,
    )

    @Test
    fun interludeDotsSitWhereTheListDrewThem() {
        val p = place(500f)!!
        // The first dot's center 27dp from the start edge, as the decoration drew it; centered on the lane.
        assertEquals(27f * d, p.left + InterludeDotsGeometry.PAD_DP * d, 1e-3f)
        assertEquals(500f, p.top + InterludeDotsGeometry.HEIGHT_DP * d / 2f, 1e-3f)
        assertFalse(p.clipped)
        // RTL: mirrored, the first dot 27dp from the right edge (drawn at the view's right side).
        val r = place(500f, rtl = true)!!
        val viewW = (InterludeDotsGeometry.widthDp() * d).toInt()
        assertEquals(1080f - 27f * d, r.left + viewW - InterludeDotsGeometry.PAD_DP * d, 1e-3f)
        // Tightly sized around three dots and their breathing radius (1.15 × 3dp).
        assertEquals(40f, InterludeDotsGeometry.widthDp(), 0f)
        assertTrue(InterludeDotsGeometry.PAD_DP > InterludeDotsGeometry.RADIUS_DP * 1.15f)
        assertTrue(InterludeDotsGeometry.HEIGHT_DP / 2f > InterludeDotsGeometry.RADIUS_DP * 1.15f)
    }

    @Test
    fun interludeDotsClipToTheListAndHideOutsideIt() {
        // Half above the list's top edge: clipped there, as the list's own canvas clipped them.
        val top = place(0f)!!
        assertTrue(top.clipped)
        assertEquals(30, top.clipTop)
        assertEquals(0, top.clipLeft)
        assertEquals(60, top.clipBottom)
        val bottom = place(2000f - 5f)!!
        assertTrue(bottom.clipped)
        assertEquals(35, bottom.clipBottom)
        // Wholly outside (the anchor row scrolled away) or no list: hidden.
        assertNull(place(-31f))
        assertNull(place(2031f))
        assertNull(place(Float.NaN))
        assertNull(place(500f, listW = 0))
    }

    // ---- foreground-gated ticker ------------------------------------------------------------------------

    @Test
    fun appVisibilityFollowsStartedActivities() {
        // Untracked (before WindowPolish.install): foreground, nothing gated.
        assertTrue(AppVisibility.isForeground)
        AppVisibility.onStopped(Any())
        assertTrue(AppVisibility.isForeground)
        val seen = mutableListOf<Boolean>()
        AppVisibility.addListener { seen += it }
        val main = Any()
        AppVisibility.startTracking(main)
        assertTrue(AppVisibility.isForeground)
        AppVisibility.onStarted(main) // already counted: no double count
        val signIn = Any()
        AppVisibility.onStarted(signIn)
        AppVisibility.onStopped(main)
        assertTrue(AppVisibility.isForeground) // another activity is still on screen
        AppVisibility.onStopped(signIn)
        assertFalse(AppVisibility.isForeground)
        AppVisibility.onStarted(main)
        assertTrue(AppVisibility.isForeground)
        // An activity destroyed without a stop no longer counts.
        AppVisibility.onDestroyed(main)
        assertFalse(AppVisibility.isForeground)
        assertEquals(listOf(false, true, false), seen)
        // Tracking with no activity running: background.
        AppVisibility.resetForTest()
        AppVisibility.startTracking(null)
        assertFalse(AppVisibility.isForeground)
    }

    @Test
    fun positionTicksPersistLightweightAndDisableTickerInBackground() {
        assertTrue(PositionTickPolicy.shouldRunTicker(playingLocally = true, foreground = true))
        assertFalse(PositionTickPolicy.shouldRunTicker(playingLocally = true, foreground = false))
        assertFalse(PositionTickPolicy.shouldRunTicker(playingLocally = false, foreground = true))

        val p = PositionTickPolicy(persistEvery = 5)
        val background = List(10) { p.tick(foreground = false) }
        assertEquals(listOf(4, 9), background.withIndex().filter { it.value.first }.map { it.index })
        assertTrue(background.none { it.second })

        val def = PositionTickPolicy()
        val foreground = List(PositionTickPolicy.PERSIST_EVERY) { def.tick(foreground = true) }
        assertTrue(foreground.all { it.second })
        assertEquals(listOf(PositionTickPolicy.PERSIST_EVERY - 1), foreground.withIndex().filter { it.value.first }.map { it.index })
    }

    // ---- lyrics: instant re-center when shown -------------------------------------------------------------

    @Test
    fun owedLyricsCenteringJumpsInstantly() {
        assertFalse(FocusDeferral.OWED_SCROLL_SMOOTH)
        val f = FocusDeferral()
        assertFalse(f.request(visible = false))
        assertTrue(f.onVisible(followPaused = false, hasLines = true))
    }

    // ---- play button loading reveal -------------------------------------------------------------------------

    @Test
    fun briefBufferingNeverShowsTheArc() {
        val r = LoadingReveal()
        r.set(true, 1_000L, animate = true)
        assertEquals(0f, r.alphaAt(1_000L), 0f)
        assertEquals(LoadingReveal.REVEAL_DELAY_MS, r.revealDelayMs(1_000L))
        assertFalse(r.spinning(1_100L))
        assertEquals(0f, r.alphaAt(1_149L), 0f)
        r.set(false, 1_140L, animate = true)
        assertEquals(0f, r.alphaAt(2_000L), 0f)
        assertNull(r.revealDelayMs(1_140L))
        assertFalse(r.spinning(2_000L))
    }

    @Test
    fun longLoadingFadesTheArcInAndOut() {
        val r = LoadingReveal()
        r.set(true, 0L, animate = true)
        assertTrue(r.spinning(150L))
        assertEquals(0.5f, r.alphaAt(210L), 1e-3f)
        assertEquals(1f, r.alphaAt(270L), 0f)
        assertEquals(1f, r.alphaAt(5_000L), 0f)
        r.set(false, 5_000L, animate = true)
        assertEquals(0.5f, r.alphaAt(5_060L), 1e-3f)
        assertTrue(r.spinning(5_060L)) // spinning while it fades out
        assertEquals(0f, r.alphaAt(5_120L), 0f)
        assertFalse(r.spinning(5_120L))
        // Loading again mid fade-out: back up from where it is, no new delay.
        r.set(true, 6_000L, animate = true)
        r.set(false, 6_000L + 150L + 60L, animate = true)
        r.set(true, 6_000L + 150L + 90L, animate = true)
        assertNull(r.revealDelayMs(6_240L))
        assertTrue(r.alphaAt(6_240L) > 0f)
        assertEquals(1f, r.alphaAt(6_400L), 0f)
    }

    @Test
    fun loadingArcSnapsWithoutMotion() {
        val r = LoadingReveal()
        r.set(true, 0L, animate = false) // reduce motion or hidden: the static ring at once
        assertEquals(1f, r.alphaAt(0L), 0f)
        assertNull(r.revealDelayMs(0L))
        r.set(false, 10L, animate = false)
        assertEquals(0f, r.alphaAt(10L), 0f)
        // A pending reveal hidden away snaps to loading's value.
        r.set(true, 100L, animate = true)
        r.snap()
        assertEquals(1f, r.alphaAt(100L), 0f)
    }

    // ---- tabs: idle warm-up and mid-flight catch ---------------------------------------------------------

    @Test
    fun idleWarmUpOnlyEverTouchesAdjacentTabs() {
        val empty = mutableSetOf(1, 2, 3)
        // Discover (0) on a cold start: only Search (1); never Library (2) or beyond.
        assertEquals(1, nextWarmUpTarget(0, 4) { it in empty })
        empty.remove(1)
        assertEquals(-1, nextWarmUpTarget(0, 4) { it in empty })
        // From the middle: the next tab first, then the previous one.
        assertEquals(3, nextWarmUpTarget(2, 4) { it in setOf(1, 3) })
        assertEquals(1, nextWarmUpTarget(2, 4) { it in setOf(1) })
        assertEquals(-1, nextWarmUpTarget(3, 4) { it == 4 })
        // Strict guards.
        assertTrue(warmUpAllowed(attachedShownLaidOut = true, sliding = false, dragging = false, modalOverlay = false, stackAtRoot = true))
        assertFalse(warmUpAllowed(attachedShownLaidOut = false, sliding = false, dragging = false, modalOverlay = false, stackAtRoot = true))
        assertFalse(warmUpAllowed(attachedShownLaidOut = true, sliding = true, dragging = false, modalOverlay = false, stackAtRoot = true))
        assertFalse(warmUpAllowed(attachedShownLaidOut = true, sliding = false, dragging = true, modalOverlay = false, stackAtRoot = true))
        assertFalse(warmUpAllowed(attachedShownLaidOut = true, sliding = false, dragging = false, modalOverlay = true, stackAtRoot = true))
        assertFalse(warmUpAllowed(attachedShownLaidOut = true, sliding = false, dragging = false, modalOverlay = false, stackAtRoot = false))
    }

    @Test
    fun aCaughtSlideContinuesFromTheExactPixel() {
        val w = 1000f
        // A tap 0 → 1 (selected 1 at once) caught at dx -300: page 1 sits at +700, so the drag starts there.
        assertEquals(700f, caughtDragDx(base = 0, neighbor = 1, selected = 1, slideDx = -300f, pageWidth = w, rtl = false)!!, 1e-3f)
        // Its pages as the drag places them: page 1 at +700 exposes page 0 at -300, exactly where it was.
        assertEquals(-1, logicalTabStep(700f, rtl = false))
        assertEquals(-300f, 700f + slideIncomingStart(1, 0, w, rtl = false), 1e-3f)
        // A released swipe settling (selected still the base) keeps its offset.
        assertEquals(-420f, caughtDragDx(2, 3, 2, -420f, w, rtl = false)!!, 0f)
        // RTL mirrors the neighbor's side.
        assertEquals(-700f, caughtDragDx(0, 1, 1, 300f, w, rtl = true)!!, 1e-3f)
        // Not catchable: no neighbor, non-adjacent tabs, a selection elsewhere, no width.
        assertNull(caughtDragDx(0, -1, 0, 0f, w, rtl = false))
        assertNull(caughtDragDx(0, 2, 2, -300f, w, rtl = false))
        assertNull(caughtDragDx(0, 1, 3, -300f, w, rtl = false))
        assertNull(caughtDragDx(0, 1, 1, -300f, 0f, rtl = false))
        assertNotNull(caughtDragDx(1, 0, 0, 200f, w, rtl = false))
    }
}

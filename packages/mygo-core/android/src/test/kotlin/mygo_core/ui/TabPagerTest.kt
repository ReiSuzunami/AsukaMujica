package mygo_core.ui

import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TabPagerTest {
    private val slop = 24f
    private val d = 2.75f
    private val w = 1080f

    private fun at(angleDeg: Double, r: Float = 60f, left: Boolean = true): Pair<Float, Float> {
        val rad = Math.toRadians(angleDeg)
        return (r * cos(rad)).toFloat() * (if (left) -1 else 1) to (r * sin(rad)).toFloat()
    }

    private fun swipe(angleDeg: Double, r: Float = 60f, canSwitch: Boolean = true, childCan: Boolean = false): TabSwipeDecision {
        val (dx, dy) = at(angleDeg, r)
        return decideTabSwipe(dx, dy, slop, canSwitch, childCan)
    }

    // decideTabSwipe

    @Test fun insideSlopStaysUndecided() {
        assertEquals(TabSwipeDecision.UNDECIDED, decideTabSwipe(0f, 0f, slop, true, false))
        assertEquals(TabSwipeDecision.UNDECIDED, decideTabSwipe(-slop, 0f, slop, true, false))
        assertEquals(TabSwipeDecision.UNDECIDED, decideTabSwipe(-(slop + 1f), 0f, slop, true, false))
        assertEquals(TabSwipeDecision.UNDECIDED, decideTabSwipe(0f, slop, slop, true, false))
        assertEquals(TabSwipeDecision.UNDECIDED, decideTabSwipe(-slop, -slop, slop, true, false))
    }

    @Test fun verticalAndSteepDiagonalsYield() {
        assertEquals(TabSwipeDecision.YIELD, decideTabSwipe(0f, slop + 1f, slop, true, false))
        assertEquals(TabSwipeDecision.YIELD, decideTabSwipe(0f, -(slop + 1f), slop, true, false))
        assertEquals(TabSwipeDecision.YIELD, swipe(60.0))
        assertEquals(TabSwipeDecision.YIELD, swipe(45.0))
        assertEquals(TabSwipeDecision.YIELD, swipe(40.0))
    }

    @Test fun horizontalInsideConeCaptures() {
        assertEquals(TabSwipeDecision.CAPTURE, decideTabSwipe(-(slop + 2f), 0f, slop, true, false))
        assertEquals(TabSwipeDecision.CAPTURE, decideTabSwipe(slop + 2f, 0f, slop, true, false))
        assertEquals(TabSwipeDecision.CAPTURE, swipe(0.0))
        assertEquals(TabSwipeDecision.CAPTURE, swipe(20.0))
        assertEquals(TabSwipeDecision.CAPTURE, swipe(37.0))
    }

    @Test fun conesAreComplementaryAtTheBoundary() {
        // dy == 0.8 * dx: inside the horizontal cone (ax >= ay * 1.25), not the vertical one (ay > ax * 0.8).
        assertEquals(TabSwipeDecision.CAPTURE, decideTabSwipe(-50f, 40f, slop, true, false))
        assertEquals(TabSwipeDecision.YIELD, decideTabSwipe(-50f, 40.5f, slop, true, false))
    }

    @Test fun singleFrameFastFlicks() {
        // One MOVE far past the slop on both axes: decided by the cone alone.
        assertEquals(TabSwipeDecision.CAPTURE, decideTabSwipe(-120f, 90f, slop, true, false))
        assertEquals(TabSwipeDecision.YIELD, decideTabSwipe(-120f, 100f, slop, true, false))
    }

    @Test fun carouselThatCanScrollYields() {
        assertEquals(TabSwipeDecision.YIELD, swipe(0.0, childCan = true))
        assertEquals(TabSwipeDecision.YIELD, swipe(20.0, childCan = true))
    }

    @Test fun carouselAtItsEdgeCaptures() {
        assertEquals(TabSwipeDecision.CAPTURE, swipe(0.0, childCan = false))
        assertEquals(TabSwipeDecision.CAPTURE, swipe(15.0, childCan = false))
    }

    @Test fun edgeTabYields() {
        assertEquals(TabSwipeDecision.YIELD, swipe(0.0, canSwitch = false))
        assertEquals(TabSwipeDecision.YIELD, decideTabSwipe(slop + 2f, 0f, slop, false, false))
    }

    @Test fun nonPositiveSlopFloorsToOnePixel() {
        assertEquals(TabSwipeDecision.UNDECIDED, decideTabSwipe(-2f, 0f, 0f, true, false))
        assertEquals(TabSwipeDecision.CAPTURE, decideTabSwipe(-2.5f, 0f, 0f, true, false))
        assertEquals(TabSwipeDecision.CAPTURE, decideTabSwipe(-2.5f, 0f, -10f, true, false))
        assertEquals(TabSwipeDecision.YIELD, decideTabSwipe(0f, 1.5f, -10f, true, false))
    }

    // logicalTabStep

    @Test fun logicalStepLtr() {
        assertEquals(1, logicalTabStep(-10f, rtl = false))
        assertEquals(-1, logicalTabStep(10f, rtl = false))
        assertEquals(0, logicalTabStep(0f, rtl = false))
    }

    @Test fun logicalStepRtl() {
        assertEquals(-1, logicalTabStep(-10f, rtl = true))
        assertEquals(1, logicalTabStep(10f, rtl = true))
        assertEquals(0, logicalTabStep(0f, rtl = true))
    }

    // decideTabSettle

    private fun settle(dx: Float, vx: Float = 0f, rtl: Boolean = false, canPrev: Boolean = true, canNext: Boolean = true, width: Float = w) =
        decideTabSettle(dx, width, vx, d, rtl, canPrev, canNext)

    @Test fun slowReleasePastThresholdCommits() {
        assertEquals(1, settle(-w * 0.28f))
        assertEquals(1, settle(-w * 0.6f))
        assertEquals(-1, settle(w * 0.3f))
    }

    @Test fun slowReleaseBelowThresholdSnapsBack() {
        assertEquals(0, settle(-w * 0.27f))
        assertEquals(0, settle(w * 0.1f))
        assertEquals(0, settle(-w * 0.27f, vx = -449f * d))
    }

    @Test fun fastAgreeingFlingCommitsFromSixteenDp() {
        assertEquals(1, settle(-16f * d, vx = -450f * d))
        assertEquals(1, settle(-40f * d, vx = -2000f * d))
        assertEquals(-1, settle(20f * d, vx = 900f * d))
    }

    @Test fun tinyAccidentalFlingDoesNotCommit() {
        assertEquals(0, settle(-15f * d, vx = -3000f * d))
        assertEquals(0, settle(5f, vx = 5000f))
    }

    @Test fun fastOpposingFlingCancelsEvenPastThreshold() {
        assertEquals(0, settle(-w * 0.6f, vx = 450f * d))
        assertEquals(0, settle(w * 0.9f, vx = -1000f * d))
        // Slower than the fling threshold: the distance decides.
        assertEquals(1, settle(-w * 0.6f, vx = 300f * d))
    }

    @Test fun settleMirrorsRightToLeft() {
        assertEquals(-1, settle(-w * 0.4f, rtl = true))
        assertEquals(1, settle(w * 0.4f, rtl = true))
        assertEquals(1, settle(20f * d, vx = 900f * d, rtl = true))
    }

    @Test fun settleRespectsEdgeTabs() {
        assertEquals(0, settle(w * 0.5f, canPrev = false))
        assertEquals(0, settle(-w * 0.5f, canNext = false))
        assertEquals(1, settle(-w * 0.5f, canPrev = false))
        assertEquals(0, settle(-w * 0.5f, rtl = true, canPrev = false))
        assertEquals(0, settle(w * 0.5f, rtl = true, canNext = false))
    }

    @Test fun settleGuardsZeroWidthAndDx() {
        assertEquals(0, settle(-500f, width = 0f))
        assertEquals(0, settle(-500f, width = -1f))
        assertEquals(0, settle(0f, vx = -5000f))
    }

    // slideIncomingStart

    @Test fun incomingStartLtr() {
        assertEquals(w, slideIncomingStart(0, 1, w, rtl = false), 0f)
        assertEquals(w, slideIncomingStart(0, 3, w, rtl = false), 0f)
        assertEquals(-w, slideIncomingStart(2, 1, w, rtl = false), 0f)
    }

    @Test fun incomingStartRtl() {
        assertEquals(-w, slideIncomingStart(0, 1, w, rtl = true), 0f)
        assertEquals(w, slideIncomingStart(2, 0, w, rtl = true), 0f)
    }

    @Test fun incomingStartSameTabOrZeroWidth() {
        assertEquals(0f, slideIncomingStart(1, 1, w, rtl = false), 0f)
        assertEquals(0f, slideIncomingStart(0, 1, 0f, rtl = false), 0f)
        assertEquals(0f, slideIncomingStart(0, 1, -5f, rtl = true), 0f)
    }

    @Test fun dragExposesTheIncomingSideOfTheNeighbor() {
        // Dragging left in LTR exposes the next tab, whose start is to the right of the current page.
        val dx = -300f
        val neighbor = 1 + logicalTabStep(dx, rtl = false)
        assertEquals(2, neighbor)
        assertEquals(w + dx, dx + slideIncomingStart(1, neighbor, w, rtl = false), 0f)
        val rtlNeighbor = 1 + logicalTabStep(dx, rtl = true)
        assertEquals(0, rtlNeighbor)
        assertEquals(w + dx, dx + slideIncomingStart(1, rtlNeighbor, w, rtl = true), 0f)
    }

    // clampTabDragDx

    @Test fun clampLtrEdges() {
        assertEquals(0f, clampTabDragDx(200f, w, rtl = false, canPrev = false, canNext = true), 0f)
        assertEquals(-200f, clampTabDragDx(-200f, w, rtl = false, canPrev = false, canNext = true), 0f)
        assertEquals(0f, clampTabDragDx(-200f, w, rtl = false, canPrev = true, canNext = false), 0f)
        assertEquals(200f, clampTabDragDx(200f, w, rtl = false, canPrev = true, canNext = false), 0f)
    }

    @Test fun clampRtlEdges() {
        assertEquals(0f, clampTabDragDx(-200f, w, rtl = true, canPrev = false, canNext = true), 0f)
        assertEquals(200f, clampTabDragDx(200f, w, rtl = true, canPrev = false, canNext = true), 0f)
        assertEquals(0f, clampTabDragDx(200f, w, rtl = true, canPrev = true, canNext = false), 0f)
        assertEquals(-200f, clampTabDragDx(-200f, w, rtl = true, canPrev = true, canNext = false), 0f)
    }

    @Test fun clampToOnePage() {
        assertEquals(-w, clampTabDragDx(-5000f, w, rtl = false, canPrev = true, canNext = true), 0f)
        assertEquals(w, clampTabDragDx(5000f, w, rtl = false, canPrev = true, canNext = true), 0f)
        assertEquals(0f, clampTabDragDx(-100f, 0f, rtl = false, canPrev = true, canNext = true), 0f)
        assertEquals(0f, clampTabDragDx(0f, w, rtl = false, canPrev = true, canNext = true), 0f)
    }

    // settleDurationMs

    @Test fun durationStaysWithinBounds() {
        val cases = listOf(
            settleDurationMs(0f, w, 0f, d),
            settleDurationMs(w, w, 0f, d),
            settleDurationMs(-5 * w, w, 0f, d),
            settleDurationMs(-w, w, -100000f, d),
            settleDurationMs(-w, w, 100000f, d),
            settleDurationMs(-w, 0f, 0f, d),
        )
        for (ms in cases) assertTrue("$ms", ms in 150L..250L)
        assertEquals(150L, settleDurationMs(0f, w, 0f, d))
        assertEquals(250L, settleDurationMs(-w, w, 0f, d))
    }

    @Test fun shorterDistanceIsFaster() {
        assertTrue(settleDurationMs(-w * 0.2f, w, 0f, d) < settleDurationMs(-w * 0.8f, w, 0f, d))
    }

    @Test fun agreeingVelocityIsFasterOpposingIsNot() {
        val slow = settleDurationMs(-w * 0.7f, w, 0f, d)
        val fast = settleDurationMs(-w * 0.7f, w, -2000f * d, d)
        val faster = settleDurationMs(-w * 0.7f, w, -4000f * d, d)
        val opposing = settleDurationMs(-w * 0.7f, w, 2000f * d, d)
        assertTrue(fast < slow)
        assertTrue(faster < fast)
        assertEquals(slow, opposing)
    }

    @Test fun singleMoveFastFlickPreservesExcessDisplacementAcrossSlop() {
        val originLeft = initialDragOriginX(downX = 500f, moveX = 350f, touchSlop = slop)
        val dxLeft = clampTabDragDx(350f - originLeft, w, rtl = false, canPrev = false, canNext = true)
        assertEquals(-(150f - slop), dxLeft, 1e-4f)
        assertEquals(1, decideTabSettle(dxLeft, w, vx = -2200f, d, rtl = false, canPrev = false, canNext = true))

        val originRight = initialDragOriginX(downX = 200f, moveX = 360f, touchSlop = slop)
        val dxRight = clampTabDragDx(360f - originRight, w, rtl = false, canPrev = true, canNext = false)
        assertEquals(160f - slop, dxRight, 1e-4f)
        assertEquals(-1, decideTabSettle(dxRight, w, vx = 2200f, d, rtl = false, canPrev = true, canNext = false))

        // Barely past slop starts smoothly near 0 with no jump.
        val gentleOrigin = initialDragOriginX(downX = 500f, moveX = 500f - slop - 1.5f, touchSlop = slop)
        assertEquals(-1.5f, (500f - slop - 1.5f) - gentleOrigin, 1e-4f)
    }

    // Caught slides (catchableRemaining / caughtDragTab / caughtDragDx / canMoveCaught)

    @Test fun stillTapOnCaughtTapSlideFinishesTowardItsTarget() {
        // A bar tap Discover (0) -> Search (1), selected 1 at once, pages 40% of the way (base at -0.4w).
        val sel = caughtDragTab(neighbor = 1, expectedSelected = 1, commitTo = -1)
        assertEquals(1, sel)
        assertEquals(-0.6f * w, catchableRemaining(-0.4f * w, -w, d)!!, 1e-3f)
        val raw = caughtDragDx(base = 0, neighbor = 1, selected = sel, slideDx = -0.4f * w, pageWidth = w, rtl = false)!!
        val dx = clampTabDragDx(raw, w, rtl = false, canPrev = true, canNext = true)
        assertEquals(0.6f * w, dx, 1e-3f)
        // A still press (a tap on Search's field) never leaves the pending state: its release settles step 0 on Search.
        val jitter = decideTabSwipe(3f, -2f, slop, canMoveCaught(dx, 3f, sel, 3, rtl = false), childCanScrollInDir = false)
        assertEquals(TabSwipeDecision.UNDECIDED, jitter)
        // The plain drag rule would have bounced it back to Discover.
        assertEquals(-1, decideTabSettle(dx, w, vx = 0f, d, rtl = false, canPrev = true, canNext = true))
    }

    @Test fun verticalMoveOnCaughtSlideYieldsToTheTree() {
        // Caught at Search +0.6w: a vertical scroll with slight horizontal jitter goes to the list (the slide
        // finishes toward Search) instead of dragging the pages back.
        val caught = 0.6f * w
        for ((dx, dy) in listOf(0f to slop + 1f, 6f to -(slop + 5f), -20f to 40f, 18f to 30f)) {
            val canSwitch = canMoveCaught(caught, dx, from = 1, pageCount = 3, rtl = false)
            assertEquals("dx=$dx dy=$dy", TabSwipeDecision.YIELD, decideTabSwipe(dx, dy, slop, canSwitch, false))
        }
        // A carousel on Search that can still scroll that way keeps the horizontal drag too.
        assertEquals(TabSwipeDecision.YIELD, decideTabSwipe(-40f, 0f, slop, canMoveCaught(caught, -40f, 1, 3, false), true))
    }

    @Test fun canMoveCaughtTowardItsPlaceOrAnExistingTab() {
        // Discover -> Search caught at +0.6w: back toward Discover or on toward Search's place both move.
        assertTrue(canMoveCaught(0.6f * w, -40f, from = 1, pageCount = 3, rtl = false))
        assertTrue(canMoveCaught(0.6f * w, 40f, from = 1, pageCount = 3, rtl = false))
        // Search -> Library (last) caught at +0.6w: dragging left toward 0 moves though no tab lies past Library.
        assertTrue(canMoveCaught(0.6f * w, -40f, from = 2, pageCount = 3, rtl = false))
        assertTrue(canMoveCaught(0.6f * w, 40f, from = 2, pageCount = 3, rtl = false))
        // ...but a drag past the last tab's place (already beyond 0) has nowhere to go.
        assertFalse(canMoveCaught(-0.1f * w, -40f, from = 2, pageCount = 3, rtl = false))
        assertFalse(canMoveCaught(0.1f * w, 40f, from = 0, pageCount = 3, rtl = false))
        // Right to left: the later tab enters from the left (negative), so a right drag heads back toward 0.
        assertTrue(canMoveCaught(-0.6f * w, 40f, from = 2, pageCount = 3, rtl = true))
        assertFalse(canMoveCaught(0.1f * w, 40f, from = 2, pageCount = 3, rtl = true))
        // No movement, or a single tab: nothing to move.
        assertFalse(canMoveCaught(0.6f * w, 0f, from = 1, pageCount = 3, rtl = false))
        assertFalse(canMoveCaught(0.6f * w, -40f, from = 0, pageCount = 1, rtl = false))
    }

    @Test fun edgeCaughtDragStopsAtTheLastTabsPlace() {
        // Library (last) caught at +0.6w, dragged left 0.8w: it stops in place rather than exposing a fourth tab.
        val downX = 900f
        val x = downX - 0.8f * w - slop
        val origin = initialDragOriginX(downX, x, slop) - 0.6f * w
        assertEquals(0f, clampTabDragDx(x - origin, w, rtl = false, canPrev = true, canNext = false), 1e-3f)
        assertEquals(0, decideTabSettle(0f, w, vx = -1500f, d, rtl = false, canPrev = true, canNext = false))
    }

    @Test fun rapidSecondSwipeGoesOnFromTheCommittingTab() {
        // A released swipe settling Discover (0) -> Search (1), still selected 0, half way (base at -0.5w).
        val sel = caughtDragTab(neighbor = 1, expectedSelected = 0, commitTo = 1)
        assertEquals(1, sel)
        val raw = caughtDragDx(base = 0, neighbor = 1, selected = sel, slideDx = -0.5f * w, pageWidth = w, rtl = false)!!
        val caught = clampTabDragDx(raw, w, rtl = false, canPrev = true, canNext = true)
        assertEquals(0.5f * w, caught, 1e-3f)
        // The first MOVE past the slop captures the deferred catch...
        val downX = 1000f
        val first = downX - slop - 2f
        assertEquals(TabSwipeDecision.CAPTURE, decideTabSwipe(first - downX, 0f, slop, canMoveCaught(caught, first - downX, sel, 3, false), false))
        // ...and the pages go on from +0.5w with no jump: just past the slop they sit 2 px further left.
        val origin = initialDragOriginX(downX, first, slop) - caught
        assertEquals(caught - 2f, first - origin, 1e-3f)
        // Dragging on left by 0.8w past the slop moves Search to -0.3w, exposing Library (2), and settles there.
        val x = downX - 0.8f * w - slop
        val dx = clampTabDragDx(x - origin, w, rtl = false, canPrev = true, canNext = true)
        assertEquals(-0.3f * w, dx, 1e-3f)
        assertEquals(1, logicalTabStep(dx, rtl = false))
        assertEquals(1, decideTabSettle(dx, w, vx = 0f, d, rtl = false, canPrev = true, canNext = true))
        // A settle snapping back (no commit) is still caught on the tab it started from.
        assertEquals(0, caughtDragTab(neighbor = 1, expectedSelected = 0, commitTo = -1))
    }

    @Test fun nearlyFinishedSlidePassesThrough() {
        val end = -w
        assertEquals(null, catchableRemaining(end, end, d))
        assertEquals(null, catchableRemaining(end + 4f * d, end, d))
        assertEquals(null, catchableRemaining(end + 3f * d, end, d))
        assertEquals(-5f * d, catchableRemaining(end + 5f * d, end, d)!!, 1e-3f)
        // Density floors at 0.5 (2 px).
        assertEquals(null, catchableRemaining(2f, 0f, 0f))
        assertEquals(-3f, catchableRemaining(3f, 0f, 0f)!!, 1e-4f)
    }
}

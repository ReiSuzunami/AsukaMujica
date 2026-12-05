package mygo_core.ui

import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HorizontalScrollPriorityTest {
    private val slop = 24f

    /** Finger drag of length r at angleDeg from horizontal; sign picks left/right and up/down. */
    private fun drag(angleDeg: Double, r: Float = 40f, left: Boolean = false, up: Boolean = false): Pair<Float, Float> {
        val rad = Math.toRadians(angleDeg)
        val dx = (r * cos(rad)).toFloat() * if (left) -1 else 1
        val dy = (r * sin(rad)).toFloat() * if (up) -1 else 1
        return dx to dy
    }

    private fun decide(angleDeg: Double, canScroll: Boolean = true, left: Boolean = false, up: Boolean = false): AxisDecision {
        val (dx, dy) = drag(angleDeg, left = left, up = up)
        return decideAxis(dx, dy, slop, canScroll)
    }

    @Test fun movementsInsideSlopStayUndecided() {
        assertEquals(AxisDecision.UNDECIDED, decideAxis(0f, 0f, slop, true))
        assertEquals(AxisDecision.UNDECIDED, decideAxis(slop, 0f, slop, true))
        assertEquals(AxisDecision.UNDECIDED, decideAxis(-slop, slop * 0.9f, slop, true))
        assertEquals(AxisDecision.UNDECIDED, decideAxis(0f, slop, slop, true))
    }

    /** Sol P1 #1: a short sideways nudge then a straight-down drag must hand the list the gesture. */
    @Test fun sidewaysNudgeThenDownwardDragBecomesVertical() {
        assertEquals(AxisDecision.UNDECIDED, decideAxis(-0.5f * slop, 0f, slop, true))
        assertEquals(AxisDecision.VERTICAL, decideAxis(-0.5f * slop, 1.1f * slop, slop, true))
        assertEquals(AxisDecision.UNDECIDED, decideAxis(-0.9f * slop, 1.05f * slop, slop, true))
        assertEquals(AxisDecision.VERTICAL, decideAxis(-0.9f * slop, 1.2f * slop, slop, true))
    }

    /** Sol P1 #1: horizontal never locks before |dx| clears the carousel's own slop. */
    @Test fun neverLocksHorizontalInsideSlop() {
        for (dx in listOf(0.1f, 0.35f, 0.5f, 0.9f, 1f)) {
            for (dy in listOf(0f, 0.3f, 0.6f)) {
                assertEquals("dx=$dx dy=$dy", AxisDecision.UNDECIDED, decideAxis(-dx * slop, dy * slop, slop, true))
            }
        }
        // +1 px margin covers HorizontalScrollView's int-truncated coordinates.
        assertEquals(AxisDecision.UNDECIDED, decideAxis(slop + 1f, 0f, slop, true))
        assertEquals(AxisDecision.HORIZONTAL, decideAxis(slop + 1.1f, 0f, slop, true))
    }

    /** Sol P1 #2: a fast single-frame 45° flick resolves on that frame. */
    @Test fun fastSingleFrameDiagonalFlickResolvesImmediately() {
        assertEquals(AxisDecision.HORIZONTAL, decideAxis(-1.5f * slop, -1.5f * slop, slop, true))
        assertEquals(AxisDecision.VERTICAL, decideAxis(-1.5f * slop, -1.5f * slop, slop, false))
    }

    @Test fun pureHorizontalIsHorizontalBothWays() {
        assertEquals(AxisDecision.HORIZONTAL, decide(0.0))
        assertEquals(AxisDecision.HORIZONTAL, decide(0.0, left = true))
    }

    @Test fun diagonalSwipesWithinConeAreHorizontal() {
        for (angle in listOf(0.0, 30.0, 45.0, 50.0)) {
            for (left in listOf(false, true)) for (up in listOf(false, true)) {
                assertEquals("angle=$angle left=$left up=$up", AxisDecision.HORIZONTAL, decide(angle, left = left, up = up))
            }
        }
    }

    @Test fun steepSwipesAreVertical() {
        for (angle in listOf(60.0, 75.0, 90.0)) {
            for (left in listOf(false, true)) for (up in listOf(false, true)) {
                assertEquals("angle=$angle left=$left up=$up", AxisDecision.VERTICAL, decide(angle, left = left, up = up))
            }
        }
    }

    @Test fun edgeClampedCarouselYieldsToVertical() {
        for (angle in listOf(0.0, 30.0, 45.0, 50.0)) {
            assertEquals("angle=$angle", AxisDecision.VERTICAL, decide(angle, canScroll = false))
        }
    }

    @Test fun dragScrollDirectionSignConvention() {
        assertEquals(1, dragScrollDirection(-5f))
        assertEquals(-1, dragScrollDirection(5f))
        assertEquals(-1, dragScrollDirection(0f))
    }

    @Test fun nonPositiveSlopFloorsAtOnePixel() {
        for (s in listOf(0f, -5f)) {
            assertEquals("slop=$s", AxisDecision.UNDECIDED, decideAxis(2f, 0f, s, true))
            assertEquals("slop=$s", AxisDecision.HORIZONTAL, decideAxis(2.1f, 0f, s, true))
            assertEquals("slop=$s", AxisDecision.UNDECIDED, decideAxis(0f, 1f, s, true))
            assertEquals("slop=$s", AxisDecision.VERTICAL, decideAxis(0f, 1.1f, s, true))
        }
    }

    /** Sol P1: decorative gradient veil (a11yHidden leaf) must pass through so tab swipes in the 8dp gap work. */
    @Test fun decorativeA11yHiddenVeilPassesThroughWhileRealSurfacesBlock() {
        assertTrue(isPassThroughContainer(hasBackground = true, isClickable = false, isFocusable = false, isHorizontalScroller = false, childCount = 0, a11yHidden = true))
        assertTrue(isPassThroughContainer(hasBackground = false, isClickable = false, isFocusable = false, isHorizontalScroller = false, childCount = 2, a11yHidden = false))
        assertFalse(isPassThroughContainer(hasBackground = true, isClickable = false, isFocusable = false, isHorizontalScroller = false, childCount = 0, a11yHidden = false))
        assertFalse(isPassThroughContainer(hasBackground = true, isClickable = false, isFocusable = false, isHorizontalScroller = false, childCount = 1, a11yHidden = true))
        assertFalse(isPassThroughContainer(hasBackground = true, isClickable = true, isFocusable = false, isHorizontalScroller = false, childCount = 0, a11yHidden = true))
        assertFalse(isPassThroughContainer(hasBackground = false, isClickable = false, isFocusable = false, isHorizontalScroller = true, childCount = 0, a11yHidden = true))
    }
}

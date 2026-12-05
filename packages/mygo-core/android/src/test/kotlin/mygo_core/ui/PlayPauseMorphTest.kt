package mygo_core.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayPauseMorphTest {
    private val d = 2.75f
    private val icon = 32f * d
    private val eps = 1e-4f

    private fun halves(t: Float, px: Float = icon): Pair<FloatArray, FloatArray> {
        val top = FloatArray(8)
        val bottom = FloatArray(8)
        PlayPauseMorph.writeHalves(t, px, top, bottom)
        return top to bottom
    }

    /** Rotates every (x, y) by +90° clockwise on a y-down canvas: (x, y) -> (-y, x). */
    private fun rotateCw90(q: FloatArray): FloatArray =
        FloatArray(8).also { for (i in 0 until 4) { it[i * 2] = -q[i * 2 + 1]; it[i * 2 + 1] = q[i * 2] } }

    /** Cross products of consecutive non-degenerate edges; all positive = strictly convex, CW on y-down. */
    private fun assertConvexCw(q: FloatArray, label: String) {
        val edges = ArrayList<Pair<Float, Float>>()
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            val ex = q[j * 2] - q[i * 2]
            val ey = q[j * 2 + 1] - q[i * 2 + 1]
            if (ex * ex + ey * ey > 1e-8f) edges += ex to ey
        }
        assertTrue("$label needs >= 3 edges", edges.size >= 3)
        for (i in edges.indices) {
            val (ax, ay) = edges[i]
            val (bx, by) = edges[(i + 1) % edges.size]
            val cross = ax * by - ay * bx
            assertTrue("$label edge $i cross=$cross must be > 0", cross > 1e-6f)
        }
    }

    private fun assertMirrored(top: FloatArray, bottom: FloatArray, label: String) {
        for (k in 0 until 4) {
            val m = 3 - k
            assertEquals("$label x$k", top[m * 2], bottom[k * 2], eps)
            assertEquals("$label y$k", -top[m * 2 + 1], bottom[k * 2 + 1], eps)
        }
    }

    @Test
    fun iconSizeBorderlessVsContained() {
        val b48 = PlayPauseMorph.iconSizePx(48f * d, 48f * d, d, borderless = true)
        assertEquals(23.04f, b48 / d, 1e-3f)
        assertEquals(48f * d * PlayPauseMorph.BORDERLESS_ICON_RATIO,
            PlayPauseMorph.iconSizePx(120f * d, 48f * d, d, borderless = true), eps)
        assertEquals(32f, PlayPauseMorph.iconSizePx(76f * d, 76f * d, d, borderless = false) / d, eps)
        assertEquals(32f * 58f / 76f, PlayPauseMorph.iconSizePx(58f * d, 58f * d, d, borderless = false) / d, 1e-3f)
    }

    @Test
    fun iconSizeFallsBackOnZeroBounds() {
        assertEquals(24f * d, PlayPauseMorph.iconSizePx(0f, 0f, d, borderless = true), eps)
        assertEquals(24f * d, PlayPauseMorph.iconSizePx(-5f, 48f, d, borderless = true), eps)
        // Contained falls back to the unscaled 32dp base.
        assertEquals(32f * d, PlayPauseMorph.iconSizePx(0f, 0f, d, borderless = false), eps)
    }

    @Test
    fun rotationIsClampedQuarterTurn() {
        assertEquals(0f, PlayPauseMorph.rotationDegrees(0f), 0f)
        assertEquals(45f, PlayPauseMorph.rotationDegrees(0.5f), eps)
        assertEquals(90f, PlayPauseMorph.rotationDegrees(1f), 0f)
        assertEquals(0f, PlayPauseMorph.rotationDegrees(-1f), 0f)
        assertEquals(90f, PlayPauseMorph.rotationDegrees(3f), 0f)
    }

    @Test
    fun opticalOffsetEasesToZero() {
        val start = PlayPauseMorph.opticalOffsetPx(0f, icon)
        assertEquals(icon * 0.055f, start, eps)
        assertTrue(start > 0f)
        var prev = start
        for (i in 1..20) {
            val v = PlayPauseMorph.opticalOffsetPx(i / 20f, icon)
            assertTrue("monotonic at $i", v < prev)
            prev = v
        }
        assertEquals(0f, PlayPauseMorph.opticalOffsetPx(1f, icon), eps)
        assertEquals(start, PlayPauseMorph.opticalOffsetPx(-2f, icon), eps)
    }

    @Test
    fun cornerRadiusZeroAtPlayRoundedAtPause() {
        assertEquals(0f, PlayPauseMorph.cornerRadiusPx(0f, icon), 0f)
        val pause = PlayPauseMorph.cornerRadiusPx(1f, icon)
        assertEquals(icon * 0.28f * 0.28f, pause, eps)
        assertTrue(pause > 0.5f)
        assertEquals(pause / 2f, PlayPauseMorph.cornerRadiusPx(0.5f, icon), eps)
        assertEquals(pause, PlayPauseMorph.cornerRadiusPx(2f, icon), eps)
    }

    @Test
    fun playOutlineAtZero() {
        val (top, bottom) = halves(0f)
        val h = icon / 2f
        val l = 0.78f * h
        val r = 0.92f * h
        val ph = 0.96f * h
        assertArrayEquals(floatArrayOf(-l, -ph, r, 0f, r, 0.5f, -l, 0.5f), top, eps)
        assertArrayEquals(floatArrayOf(-l, -0.5f, r, -0.5f, r, 0f, -l, ph), bottom, eps)
        assertConvexCw(top, "play top")
        assertConvexCw(bottom, "play bottom")
        assertMirrored(top, bottom, "play")
    }

    @Test
    fun seamFadesOutEarly() {
        val (top, _) = halves(0.04f)
        // Halfway through the fade window the seam is 0.25px, lerped toward -inner.
        assertEquals(0.25f + (-0.10f * icon - 0.25f) * 0.04f, top[5], eps)
        val (late, _) = halves(0.08f)
        // Past the fade window the seam no longer contributes: vertex 2 is a pure lerp to -inner.
        assertEquals(0.08f * -0.10f * icon, late[5], eps)
    }

    @Test
    fun pauseBarsAtOne() {
        val (top, bottom) = halves(1f)
        val len = 0.43f * icon
        val inner = 0.10f * icon
        val outer = 0.38f * icon
        assertArrayEquals(floatArrayOf(-len, -outer, len, -outer, len, -inner, -len, -inner), top, eps)
        assertArrayEquals(floatArrayOf(-len, inner, len, inner, len, outer, -len, outer), bottom, eps)
        assertConvexCw(top, "pause top")
        assertConvexCw(bottom, "pause bottom")
        assertMirrored(top, bottom, "pause")

        // After +90° CW: top -> right vertical bar, bottom -> left vertical bar.
        val right = rotateCw90(top)
        val left = rotateCw90(bottom)
        fun xs(q: FloatArray) = floatArrayOf(q[0], q[2], q[4], q[6])
        fun ys(q: FloatArray) = floatArrayOf(q[1], q[3], q[5], q[7])
        assertEquals(0.28f * icon, xs(right).max() - xs(right).min(), eps)
        assertEquals(0.86f * icon, ys(right).max() - ys(right).min(), eps)
        assertEquals(0.28f * icon, xs(left).max() - xs(left).min(), eps)
        assertEquals(0.86f * icon, ys(left).max() - ys(left).min(), eps)
        assertEquals(0.20f * icon, xs(right).min() - xs(left).max(), eps)
        assertTrue(xs(right).min() > 0f && xs(left).max() < 0f)
        assertEquals(-ys(right).min(), ys(right).max(), eps)
        assertConvexCw(right, "rotated right")
        assertConvexCw(left, "rotated left")
    }

    @Test
    fun intermediateQuadsStayConvexAndSymmetric() {
        for (t in floatArrayOf(0.02f, 0.1f, 0.25f, 0.5f, 0.75f, 0.9f, 0.99f)) {
            for (px in floatArrayOf(23f * d, icon, 48f)) {
                val (top, bottom) = halves(t, px)
                assertConvexCw(top, "top t=$t px=$px")
                assertConvexCw(bottom, "bottom t=$t px=$px")
                assertMirrored(top, bottom, "t=$t px=$px")
            }
        }
    }

    @Test
    fun progressIsClamped() {
        assertArrayEquals(halves(0f).first, halves(-1f).first, 0f)
        assertArrayEquals(halves(1f).second, halves(5f).second, 0f)
    }
}

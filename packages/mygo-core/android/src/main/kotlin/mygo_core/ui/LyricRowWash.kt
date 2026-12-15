package mygo_core.ui

import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/**
 * The soft rounded frame behind a row's picked texts. It opens from the middle of
 * them, or from the edge where it runs on from a picked neighbor row, and closes the
 * same way; a pick beside it stretches it. One run's rows each draw their own part.
 */
internal class LyricRowWash(private val row: View, private val radius: () -> Float) {
    /** What is picked in a row, and whether the frame runs on into the row above / below. */
    data class Span(val line: Boolean, val translation: Boolean, val above: Boolean, val below: Boolean) {
        val open get() = line || translation
    }

    /** Where a row's texts are (px, its own coordinates), the space kept around them, and the corner radius. */
    data class Geometry(
        val lineTop: Float, val lineBottom: Float, val translationTop: Float, val translationBottom: Float,
        val height: Float, val pad: Float, val radius: Float,
    )

    /** The picked span, or the one being closed. */
    private var span = Span(line = false, translation = false, above = false, below = false)
    private var open = false
    private var progress = 1f
    /** Where the running animation started; null top: from the span's closed edges. */
    private var fromTop: Float? = null
    private var fromBottom = 0f
    private var fromAlpha = 0f
    private var top = 0f
    private var bottom = 0f
    private var alpha = 0f
    private var animator: ValueAnimator? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun set(next: Span, animate: Boolean, durationMs: Long, ease: TimeInterpolator) {
        val same = if (next.open) open && next == span else !open
        if (same) {
            if (!animate) finish()
            return
        }
        animator?.cancel()
        animator = null
        fromTop = if (alpha > 0f) top else null
        fromBottom = bottom
        fromAlpha = alpha
        open = next.open
        if (open) span = next
        progress = if (animate) 0f else 1f
        row.invalidate()
        if (!animate) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = ease
            addUpdateListener {
                progress = it.animatedValue as Float
                row.invalidate()
            }
            start()
        }
    }

    /** Straight to where the running animation was going. */
    fun finish() {
        animator?.cancel()
        animator = null
        if (progress == 1f) return
        progress = 1f
        row.invalidate()
    }

    /** Clipped to the row, so a frame running on into a neighbor meets its part there, uncurved. */
    fun draw(canvas: Canvas, color: Int, g: Geometry, left: Float, right: Float) {
        if (!open && progress >= 1f) {
            alpha = 0f
            return
        }
        val closed = closedEdges(span, g)
        val (toTop, toBottom) = if (open) openEdges(span, g) else closed
        val (startTop, startBottom) = fromTop?.let { it to fromBottom } ?: closed
        top = startTop + (toTop - startTop) * progress
        bottom = startBottom + (toBottom - startBottom) * progress
        // Solid early while opening (the edges tell the story), gone with the edges while closing.
        alpha = if (open) fromAlpha + (1f - fromAlpha) * (progress * 2f).coerceAtMost(1f) else fromAlpha * (1f - progress)
        paint.color = (color and 0x00FFFFFF) or ((ALPHA * alpha).toInt() shl 24)
        val r = radius()
        canvas.save()
        canvas.clipRect(0f, 0f, row.width.toFloat(), g.height)
        canvas.drawRoundRect(left, top, right, bottom, r, r, paint)
        canvas.restore()
    }

    companion object {
        private const val ALPHA = 0x1F

        /** The frame's top and bottom; past the row's edge by a radius where it runs on. */
        fun openEdges(s: Span, g: Geometry): Pair<Float, Float> = Pair(
            when {
                s.above -> -g.radius
                s.line -> g.lineTop - g.pad
                else -> g.translationTop - g.pad
            },
            when {
                s.below -> g.height + g.radius
                s.translation -> g.translationBottom + g.pad
                else -> g.lineBottom + g.pad
            },
        )

        /** Where it opens from and closes to: the one edge it runs on from, else its middle. */
        fun closedEdges(s: Span, g: Geometry): Pair<Float, Float> {
            if (s.above && !s.below) return Pair(-g.radius, 0f)
            if (s.below && !s.above) return Pair(g.height, g.height + g.radius)
            val (top, bottom) = openEdges(s, g)
            return ((top + bottom) / 2f).let { Pair(it, it) }
        }
    }
}

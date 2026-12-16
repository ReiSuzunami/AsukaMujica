package mygo_core.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * [LyricsRootView]'s list spacing and interlude: the edge space that lets the
 * first and last rows reach the focus, the interlude's own lane (below the
 * anchor row, or carved out above the first) and its breathing dots. The dots
 * are a tiny leaf view over the list ([view], added by the host right above
 * the list), kept over the lane by [sync]: breathing redraws only it, never
 * the list.
 */
internal class LyricsInterludeDots(
    private val host: View,
    private val list: RecyclerView,
    private val layoutManager: LinearLayoutManager,
    private val dp: (Float) -> Float,
    private val shownActive: () -> Int,
    private val interlude: () -> Boolean,
    /** The list height → the height its focus is measured against ([LyricsController.focusBoxHeight]). */
    private val focusBox: (Int) -> Int,
    private val geometry: () -> LyricsGeometry,
) {
    private var breath = 0f
    private var breathAnimator: ValueAnimator? = null
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val laneHeight get() = dp(LyricsController.INTERLUDE_LANE_DP).toInt()
    private val dots = DotsView(host.context)
    private val clip = Rect()
    private var clipped = false

    /** The breathing dots: the host adds it (WRAP_CONTENT, top-left: placed by translation) right above the list. */
    val view: View get() = dots

    /** Room for the first and last rows to reach the focus, without padding the list itself. */
    val edgeSpace: RecyclerView.ItemDecoration = EdgeSpaceDecoration()
    /** The interlude's lane (the dots are drawn by [view]). */
    val lane: RecyclerView.ItemDecoration = InterludeDecoration()

    init {
        dots.visibility = View.INVISIBLE
        // Re-placed on every list layout (lane changes, resizes, data) and scroll.
        list.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> sync() }
        dots.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> sync() }
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) = sync()
        })
    }

    fun setColor(color: Int) {
        if (dotPaint.color == color) return
        dotPaint.color = color
        dots.invalidate()
    }

    /** Breathes while run (an interlude, playing, motion on, on screen); otherwise still. */
    fun update(run: Boolean) {
        if (!run) {
            stop()
            return
        }
        if (breathAnimator != null) return
        breathAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1600L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                breath = it.animatedValue as Float
                dots.invalidate()
            }
            start()
        }
    }

    fun stop() {
        breathAnimator?.cancel()
        breathAnimator = null
        breath = 0f
        dots.invalidate()
    }

    /** Back after lines were picked: in once the rows have opened their lane again. */
    fun fadeIn() {
        dots.animate().cancel()
        dots.alpha = 0f
        dots.animate().alpha(1f).setStartDelay(160L).setDuration(160L).start()
    }

    /**
     * Puts the dots over the interlude's lane (in RTL from the right), clipped
     * to the list as its own drawing was; hidden outside an interlude or with
     * the anchor row off screen.
     */
    fun sync() {
        val y = if (interlude() && list.visibility == View.VISIBLE) laneCenterY() else null
        val p = y?.let {
            InterludeDotsGeometry.place(
                it, list.width, list.height, dots.layoutWidth, dots.layoutHeight,
                dp(InterludeDotsGeometry.INSET_DP), dp(InterludeDotsGeometry.RADIUS_DP), dp(InterludeDotsGeometry.PAD_DP),
                host.layoutDirection == View.LAYOUT_DIRECTION_RTL,
            )
        }
        if (p == null) {
            if (dots.visibility != View.INVISIBLE) dots.visibility = View.INVISIBLE
            return
        }
        dots.translationX = list.left + p.left - dots.left
        dots.translationY = list.top + p.top - dots.top
        if (p.clipped) {
            if (!clipped || clip.left != p.clipLeft || clip.top != p.clipTop || clip.right != p.clipRight || clip.bottom != p.clipBottom) {
                clip.set(p.clipLeft, p.clipTop, p.clipRight, p.clipBottom)
                dots.clipBounds = clip
            }
        } else if (clipped) {
            dots.clipBounds = null
        }
        clipped = p.clipped
        if (dots.visibility != View.VISIBLE) dots.visibility = View.VISIBLE
    }

    /** The lane's center in the list's coordinates: below the anchor row, or above the first row; null off screen. */
    private fun laneCenterY(): Float? {
        val anchorIndex = shownActive()
        return if (anchorIndex < 0) {
            val firstRow = layoutManager.findViewByPosition(0) ?: return null
            firstRow.top - introLaneHeight(list) / 2f
        } else {
            val row = layoutManager.findViewByPosition(anchorIndex) ?: return null
            row.bottom + laneHeight / 2f
        }
    }

    private inner class EdgeSpaceDecoration : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
            val pos = parent.getChildAdapterPosition(view)
            if (pos == RecyclerView.NO_POSITION) return
            val h = if (parent.height > 0) parent.height else parent.measuredHeight
            if (pos == 0) {
                // A dot lane above the first row is carved out of this space, so the row never moves.
                val leading = geometry().leadingSpace(focusBox(h), parent.paddingTop)
                val lane = if (LyricsController.interludeLaneSide(0, shownActive(), interlude()) == LyricsController.LaneSide.TOP) {
                    LyricsController.introLaneHeight(leading, laneHeight)
                } else {
                    0
                }
                outRect.top = max(0, leading - lane)
            }
            if (pos == state.itemCount - 1) outRect.bottom = geometry().trailingSpace(h, parent.paddingBottom, focusBox(h))
        }
    }

    /** The intro lane above the first row, capped by the leading space it is carved out of (as [EdgeSpaceDecoration]). */
    private fun introLaneHeight(parent: RecyclerView): Int {
        val h = if (parent.height > 0) parent.height else parent.measuredHeight
        return LyricsController.introLaneHeight(geometry().leadingSpace(focusBox(h), parent.paddingTop), laneHeight)
    }

    /** The interlude's own lane: below the anchor row, or above the first. */
    private inner class InterludeDecoration : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
            val pos = parent.getChildAdapterPosition(view)
            when (LyricsController.interludeLaneSide(pos, shownActive(), interlude())) {
                LyricsController.LaneSide.TOP -> outRect.top += introLaneHeight(parent)
                LyricsController.LaneSide.BOTTOM -> outRect.bottom += laneHeight
                LyricsController.LaneSide.NONE -> Unit
            }
        }
    }

    /** The three dots, sized tightly around them; the first dot sits at the start side. */
    @SuppressLint("ViewConstructor")
    private inner class DotsView(context: Context) : View(context) {
        val layoutWidth: Int get() = dp(InterludeDotsGeometry.widthDp()).toInt()
        val layoutHeight: Int get() = dp(InterludeDotsGeometry.HEIGHT_DP).toInt()

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = setMeasuredDimension(layoutWidth, layoutHeight)

        override fun onDraw(canvas: Canvas) {
            val r = dp(InterludeDotsGeometry.RADIUS_DP)
            val spacing = dp(InterludeDotsGeometry.SPACING_DP)
            val pad = dp(InterludeDotsGeometry.PAD_DP)
            val rtl = host.layoutDirection == LAYOUT_DIRECTION_RTL
            val startX = if (rtl) width - pad else pad
            val y = height / 2f
            for (i in 0 until 3) {
                val phase = breath - i * 0.18f
                val wave = if (breathAnimator == null) 0.5f else (0.5f + 0.5f * sin(2.0 * Math.PI * phase).toFloat())
                dotPaint.alpha = (255 * (0.35f + 0.5f * wave)).toInt()
                val radius = r * (0.85f + 0.3f * wave)
                val x = if (rtl) startX - i * spacing else startX + i * spacing
                canvas.drawCircle(x, y, radius, dotPaint)
            }
        }
    }
}

/**
 * Where the interlude dots' leaf view goes over the list, as plain JVM code:
 * the first dot's center [INSET_DP] + [RADIUS_DP] from the list's start edge
 * (mirrored in RTL), the view [PAD_DP] around the outer dots' centers and
 * [HEIGHT_DP] tall, centered on the lane, and the part of it inside the list.
 */
internal object InterludeDotsGeometry {
    const val RADIUS_DP = 3f
    const val SPACING_DP = 12f
    const val INSET_DP = 24f
    /** From the view's edge to the outer dots' centers: room for the breathing radius (×1.15) and antialiasing. */
    const val PAD_DP = 8f
    const val HEIGHT_DP = 20f

    fun widthDp(): Float = 2 * PAD_DP + 2 * SPACING_DP

    /** The view's (left, top) in list coordinates and its visible part in its own; clipped: not all of it inside. */
    class Placement(
        val left: Float, val top: Float,
        val clipLeft: Int, val clipTop: Int, val clipRight: Int, val clipBottom: Int, val clipped: Boolean,
    )

    /** For a lane centered at laneY in a listW × listH list; null when none of the view is inside the list. */
    fun place(laneY: Float, listW: Int, listH: Int, viewW: Int, viewH: Int, inset: Float, radius: Float, pad: Float, rtl: Boolean): Placement? {
        if (laneY.isNaN() || listW <= 0 || listH <= 0 || viewW <= 0 || viewH <= 0) return null
        val firstDotX = if (rtl) listW - inset - radius else inset + radius
        val left = firstDotX - (if (rtl) viewW - pad else pad)
        val top = laneY - viewH / 2f
        val visLeft = max(0f, left)
        val visTop = max(0f, top)
        val visRight = min(listW.toFloat(), left + viewW)
        val visBottom = min(listH.toFloat(), top + viewH)
        if (visRight <= visLeft || visBottom <= visTop) return null
        val clipped = visLeft > left || visTop > top || visRight < left + viewW || visBottom < top + viewH
        return Placement(
            left, top,
            (visLeft - left).toInt(), (visTop - top).toInt(),
            ceil(visRight - left).toInt(), ceil(visBottom - top).toInt(), clipped,
        )
    }
}

package mygo_core.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel

/**
 * The lyrics' seek baseline, shown while the listener browses: a faint
 * hairline across the focus in the room past the end of the line under it
 * ([line], a list decoration: it never strikes any text through), ending at a tonal
 * pill with the start time of the line under it and a play glyph: the
 * pill seeks there (no glyph, and no press, when seeking isn't allowed).
 * Only the pill takes touches. Both fade in and out together (instantly
 * under reduce motion or while hidden). The host places it with [placeAt]
 * and fills it with [bind].
 */
internal class LyricsSeekBaseline(
    context: Context,
    private val dp: (Float) -> Float,
    /** Redraws the list, which draws the hairline. */
    private val invalidateLine: () -> Unit,
    /** Where the text of the line under the baseline ends, in list x (its right edge; left in RTL); null: none. */
    private val textEnd: () -> Float?,
    onSeek: () -> Unit,
) {
    private val frame = FrameLayout(context)
    private val pill = LinearLayout(context)
    private val shape = MaterialShapeDrawable(ShapeAppearanceModel.builder().setAllCornerSizes(ShapeAppearanceModel.PILL).build())
    private val time = TextView(context)
    private val glyph = PlayGlyph(context)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var lineColor = 0
    private var focusY = 0
    private var label = DEFAULT_LABEL
    private var timeText = ""
    private var seekable = true

    /** The host adds it MATCH_PARENT × [heightPx], top-left: placed by translation. */
    val view: View get() = frame
    val heightPx: Int get() = dp(HEIGHT_DP).toInt()
    private var lastSpan: Pair<Float, Float>? = null

    /** The hairline, under the rows: from the text's start inset to just before the pill. */
    val line: RecyclerView.ItemDecoration = object : RecyclerView.ItemDecoration() {
        override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
            if (!frame.isVisible || frame.alpha <= 0f) return
            val rtl = parent.layoutDirection == View.LAYOUT_DIRECTION_RTL
            // Fading out, the line has let go of its row: keep the last span, never a full-width stroke.
            if (frame.tag != HIDING) {
                lastSpan = segment(textEnd(), if (rtl) pill.right.toFloat() else pill.left.toFloat(), parent.width.toFloat(), dp(24f), dp(12f), dp(24f), rtl)
            }
            val (from, to) = lastSpan ?: return
            linePaint.color = lineColor
            linePaint.alpha = (android.graphics.Color.alpha(lineColor) * frame.alpha).toInt()
            linePaint.strokeWidth = dp(1f).coerceAtLeast(1f)
            c.drawLine(from, focusY.toFloat(), to, focusY.toFloat(), linePaint)
        }
    }

    init {
        frame.visibility = View.GONE
        frame.isClickable = false
        frame.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        pill.orientation = LinearLayout.HORIZONTAL
        pill.gravity = Gravity.CENTER_VERTICAL
        pill.setPaddingRelative(dp(14f).toInt(), 0, dp(12f).toInt(), 0)
        // A 36dp pill in a 48dp touch target: the inset strips are outside the ripple and the fill.
        val inset = dp(6f).toInt()
        pill.background = RippleDrawable(ColorStateList.valueOf(0x33000000), InsetDrawable(shape, 0, inset, 0, inset), null)
        pill.isClickable = true
        pill.isFocusable = true
        time.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        time.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        time.fontFeatureSettings = "tnum"
        time.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        pill.addView(time, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        pill.addView(glyph, LinearLayout.LayoutParams(dp(18f).toInt(), dp(18f).toInt()).apply { marginStart = dp(6f).toInt() })
        pill.setOnClickListener {
            // onSeek confirms (or rejects) with its own haptic; a fading pill is already let go.
            if (seekable && frame.tag != HIDING) onSeek()
        }
        frame.addView(pill, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(48f).toInt(), Gravity.CENTER_VERTICAL or Gravity.END).apply {
            marginEnd = dp(16f).toInt()
        })
    }

    fun setLabel(v: String) {
        label = v
        updateDescription()
    }

    fun setColors(lineColor: Int, pillBg: Int, pillFg: Int) {
        this.lineColor = lineColor
        shape.fillColor = ColorStateList.valueOf(pillBg)
        (pill.background as? RippleDrawable)?.setColor(ColorStateList.valueOf((pillFg and 0x00FFFFFF) or 0x33000000))
        time.setTextColor(pillFg)
        glyph.setColor(pillFg)
        invalidateLine()
    }

    /** Puts the hairline (and the pill's center) at [y] (list coordinates; the list fills the host at 0, 0). */
    fun placeAt(y: Int) {
        focusY = y
        frame.translationY = (y - heightPx / 2).toFloat()
        invalidateLine()
    }

    /** The line under the baseline: its start, and whether seeking is allowed (no glyph, no press when not). */
    fun bind(startMs: Long, canSeek: Boolean) {
        timeText = LyricsController.formatTimestamp(startMs)
        time.text = timeText
        seekable = canSeek
        glyph.isVisible = canSeek
        pill.isClickable = canSeek
        pill.isFocusable = canSeek
        updateDescription()
        invalidateLine()
    }

    /** Hidden from view (no longer live): a fade in flight jumps to its end. */
    fun settle() {
        if (frame.tag == HIDING) hideNow() else if (frame.isVisible) { frame.animate().cancel(); frame.alpha = 1f; invalidateLine() }
    }

    fun setVisible(show: Boolean, instant: Boolean) {
        val visible = frame.isVisible && frame.tag != HIDING
        if (show == visible) return
        frame.animate().cancel()
        if (instant) {
            frame.tag = null
            frame.alpha = 1f
            frame.isVisible = show
            invalidateLine()
            return
        }
        val redraw = { _: android.animation.ValueAnimator -> invalidateLine() }
        if (show) {
            frame.tag = null
            frame.visibility = View.VISIBLE
            frame.alpha = 0f
            frame.animate().alpha(1f).setDuration(FADE_MS).setUpdateListener(redraw).start()
        } else {
            frame.tag = HIDING
            frame.animate().alpha(0f).setDuration(FADE_MS).setUpdateListener(redraw).withEndAction {
                frame.visibility = View.GONE
                frame.tag = null
                invalidateLine()
            }.start()
        }
    }

    fun hideNow() {
        frame.animate().cancel()
        frame.visibility = View.GONE
        frame.tag = null
        frame.alpha = 1f
        invalidateLine()
    }

    private fun updateDescription() {
        pill.contentDescription = when { timeText.isEmpty() -> label; seekable -> "$label $timeText"; else -> timeText }
    }

    /** A small play triangle, optically centered. */
    private class PlayGlyph(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val triangle = Path()

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun setColor(c: Int) {
            paint.color = c
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val h = height * 0.62f
            val w = h * 0.88f
            val left = width / 2f - w / 2f + w * 0.08f
            val cy = height / 2f
            triangle.reset()
            triangle.moveTo(left, cy - h / 2f)
            triangle.lineTo(left + w, cy)
            triangle.lineTo(left, cy + h / 2f)
            triangle.close()
            canvas.drawPath(triangle, paint)
        }
    }

    companion object {
        /**
         * The hairline's x span: from just past the text's end (or the start inset when there is no
         * text) to just before the pill, in reading order; null when shorter than [minLength].
         */
        fun segment(textEnd: Float?, pillEdge: Float, width: Float, inset: Float, gap: Float, minLength: Float, rtl: Boolean): Pair<Float, Float>? {
            val (from, to) = if (rtl) {
                (pillEdge + gap) to ((textEnd?.minus(gap)) ?: (width - inset))
            } else {
                ((textEnd?.plus(gap)) ?: inset) to (pillEdge - gap)
            }
            return if (to - from >= minLength) from to to else null
        }

        /** The far edge (reading order) of a row's drawn text in list x, as the row is shown (scaled, moved). */
        fun textEnd(row: LyricRowView?): Float? {
            if (row == null) return null
            val boxes = row.textBoxes().ifEmpty { return null }
            val edge = if (row.layoutDirection == View.LAYOUT_DIRECTION_RTL) boxes.minOf { it.left } else boxes.maxOf { it.right }
            return row.left + row.translationX + row.pivotX + (edge - row.pivotX) * row.scaleX
        }

        /** The adapter position of the list row under [focusY] (see [LyricsController.indexAtFocus]); -1 with none. */
        fun indexUnder(list: RecyclerView, focusY: Int): Int {
            val n = list.childCount
            val positions = IntArray(n)
            val tops = IntArray(n)
            val bottoms = IntArray(n)
            for (i in 0 until n) {
                val child = list.getChildAt(i)
                positions[i] = list.getChildAdapterPosition(child)
                tops[i] = child.top
                bottoms[i] = child.bottom
            }
            return LyricsController.indexAtFocus(positions, tops, bottoms, focusY)
        }

        private val HIDING = Any()
        private const val HEIGHT_DP = 48f
        private const val FADE_MS = 150L
        /** The prop's own default, until Asuka sets the localized label. */
        private const val DEFAULT_LABEL = "Play from here"
    }
}

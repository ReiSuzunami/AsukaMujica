package mygo_core.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.TextView
import androidx.core.content.withStyledAttributes
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView

/** The lyrics view's empty message (no lyrics): centered, and a tap is [onTap]. Starts hidden. */
internal fun lyricsEmptyLabel(context: Context, dp: (Float) -> Float, onTap: () -> Unit) = TextView(context).apply {
    gravity = Gravity.CENTER
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
    setPadding(dp(24f).toInt(), 0, dp(24f).toInt(), 0)
    visibility = View.GONE
    isClickable = true
    setOnClickListener { onTap() }
}

/** A measure spec taking all the height offered, or fallbackPx when unbounded. */
internal fun fillHeightSpec(spec: Int, fallbackPx: Int): Int = View.MeasureSpec.makeMeasureSpec(
    if (View.MeasureSpec.getMode(spec) != View.MeasureSpec.UNSPECIFIED) View.MeasureSpec.getSize(spec) else fallbackPx,
    View.MeasureSpec.EXACTLY,
)

/** The lyrics list's fixed setup: its rows, no item animations, no overscroll and fading vertical edges. */
internal fun setUpLyricsList(list: RecyclerView, layoutManager: RecyclerView.LayoutManager, adapter: RecyclerView.Adapter<*>) {
    list.layoutManager = layoutManager
    list.adapter = adapter
    list.itemAnimator = null
    // No list padding: with clipToPadding the rows fade out fully at the
    // viewport's edges (padding outside the fade showed raw glyphs).
    list.setPadding(0, 0, 0, 0)
    list.isVerticalFadingEdgeEnabled = true
    list.overScrollMode = View.OVER_SCROLL_NEVER
}

internal class LyricRowHolder(val row: LyricRowView) : RecyclerView.ViewHolder(row) {
    /** TalkBack's "share this line" action on this row, if it has one, and its label. */
    var shareAction: Int? = null
    var shareActionLabel = ""
}

/** [LyricsRootView]'s rows: one [LyricRowView] per line, brought up to the current state on bind and re-attach. */
internal class LyricsAdapter(
    private val controller: LyricsController,
    private val dp: (Float) -> Float,
    private val onRowTap: (Int, Boolean) -> Unit,
    private val onLineTap: (Int) -> Unit,
    private val onLongPress: (Int, Boolean) -> Boolean,
    private val applyRowState: (LyricRowHolder) -> Unit,
) : RecyclerView.Adapter<LyricRowHolder>() {
    /** TalkBack's per-row action label that starts picking lines to share. */
    var shareLabel = ""

    override fun getItemCount(): Int = controller.lines.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LyricRowHolder {
        val row = LyricRowView(parent.context)
        row.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        // A ripple masked to a rounded rect: the blur is not clipped by an outline.
        parent.context.withStyledAttributes(attrs = intArrayOf(android.R.attr.colorControlHighlight)) {
            val highlight = getColorStateList(0) ?: ColorStateList.valueOf(0x1F000000)
            val mask = GradientDrawable().apply {
                setColor(0xFFFFFFFF.toInt())
                cornerRadius = dp(LyricsController.ROW_RIPPLE_CORNER_DP)
            }
            row.background = RippleDrawable(highlight, null, mask)
        }
        val holder = LyricRowHolder(row)
        row.onBlankTap = { tr -> holder.bindingAdapterPosition.let { if (it != RecyclerView.NO_POSITION) onRowTap(it, tr) } }
        row.onLongPress = { tr -> holder.bindingAdapterPosition.let { it != RecyclerView.NO_POSITION && onLongPress(it, tr) } }
        row.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onLineTap(pos)
        }
        return holder
    }

    override fun onBindViewHolder(holder: LyricRowHolder, position: Int) {
        val line = controller.lines[position]
        holder.row.setStyle(controller.style, controller.geometry.textBoost(holder.row.resources.configuration.fontScale))
        holder.row.bind(line.text, line.translation, credit = controller.isCredit(position), style = controller.style)
        applyRowState(holder)
    }

    /** TalkBack's "share this line" on a row with text, only while it can start picking (offer). */
    fun syncShareAction(holder: LyricRowHolder, offer: Boolean) {
        val pos = holder.bindingAdapterPosition
        val text = controller.lines.getOrNull(pos)?.text.orEmpty()
        val want = offer && shareLabel.isNotEmpty() && LyricsSelection.selectable(text)
        if (want == (holder.shareAction != null) && (!want || holder.shareActionLabel == shareLabel)) return
        holder.shareAction?.let { ViewCompat.removeAccessibilityAction(holder.row, it) }
        holder.shareActionLabel = shareLabel
        holder.shareAction = if (!offer || shareLabel.isEmpty() || !LyricsSelection.selectable(text)) null else {
            ViewCompat.addAccessibilityAction(holder.row, shareLabel) { _, _ ->
                holder.bindingAdapterPosition.let { it != RecyclerView.NO_POSITION && onLongPress(it, false) }
            }
        }
    }

    // A cached row comes back without a rebind: bring it up to the current state.
    override fun onViewAttachedToWindow(holder: LyricRowHolder) {
        holder.row.setStyle(controller.style, controller.geometry.textBoost(holder.row.resources.configuration.fontScale))
        applyRowState(holder)
    }

    // A pooled row holds no animation and no blur surface (API 31+) while it waits.
    override fun onViewRecycled(holder: LyricRowHolder) {
        holder.row.cancelAnimations()
        holder.row.setBlurPx(0f)
    }
}

/**
 * A tap on the list's own empty space (the leading / trailing insets,
 * an interlude lane, below the last row): [onTapEmpty], as a tap on a row is. Rows
 * handle their own blank margins; drags, flings and long presses never
 * count, nor does a tap that only stops a scroll under way.
 */
internal class LyricsEmptySpaceTapListener(
    context: Context,
    private val list: RecyclerView,
    private val chip: LyricsBackChip,
    private val hasLines: () -> Boolean,
    private val onTapEmpty: () -> Unit,
) : RecyclerView.OnItemTouchListener {
    // Decided once at ACTION_DOWN: a gesture that starts on a row (or the chip, or while a fling is
    // settling) never counts as an empty-space tap, even if it drifts off the row within touchSlop
    // before ACTION_UP — the row's own click handling owns that gesture.
    private var downOnEmptySpace = false
    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (!downOnEmptySpace || !hasLines()) return false
            if (hitsAnyChild(e.x, e.y) || hitsChip(e)) return false
            onTapEmpty()
            return true
        }
    })

    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            downOnEmptySpace = rv.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                !hitsAnyChild(e.x, e.y) && !hitsChip(e)
        } else if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            downOnEmptySpace = false // a multi-finger touch is never an empty-space tap
        }
        detector.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            downOnEmptySpace = false
        }
        return false
    }

    override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) = Unit

    override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) = Unit

    /**
     * Whether (x, y) in list coordinates lands on a visible row as touch dispatch sees it:
     * scaled (Apple's receding rows) and translated, unlike findChildViewUnder, so the strip
     * a receded (scaled-down, offset) row vacates counts as empty space rather than a dead zone.
     */
    private fun hitsAnyChild(x: Float, y: Float): Boolean {
        for (i in list.childCount - 1 downTo 0) {
            val child = list.getChildAt(i) ?: continue
            if (child.isVisible && LyricsController.hitTransformedBounds(
                    x, y,
                    child.left.toFloat(), child.top.toFloat(), child.right.toFloat(), child.bottom.toFloat(),
                    child.translationX, child.translationY, child.scaleX, child.scaleY, child.pivotX, child.pivotY,
                )
            ) return true
        }
        return false
    }

    private fun hitsChip(e: MotionEvent): Boolean {
        val chip: View = chip.view
        if (!chip.isVisible || this.chip.isHiding) return false
        // The list fills the root view at (0, 0): its coordinates are the chip's parent's.
        val x = e.x + list.left
        val y = e.y + list.top
        return LyricsController.hitTransformedBounds(
            x, y,
            chip.left.toFloat(), chip.top.toFloat(), chip.right.toFloat(), chip.bottom.toFloat(),
            chip.translationX, chip.translationY, chip.scaleX, chip.scaleY, chip.pivotX, chip.pivotY,
        )
    }
}

/**
 * Each row's visual state for the active line: weight tier, color, depth-of-field
 * blur, opacity, scale and resting offset (eased Spotify- or Apple-style), and
 * Apple's cascade wave down the upcoming rows.
 */
internal class LyricsRowPainter(private val controller: LyricsController, private val dp: (Float) -> Float) {
    fun apply(
        holder: LyricRowHolder, shownActive: Int, activeColor: Int, inactiveColor: Int,
        followPaused: Boolean, baseline: Int, reduceMotion: Boolean, animate: Boolean, selection: LyricsSelection,
    ) {
        val pos = holder.bindingAdapterPosition
        if (pos == RecyclerView.NO_POSITION) return
        val active = shownActive.coerceAtLeast(-1)
        val apple = controller.style == LyricsController.Style.APPLE
        val line = selection.isPicked(pos, translation = false)
        val translation = selection.isPicked(pos, translation = true)
        val picked = line || translation
        holder.row.isSelected = picked
        holder.row.setPicking(selection.active)
        val ease = if (apple) APPLE_EASE else SPOTIFY_EASE
        val animMs = LyricsController.rowAnimMs(controller.style)
        val span = LyricRowWash.Span(line, translation, above = selection.joinsNext(pos - 1), below = selection.joinsNext(pos))
        holder.row.setPicked(span, animate, animMs, ease)
        holder.row.setWeightTier(controller.emphasisTier(pos, selection.weightActive(shownActive).coerceAtLeast(-1)))
        if (selection.active) {
            // Picking lines: every row flat, sharp and in the weight it had; the picked texts framed, the others receding by opacity.
            holder.row.setColors(activeColor)
            holder.row.setBlurPx(0f)
            holder.row.applyVisualState(
                alpha = 1f, scale = 1f, restingYPx = 0f, animate = animate, snapAlpha = false, durationMs = animMs, interpolator = ease,
                line = if (line) 1f else LyricsSelection.UNPICKED_ALPHA, translation = if (translation) 1f else LyricsSelection.UNPICKED_ALPHA,
            )
            return
        }
        val isActive = pos == active && !controller.isUnsynced
        // Browsing: the row under the seek baseline is lit (full contrast), its size untouched.
        val lit = followPaused && pos == baseline
        val credit = controller.isCredit(pos)
        val row = holder.row
        row.setColors(if (isActive || lit || controller.isUnsynced) activeColor else inactiveColor)
        row.setBlurPx(
            dp(
                LyricsController.blurRadiusDp(
                    controller.style, controller.blurDistance(pos, active), isActive, followPaused, controller.isUnsynced, reduceMotion,
                ),
            ),
        )
        // The line becoming active is at full contrast from its first frame (never
        // fading up through the receding tiers); its scale and offset ease in.
        row.applyVisualState(
            alpha = if (lit) 1f else controller.rowAlpha(pos, active),
            scale = controller.rowScale(pos, active),
            restingYPx = dp(controller.restingOffsetDp(pos, active)),
            animate = animate,
            snapAlpha = isActive || lit,
            durationMs = animMs,
            interpolator = ease,
        )
    }

    /** Apple: the rows below the new active line ripple down one after another (visible rows only). */
    fun startCascade(list: RecyclerView, active: Int) {
        val amplitude = dp(LyricsController.APPLE_CASCADE_AMPLITUDE_DP)
        for (i in 0 until list.childCount) {
            val holder = list.getChildViewHolder(list.getChildAt(i)) as? LyricRowHolder ?: continue
            val dist = holder.bindingAdapterPosition - active
            if (holder.bindingAdapterPosition == RecyclerView.NO_POSITION || dist <= 0 || dist > LyricsController.APPLE_CASCADE_MAX_ROWS) continue
            holder.row.triggerCascadeWave(LyricsController.cascadeDelayMs(dist), amplitude)
        }
    }

    private companion object {
        /** Spotify: a quick decelerating ease for row scale / opacity. */
        val SPOTIFY_EASE = PathInterpolator(0.2f, 0f, 0f, 1f)
        /** Apple: a softer, longer settle for scale, opacity and the resting offset. */
        val APPLE_EASE = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    }
}

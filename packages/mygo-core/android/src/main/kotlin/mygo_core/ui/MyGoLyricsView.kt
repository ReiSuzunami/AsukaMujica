package mygo_core.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.max
import mygo_core.MyGoLyricsView
import mygo_core.MyGoLyricsViewEvents

/**
 * Synced lyrics in a RecyclerView: the active line focused 24% down the
 * viewport (smoothly; instantly under reduce motion), Black and full size
 * (never glowing), the rest receding by distance tier in size, weight and
 * opacity at a constant row pitch: Spotify compact and crisp, Apple heroic
 * with (API 31+) blur and a transient cascade wave down the upcoming rows on
 * each advance.
 * Tapping lyric text seeks with an optimistic highlight; tapping any blank
 * space is [MyGoLyricsViewEvents.tapEmpty]. A "back to current" chip shows
 * while the user browses (every row sharp then), and breathing dots in
 * interludes.
 * Fills the height Asuka gives it (grow: 1).
 */
@SuppressLint("ViewConstructor")
class LyricsRootView(context: Context, private val events: MyGoLyricsViewEvents) : FrameLayout(context) {
    private val controller = LyricsController()
    private val metrics: DisplayMetrics = resources.displayMetrics
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, metrics)

    private var positionMs = 0L
    private var positionAt = 0L
    private var playing = false
    private var canSeek = true
    private var reduceMotion = false
    private var trackKey = ""
    private var activeColorProp = ""
    private var inactiveColorProp = ""
    private var chipBgProp = ""
    private var chipFgProp = ""
    private var activeColor = 0
    private var inactiveColor = 0

    private var shownActive = Int.MIN_VALUE
    private var followPaused = false
    private var interlude = false

    private val layoutManager = LinearLayoutManager(context)
    private val adapter = LyricsAdapter(
        controller, ::dp,
        onBlankTap = { events.tapEmpty() },
        onLineTap = { onLineTap(it) },
        applyRowState = { applyRowState(it, animate = false) },
    )
    private val list = RecyclerView(context)
    private val chip = LyricsBackChip(context, ::dp)
    private val empty = TextView(context)
    private val quietOverlay = LyricsQuietOverlay(context, ::dp, listOf(list, empty)) { events.tapHotComment() }
    private val rowPainter = LyricsRowPainter(controller, ::dp)
    private val dots = LyricsInterludeDots(this, list, layoutManager, ::dp, { shownActive }, { interlude })

    private var windowVisible = true
    /** Timers, animators and smooth scrolls run only while this is true (an ancestor may hide it). */
    private val live: Boolean get() = isAttachedToWindow && windowVisible && isShown

    private val tick = Runnable { refreshActive() }
    private val resumeFollow = Runnable { resumeFollowing() }
    private val focus = LyricsFocusScroll(this, list, layoutManager, controller, ::dp, { live }, { followPaused }, { shownActive })

    init {
        list.layoutManager = layoutManager
        list.adapter = adapter
        list.itemAnimator = null
        // No list padding: with clipToPadding the rows fade out fully at the
        // viewport's edges (padding outside the fade showed raw glyphs).
        list.setPadding(0, 0, 0, 0)
        list.isVerticalFadingEdgeEnabled = true
        list.setFadingEdgeLength(dp(LyricsController.FADING_EDGE_DP).toInt())
        list.overScrollMode = OVER_SCROLL_NEVER
        list.addItemDecoration(dots.edgeSpace)
        list.addItemDecoration(dots.lane)
        list.addOnItemTouchListener(
            LyricsEmptySpaceTapListener(context, list, chip, { controller.lines.isNotEmpty() }, { events.tapEmpty() }),
        )
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) onUserScroll()
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (followPaused && dy != 0) scheduleResume()
            }
        })
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // The interlude's breathing dots: their own leaf view over the list, under the chip.
        addView(dots.view, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))

        chip.view.setOnClickListener {
            HapticBridge.trigger(chip.view, "confirm")
            resumeFollowing()
        }
        addView(chip.view, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48f).toInt(), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(16f).toInt()
        })

        empty.gravity = Gravity.CENTER
        empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        empty.setPadding(dp(24f).toInt(), 0, dp(24f).toInt(), 0)
        empty.visibility = GONE
        empty.isClickable = true
        empty.setOnClickListener { events.tapEmpty() }
        addView(empty, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(
            quietOverlay.view,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
                leftMargin = dp(24f).toInt()
                rightMargin = dp(24f).toInt()
            },
        )

        refreshColors()
        updateEmpty()
    }

    // ---- props ----------------------------------------------------------------------------------

    fun setLinesJson(v: String) {
        val oldCount = adapter.itemCount
        if (!controller.setLinesJson(v)) return
        cancelWaves()
        adapter.notifyItemRangeRemoved(0, oldCount)
        adapter.notifyItemRangeInserted(0, controller.lines.size)
        shownActive = Int.MIN_VALUE
        followPaused = false
        removeCallbacks(resumeFollow)
        setChipVisible(false)
        quietOverlay.rebuildSpans(controller.lines, controller.isUnsynced)
        updateEmpty()
        refreshActive(forceInstant = true)
    }

    fun setDurationMs(v: Long) {
        if (quietOverlay.setDurationMs(v, controller.lines, controller.isUnsynced)) refreshActive()
    }

    fun setHotCommentsJson(v: String) {
        if (quietOverlay.setHotCommentsJson(v)) refreshActive()
    }

    fun setShowHotComments(v: Boolean) {
        if (quietOverlay.setEnabled(v)) refreshActive()
    }

    fun setHotCommentLabel(v: String) = quietOverlay.setLabel(v)

    fun setPositionMs(v: Long) {
        positionMs = max(0L, v)
        positionAt = SystemClock.uptimeMillis()
        refreshActive()
    }

    fun setPlaying(v: Boolean) {
        if (playing == v) return
        positionMs = estimatedPosition()
        positionAt = SystemClock.uptimeMillis()
        playing = v
        refreshActive()
        updateBreathing()
    }

    fun setCanSeek(v: Boolean) {
        canSeek = v
    }

    fun setStyle(v: String) {
        val style = LyricsController.normalizeStyle(v)
        if (controller.style == style) return
        controller.style = style
        cancelWaves()
        // Visible rows take the new metrics now (bind / attach bring the rest up to date).
        for (i in 0 until list.childCount) (list.getChildAt(i) as? LyricRowView)?.setStyle(style)
        applyRowStates(animate = false)
        // Row heights changed: re-center the active line once the list has laid them out.
        focus.onStyleChanged()
    }

    fun setReduceMotion(v: Boolean) {
        if (reduceMotion == v) return
        reduceMotion = v
        if (v) cancelWaves()
        updateBreathing()
        applyRowStates(animate = false)
        list.invalidate()
    }

    fun setTrackKey(v: String) {
        if (trackKey == v) return
        trackKey = v
        cancelWaves()
        controller.clearLock()
        followPaused = false
        removeCallbacks(resumeFollow)
        setChipVisible(false)
        shownActive = Int.MIN_VALUE
        refreshActive(forceInstant = true)
    }

    fun setColors(active: String? = null, inactive: String? = null, chipBg: String? = null, chipFg: String? = null) {
        active?.let { activeColorProp = it }
        inactive?.let { inactiveColorProp = it }
        chipBg?.let { chipBgProp = it }
        chipFg?.let { chipFgProp = it }
        refreshColors()
    }

    fun setBackToCurrentLabel(v: String) {
        chip.setLabel(v)
    }

    fun setEmptyLabel(v: String) {
        empty.text = v
        updateEmpty()
    }

    private fun refreshColors() {
        val ctx = ThemePalette.themedFor(this)
        activeColor = ColorHex.parse(activeColorProp) ?: ThemePalette.color(ctx, ThemePalette.Role.ON_SURFACE)
        inactiveColor = ColorHex.parse(inactiveColorProp) ?: activeColor
        val chipBg = ColorHex.parse(chipBgProp) ?: ThemePalette.color(ctx, ThemePalette.Role.SECONDARY_CONTAINER)
        val chipFg = ColorHex.parse(chipFgProp) ?: ThemePalette.color(ctx, ThemePalette.Role.ON_SECONDARY_CONTAINER)
        chip.setColors(bg = chipBg, fg = chipFg)
        quietOverlay.setColors(activeColor, chipBg, chipFg)
        empty.setTextColor(ColorHex.parse(inactiveColorProp) ?: ThemePalette.color(ctx, ThemePalette.Role.ON_SURFACE_VARIANT))
        dots.setColor(activeColor)
        applyRowStates(animate = false)
        list.invalidate()
    }

    private fun updateEmpty() {
        val none = controller.lines.isEmpty()
        empty.isVisible = none && empty.text.isNotEmpty()
        list.isInvisible = none
    }

    // ---- the active line -------------------------------------------------------------------------------

    private fun estimatedPosition(): Long {
        if (!playing) return positionMs
        val elapsed = (SystemClock.uptimeMillis() - positionAt).coerceIn(0L, 3000L)
        return positionMs + elapsed
    }

    private fun refreshActive(forceInstant: Boolean = false) {
        removeCallbacks(tick)
        val pos = estimatedPosition()
        val oldActive = shownActive
        val active = controller.effectiveActive(pos, SystemClock.uptimeMillis())
        val nowInterlude = controller.isInterlude(pos)
        val activeChanged = active != shownActive
        // The dot lane moves with the interlude and its anchor row; the layout
        // takes it before any scroll is measured (rows above it never move).
        val laneChanged = nowInterlude != interlude || (nowInterlude && activeChanged)
        val first = shownActive == Int.MIN_VALUE
        shownActive = active
        if (nowInterlude != interlude) {
            interlude = nowInterlude
            updateBreathing()
        }
        if (laneChanged) {
            list.invalidateItemDecorations()
            list.invalidate()
            dots.sync()
        }
        if (activeChanged) {
            val animate = live && !reduceMotion && !first && !forceInstant
            // Every running wave is retired where it is, so each row eases (or snaps)
            // from its actual position and no stale wave outlives the change.
            for (i in 0 until list.childCount) {
                (list.getChildViewHolder(list.getChildAt(i)) as? LyricRowHolder)?.row?.foldWaveIntoResting()
            }
            applyRowStates(animate = animate)
            // Apple's cascade only on a normal forward advance (not a tap-seek, a jump or a step back).
            if (controller.style == LyricsController.Style.APPLE && animate && !followPaused && !reduceMotion && live &&
                controller.lockIndex < 0 && oldActive >= 0 && active > oldActive && active - oldActive <= 2
            ) {
                startCascade(active)
            }
            if (!followPaused) focus.scrollToActive(smooth = animate, afterLayout = laneChanged)
        }
        quietOverlay.sync(pos, followPaused, instant = reduceMotion || !live || forceInstant)
        if (!live) return
        val delay = when {
            controller.lockIndex >= 0 -> 120L
            !playing -> return
            else -> listOfNotNull(controller.nextBoundary(pos), quietOverlay.nextBoundary(pos, followPaused))
                .filter { it > pos }.minOrNull()?.let { (it - pos).coerceIn(16L, 3000L) } ?: return
        }
        postDelayed(tick, delay)
    }

    private fun applyRowStates(animate: Boolean) {
        for (i in 0 until list.childCount) {
            val holder = list.getChildViewHolder(list.getChildAt(i)) as? LyricRowHolder ?: continue
            applyRowState(holder, animate)
        }
    }

    private fun applyRowState(holder: LyricRowHolder, animate: Boolean) =
        rowPainter.apply(holder, shownActive, activeColor, inactiveColor, followPaused, reduceMotion, animate)

    /** Apple: the rows below the new active line ripple down one after another (visible rows only). */
    private fun startCascade(active: Int) = rowPainter.startCascade(list, active)

    private fun cancelWaves() {
        for (i in 0 until list.childCount) (list.getChildAt(i) as? LyricRowView)?.cancelWave()
    }

    /** Browsing shows every row sharp (blur cleared at once); following restores the depth of field. */
    private fun setFollowPaused(v: Boolean) {
        if (followPaused == v) return
        followPaused = v
        applyRowStates(animate = false)
        quietOverlay.sync(estimatedPosition(), followPaused, instant = reduceMotion || !live)
    }

    // ---- browsing ------------------------------------------------------------------------------------

    private fun onUserScroll() {
        // Unsynced lyrics have nothing to follow: browsing them is free.
        if (controller.lines.isEmpty() || controller.isUnsynced) return
        cancelWaves()
        setFollowPaused(true)
        setChipVisible(true)
        scheduleResume()
    }

    private fun scheduleResume() {
        removeCallbacks(resumeFollow)
        if (live) postDelayed(resumeFollow, 4000L)
    }

    private fun resumeFollowing() {
        removeCallbacks(resumeFollow)
        val was = followPaused
        setFollowPaused(false)
        setChipVisible(false)
        if (was) focus.scrollToActive(smooth = !reduceMotion)
    }

    private fun setChipVisible(show: Boolean) {
        chip.setVisible(show, instant = reduceMotion || !live)
    }

    private fun onLineTap(index: Int) {
        val line = controller.lines.getOrNull(index) ?: return
        if (controller.isUnsynced) {
            events.tapEmpty()
            return
        }
        if (!canSeek) {
            HapticBridge.trigger(this, "reject")
            events.seekRejected()
            return
        }
        controller.lockTo(index, SystemClock.uptimeMillis())
        HapticBridge.trigger(this, "confirm")
        events.seekTo(line.startMs)
        removeCallbacks(resumeFollow)
        setFollowPaused(false)
        setChipVisible(false)
        refreshActive()
    }

    // ---- interlude dots ------------------------------------------------------------------------------

    private fun updateBreathing() {
        dots.update(interlude && playing && !reduceMotion && live)
    }

    // ---- lifecycle & layout ---------------------------------------------------------------------------

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Asuka adds native views WRAP_CONTENT: take all the height offered (grow: 1).
        val heightSpec = if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(heightMeasureSpec), MeasureSpec.EXACTLY)
        } else {
            MeasureSpec.makeMeasureSpec(dp(360f).toInt(), MeasureSpec.EXACTLY)
        }
        super.onMeasure(widthMeasureSpec, heightSpec)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h == oldh) return
        list.setFadingEdgeLength(LyricsController.fadingEdgePx(dp(LyricsController.FADING_EDGE_DP).toInt(), h))
        // The edge space follows the height (the focus moves with it), then the active row is re-centered.
        list.invalidateItemDecorations()
        focus.onHeightChanged()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshColors()
        syncRunning()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        removeCallbacks(resumeFollow)
        focus.cancelFocusing()
        dots.stop()
        followPaused = false
        // Rows settle at their targets (no half-faded row comes back), the chip is simply gone.
        cancelWaves()
        applyRowStates(animate = false)
        chip.hideNow()
        quietOverlay.hideNow()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowVisible = visibility == VISIBLE
        syncRunning()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncRunning()
    }

    /** Starts or stops every timer and animation to match [live] (window and ancestors' visibility). */
    private fun syncRunning() {
        updateBreathing()
        if (live) {
            // A line crossed while a centering was owed lands at once, not scrolled from the stale line.
            refreshActive(forceInstant = focus.isPending())
            // A centering asked for (or cut short) while hidden, unless refreshActive just did one.
            focus.onVisible()
            if (followPaused) scheduleResume()
            return
        }
        removeCallbacks(tick)
        removeCallbacks(resumeFollow)
        focus.cancelFocusing()
        cancelWaves()
        applyRowStates(animate = false)
        // The chip jumps to where its animation was headed.
        chip.settle()
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        refreshColors()
    }
}

internal class MyGoLyricsViewImpl(events: MyGoLyricsViewEvents) : MyGoLyricsView {
    private val root = LyricsRootView(events.context, events)
    override val view: View get() = root
    override fun setLinesJson(value: String) = root.setLinesJson(value)
    override fun setPositionMs(value: Long) = root.setPositionMs(value)
    override fun setPlaying(value: Boolean) = root.setPlaying(value)
    override fun setCanSeek(value: Boolean) = root.setCanSeek(value)
    override fun setReduceMotion(value: Boolean) = root.setReduceMotion(value)
    override fun setTrackKey(value: String) = root.setTrackKey(value)
    override fun setActiveColor(value: String) = root.setColors(active = value)
    override fun setInactiveColor(value: String) = root.setColors(inactive = value)
    override fun setChipBgColor(value: String) = root.setColors(chipBg = value)
    override fun setChipFgColor(value: String) = root.setColors(chipFg = value)
    override fun setBackToCurrentLabel(value: String) = root.setBackToCurrentLabel(value)
    override fun setEmptyLabel(value: String) = root.setEmptyLabel(value)
    override fun setLyricsStyle(value: String) = root.setStyle(value)
    override fun setDurationMs(value: Long) = root.setDurationMs(value)
    override fun setHotCommentsJson(value: String) = root.setHotCommentsJson(value)
    override fun setShowHotComments(value: Boolean) = root.setShowHotComments(value)
    override fun setHotCommentLabel(value: String) = root.setHotCommentLabel(value)
}

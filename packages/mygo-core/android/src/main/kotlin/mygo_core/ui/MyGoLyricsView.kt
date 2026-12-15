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
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.max
import mygo_core.MyGoLyricsViewEvents

/**
 * Synced lyrics in a RecyclerView: the active line focused 24% down (smoothly; instantly under
 * reduce motion), Black and full size, the rest receding by distance tier at a constant pitch:
 * Spotify compact and crisp, Apple heroic with (API 31+) blur and a cascade wave on each advance.
 * A pointer tap anywhere is [MyGoLyricsViewEvents.tapEmpty]; browsing lays a seek baseline across
 * the focus (its row lit, its start time, a play button) beside a "back to current" chip; dots
 * breathe in interludes; TalkBack seeks by clicking a row. Picking lines to share ([LyricsSelection])
 * stops all following. Fills the height Asuka gives it (grow: 1).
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
    /** The row under the seek baseline while browsing, else -1. */
    private var baselineIndex = -1
    /** The host's focus anchor (px; 0 = this view's own height): see [LyricsController.focusBoxHeight]. */
    private var focusAnchorPx = 0
    private var interlude = false

    private val layoutManager = LinearLayoutManager(context)
    private val selection = LyricsSelection(controller, events, layoutManager)
    private val adapter = LyricsAdapter(
        controller, ::dp,
        onRowTap = { row, translation -> if (!selection.toggle(row, translation)) events.tapEmpty() },
        onLineTap = { if (!selection.togglePair(it)) onLineTap(it) },
        onLongPress = selection::begin,
        applyRowState = { applyRowState(it, animate = false) },
    )
    private val list = RecyclerView(context)
    private val chip = LyricsBackChip(context, ::dp)
    private val empty = lyricsEmptyLabel(context, ::dp) { events.tapEmpty() }
    private val rowPainter = LyricsRowPainter(controller, ::dp)
    private val pickTransition = LyricsPickTransition(list) { applyRowStates(animate = live && !reduceMotion) }
    private val dots = LyricsInterludeDots(this, list, layoutManager, ::dp, { shownActive }, { interlude }, ::focusBox)
    private val baseline = LyricsSeekBaseline(context, ::dp, { list.invalidate() }, ::baselineTextEnd) { if (baselineIndex >= 0) onLineTap(baselineIndex) }

    private var windowVisible = true
    /** Timers, animators and smooth scrolls run only while this is true (an ancestor may hide it). */
    private val live: Boolean get() = isAttachedToWindow && windowVisible && isShown

    private val tick = Runnable { refreshActive() }
    private val resumeFollow = Runnable { resumeFollowing() }
    private var placeOwed = false // made while picking (a rotation): placed once where following would, then held
    private val focus = LyricsFocusScroll(this, list, layoutManager, controller, ::dp, { live }, { followPaused || (selection.active && !placeOwed) }, { shownActive }, ::focusBox)

    private fun focusBox(h: Int): Int = LyricsController.focusBoxHeight(h, focusAnchorPx)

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
        list.addItemDecoration(baseline.line)
        list.addOnItemTouchListener(
            LyricsEmptySpaceTapListener(context, list, chip, { controller.lines.isNotEmpty() && !selection.active }, { events.tapEmpty() }),
        )
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) onUserScroll()
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (followPaused && dy != 0) scheduleResume()
                if (followPaused) updateBaseline()
            }
        })
        // A relayout (an interlude lane, a resize) can move another line under the baseline.
        list.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (followPaused) updateBaseline() }
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // The interlude's breathing dots: their own leaf view over the list, under the chip.
        addView(dots.view, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))
        addView(baseline.view, LayoutParams(LayoutParams.MATCH_PARENT, baseline.heightPx, Gravity.TOP))

        chip.view.setOnClickListener {
            HapticBridge.trigger(chip.view, "confirm")
            resumeFollowing()
        }
        addView(chip.view, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48f).toInt(), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(16f).toInt()
        })

        addView(empty, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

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
        hideBaseline()
        updateEmpty()
        refreshActive(forceInstant = true)
    }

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

    fun setCanSeek(v: Boolean) { canSeek = v; bindBaseline() }

    fun setFocusAnchorDp(v: Float) {
        val px = dp(v.coerceAtLeast(0f)).toInt()
        if (px == focusAnchorPx) return
        focusAnchorPx = px
        onFocusBoxChanged()
    }

    fun setSeekHereLabel(v: String) = baseline.setLabel(v)

    fun setShareLineLabel(v: String) { adapter.shareLabel = v }

    fun setSelection(v: String) { if (selection.setIds(v)) applyRowStates(animate = live && !reduceMotion) }

    /** Picking lines to share: following, browsing and waves stop; leaving it re-centers the active line. */
    fun setSelecting(v: Boolean) {
        val animate = live && !reduceMotion
        if (animate && selection.active != v) pickTransition.begin()
        if (!selection.setActive(v)) return
        placeOwed = v && !isAttachedToWindow
        if (placeOwed) return
        removeCallbacks(resumeFollow)
        focus.cancelFocusing()
        cancelWaves()
        followPaused = false
        setChipVisible(false)
        hideBaseline()
        applyRowStates(animate = animate)
        refreshActive(forceInstant = true) // the interlude's lane and dots stand down while picking
        if (!v && interlude && animate) dots.fadeIn()
        if (!v && !controller.isUnsynced) pickTransition.recenter(focus, animate)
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
        hideBaseline()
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

    fun setBackToCurrentLabel(v: String) = chip.setLabel(v)

    fun setEmptyLabel(v: String) { empty.text = v; updateEmpty() }

    private fun refreshColors() {
        val ctx = ThemePalette.themedFor(this)
        activeColor = ColorHex.parse(activeColorProp) ?: ThemePalette.color(ctx, ThemePalette.Role.ON_SURFACE)
        inactiveColor = ColorHex.parse(inactiveColorProp) ?: activeColor
        val chipBg = ColorHex.parse(chipBgProp) ?: ThemePalette.color(ctx, ThemePalette.Role.SECONDARY_CONTAINER)
        val chipFg = ColorHex.parse(chipFgProp) ?: ThemePalette.color(ctx, ThemePalette.Role.ON_SECONDARY_CONTAINER)
        chip.setColors(bg = chipBg, fg = chipFg)
        baseline.setColors(lineColor = (inactiveColor and 0x00FFFFFF) or 0x33000000, pillBg = chipBg, pillFg = chipFg)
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
        val nowInterlude = controller.isInterlude(pos) && !selection.active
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
            if (controller.style == LyricsController.Style.APPLE && animate && !followPaused && !selection.active && !reduceMotion && live &&
                controller.lockIndex < 0 && oldActive >= 0 && active > oldActive && active - oldActive <= 2
            ) {
                rowPainter.startCascade(list, active)
            }
            if (!followPaused && (!selection.active || placeOwed)) focus.scrollToActive(smooth = animate, afterLayout = laneChanged)
        }
        if (!live) return
        val delay = when {
            controller.lockIndex >= 0 -> 120L
            !playing -> return
            else -> controller.nextBoundary(pos)?.let { (it - pos).coerceIn(16L, 3000L) } ?: return
        }
        postDelayed(tick, delay)
    }

    private fun applyRowStates(animate: Boolean) {
        for (i in 0 until list.childCount) {
            val holder = list.getChildViewHolder(list.getChildAt(i)) as? LyricRowHolder ?: continue
            applyRowState(holder, animate)
        }
    }

    private fun applyRowState(holder: LyricRowHolder, animate: Boolean) {
        rowPainter.apply(holder, shownActive, activeColor, inactiveColor, followPaused, baselineIndex, reduceMotion, animate, selection)
        adapter.syncShareAction(holder, offer = !selection.active)
    }

    private fun cancelWaves() {
        for (i in 0 until list.childCount) (list.getChildAt(i) as? LyricRowView)?.cancelWave()
    }

    /** Browsing shows every row sharp (blur cleared at once); following restores the depth of field. */
    private fun setFollowPaused(v: Boolean) {
        if (followPaused == v) return
        followPaused = v
        applyRowStates(animate = false)
    }

    // ---- browsing ------------------------------------------------------------------------------------

    private fun onUserScroll() {
        // Unsynced lyrics have nothing to follow: browsing them is free.
        if (controller.lines.isEmpty() || controller.isUnsynced || selection.active) return
        cancelWaves()
        events.browse()
        setFollowPaused(true)
        setChipVisible(true)
        baseline.placeAt(LyricsController.focusOffset(focusBox(list.height)))
        updateBaseline()
        baseline.setVisible(true, instant = reduceMotion || !live)
        scheduleResume()
    }

    /** The row now under the baseline: lit, and its start shown beside the play button. */
    private fun updateBaseline() {
        val index = LyricsSeekBaseline.indexUnder(list, LyricsController.focusOffset(focusBox(list.height)))
        if (index == baselineIndex) return
        baselineIndex = index
        applyRowStates(animate = false)
        bindBaseline()
    }

    private fun baselineTextEnd(): Float? = LyricsSeekBaseline.textEnd(layoutManager.findViewByPosition(baselineIndex) as? LyricRowView)

    private fun bindBaseline() {
        val line = controller.lines.getOrNull(baselineIndex) ?: return
        baseline.bind(line.startMs, canSeek)
    }

    private fun hideBaseline() {
        baseline.setVisible(false, instant = reduceMotion || !live)
        if (baselineIndex < 0) return
        baselineIndex = -1
        applyRowStates(animate = false)
    }

    /** A resize or new anchor ([h]: this view's height; the list lays out later): edge space and baseline follow, the focus re-centers only if its box moved. */
    private fun onFocusBoxChanged(h: Int = height, oldh: Int = -1) {
        list.invalidateItemDecorations()
        if (oldh < 0 || focusBox(h) != focusBox(oldh)) focus.onHeightChanged()
        baseline.placeAt(LyricsController.focusOffset(focusBox(h)))
    }

    private fun scheduleResume() {
        removeCallbacks(resumeFollow)
        if (live && !selection.active) postDelayed(resumeFollow, 4000L)
    }

    private fun resumeFollowing() {
        removeCallbacks(resumeFollow)
        val was = followPaused
        setFollowPaused(false)
        setChipVisible(false)
        hideBaseline()
        if (was) focus.scrollToActive(smooth = !reduceMotion)
    }

    private fun setChipVisible(show: Boolean) = chip.setVisible(show, instant = reduceMotion || !live)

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
        hideBaseline()
        refreshActive()
    }

    // ---- interlude dots ------------------------------------------------------------------------------

    private fun updateBreathing() {
        dots.update(interlude && playing && !reduceMotion && live)
    }

    // ---- lifecycle & layout ---------------------------------------------------------------------------

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Asuka adds native views WRAP_CONTENT: take all the height offered (grow: 1).
        super.onMeasure(widthMeasureSpec, fillHeightSpec(heightMeasureSpec, dp(360f).toInt()))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h == oldh) return
        list.setFadingEdgeLength(LyricsController.fadingEdgePx(dp(LyricsController.FADING_EDGE_DP).toInt(), h))
        // The edge space follows the height (the focus moves with it unless anchored), then the active row is re-centered.
        onFocusBoxChanged(h, oldh)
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
        baseline.hideNow()
        baselineIndex = -1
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
            placeOwed = false
            if (followPaused) scheduleResume()
            return
        }
        removeCallbacks(tick)
        removeCallbacks(resumeFollow)
        focus.cancelFocusing()
        cancelWaves()
        applyRowStates(animate = false)
        // The chip and the baseline jump to where their animations were headed.
        chip.settle()
        baseline.settle()
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        refreshColors()
    }
}

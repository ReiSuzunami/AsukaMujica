package mygo_core.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Bundle
import android.os.SystemClock
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.graphics.withSave
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import mygo_core.MyGoWavySeekbar
import mygo_core.MyGoWavySeekbarEvents

/**
 * The Material 3 Expressive wavy seekbar in [SeekbarSpec]'s proportions: a
 * 48dp touch target with the track centered in it, a 4.5dp track (8dp while dragging) whose played part waves (36dp
 * wavelength, 2.5dp peak) while playing, a 3.5×16dp pill thumb (4×24dp).
 * Frames run only while attached, the window visible, every ancestor shown
 * and something moves.
 */
@SuppressLint("ViewConstructor")
class WavySeekbarView(context: Context, private val events: MyGoWavySeekbarEvents) : View(context) {
    private val engine = WavySeekbarEngine()
    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density
    private val smoke = SeekbarSmokeRenderer(::dp)
    private var smokeMode = false

    private var canSeek = true
    private var activeColorProp = ""
    private var inactiveColorProp = ""
    private var thumbColorProp = ""
    private var activeColor = 0
    private var inactiveColor = 0
    private var thumbColor = 0

    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val inactivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val wavePath = Path()
    private val thumbRect = RectF()

    private var framePosted = false
    private var lastFrameNanos = 0L
    private var windowVisible = true
    /** Frames run only while this is true (an ancestor may hide the bar). */
    private val live: Boolean get() = isAttachedToWindow && windowVisible && isShown
    /** Redraws once a committed preview's hold ends (when nothing else redraws then). */
    private val pendingExpiry = Runnable { invalidateAndSchedule() }
    /** A still, playing track: redraws as the thumb creeps half a pixel, with no frame loop. */
    private val passiveTick = Runnable { onPassiveTick() }
    private var lastHapticFraction = -1f
    private var lastPreviewMs = Long.MIN_VALUE

    private val frameCallback = Choreographer.FrameCallback { t -> onFrame(t) }

    init {
        isFocusable = true
        refreshColors()
    }

    // ---- props --------------------------------------------------------------------------

    fun setPositionMs(v: Long) {
        engine.setPosition(v, now())
        invalidateAndSchedule()
    }

    fun setDurationMs(v: Long) {
        if (engine.setDuration(v)) events.seekCancel()
        invalidateAndSchedule()
    }

    fun setPlaying(v: Boolean) {
        engine.setPlaying(v, now())
        syncAudioTap()
        invalidateAndSchedule()
    }

    fun setCanSeek(v: Boolean) {
        if (canSeek == v) return
        canSeek = v
        if (!v && engine.dragging) {
            engine.cancelDrag()
            events.seekCancel()
        }
        invalidateAndSchedule()
    }

    fun setReduceMotion(v: Boolean) {
        engine.setReduceMotion(v)
        syncAudioTap()
        invalidateAndSchedule()
    }

    fun setSeekbarStyle(v: String) {
        val next = SmokeSeekbarMath.normalizeStyle(v) == SmokeSeekbarMath.STYLE_SMOKE
        if (smokeMode == next) return
        smokeMode = next
        syncAudioTap()
        invalidateAndSchedule()
    }

    private fun syncAudioTap() {
        smoke.setObservingAudio(smokeMode && live && engine.playing && !engine.reduceMotion)
    }

    fun setTrackKey(v: String) {
        val wasDragging = engine.setTrackKey(v)
        if (engine.pendingTargetMs == null) removeCallbacks(pendingExpiry)
        lastHapticFraction = -1f
        if (wasDragging) events.seekCancel()
        invalidateAndSchedule()
    }

    fun setColors(active: String? = null, inactive: String? = null, thumb: String? = null) {
        active?.let { activeColorProp = it }
        inactive?.let { inactiveColorProp = it }
        thumb?.let { thumbColorProp = it }
        refreshColors()
        invalidate()
    }

    private fun refreshColors() {
        val ctx = ThemePalette.themedFor(this)
        activeColor = ColorHex.parse(activeColorProp) ?: ThemePalette.color(ctx, ThemePalette.Role.PRIMARY)
        inactiveColor = ColorHex.parse(inactiveColorProp) ?: ThemePalette.color(ctx, ThemePalette.Role.SECONDARY_CONTAINER)
        thumbColor = ColorHex.parse(thumbColorProp) ?: activeColor
    }

    private fun now(): Long = SystemClock.uptimeMillis()

    // ---- frames ---------------------------------------------------------------------------

    private fun invalidateAndSchedule() {
        invalidate()
        scheduleFrames()
        // A held preview's expiry needs a redraw of its own (frames may have stopped by then).
        removeCallbacks(pendingExpiry)
        val remaining = engine.pendingRemainingMs(now()) ?: return
        if (live) postDelayed(pendingExpiry, remaining)
    }

    /**
     * The frame loop while something animates ([WavySeekbarEngine.needsContinuousFrames]);
     * otherwise, while playing, only [passiveTick]s timed to the thumb's half-pixel steps.
     */
    private fun needsContinuousFrames(): Boolean = if (smokeMode) {
        engine.needsContinuousFrames() || smoke.needsContinuousFrames(engine.playing, engine.dragging, engine.reduceMotion)
    } else {
        engine.needsContinuousFrames()
    }

    private fun scheduleFrames() {
        if (!live) return
        if (needsContinuousFrames()) {
            removeCallbacks(passiveTick)
            if (framePosted) return
            framePosted = true
            Choreographer.getInstance().postFrameCallback(frameCallback)
        } else {
            schedulePassiveTick()
        }
    }

    private fun schedulePassiveTick() {
        removeCallbacks(passiveTick)
        if (!live || !engine.needsPassiveTicks()) return
        postDelayed(passiveTick, WavySeekbarEngine.nextPassiveTickDelayMs(engine.durationMs, trackWidth))
    }

    private fun onPassiveTick() {
        invalidate()
        scheduleFrames()
    }

    private fun stopFrames() {
        if (framePosted) Choreographer.getInstance().removeFrameCallback(frameCallback)
        framePosted = false
        lastFrameNanos = 0L
        removeCallbacks(passiveTick)
    }

    private fun onFrame(frameTimeNanos: Long) {
        framePosted = false
        val due = if (lastFrameNanos == 0L) {
            true
        } else if (smokeMode) {
            SmokeSeekbarMath.frameDue(!smoke.steadySmoke(engine.playing, engine.dragging, engine.thickness), frameTimeNanos - lastFrameNanos)
        } else {
            WavySeekbarEngine.frameDue(engine.steadyWave(), frameTimeNanos - lastFrameNanos)
        }
        if (!due) {
            framePosted = true
            Choreographer.getInstance().postFrameCallback(frameCallback)
            return
        }
        val dt = if (lastFrameNanos == 0L) 16f else ((frameTimeNanos - lastFrameNanos) / 1_000_000f).coerceIn(0f, 64f)
        lastFrameNanos = frameTimeNanos
        engine.step(dt)
        if (smokeMode) smoke.step(dt, engine.playing, engine.dragging, engine.reduceMotion)
        invalidate()
        if (needsContinuousFrames()) {
            scheduleFrames()
        } else {
            lastFrameNanos = 0L
            schedulePassiveTick()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshColors()
        syncAudioTap()
        invalidateAndSchedule()
    }

    override fun onDetachedFromWindow() {
        smoke.setObservingAudio(false)
        stopFrames()
        removeCallbacks(pendingExpiry)
        if (engine.dragging) {
            engine.cancelDrag()
            events.seekCancel()
        }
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

    /** Frames and the preview's expiry run only while [live]; shown again, they pick up where things are. */
    private fun syncRunning() {
        syncAudioTap()
        if (live) {
            invalidateAndSchedule()
        } else {
            stopFrames()
            removeCallbacks(pendingExpiry)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        refreshColors()
        invalidate()
    }

    // ---- layout & drawing -------------------------------------------------------------------

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // A track fills the width it is offered (up to an AT_MOST bound; a
        // preferred 240dp when unbounded) and is 48dp tall within the spec.
        val width = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            dp(PREFERRED_WIDTH_DP).toInt()
        } else {
            MeasureSpec.getSize(widthMeasureSpec)
        }
        val height = resolveSize(dp(SeekbarSpec.HEIGHT_DP).toInt(), heightMeasureSpec)
        setMeasuredDimension(width, height)
    }

    /** The resting half cap: the track's visible ends sit flush with the content edges beside it. */
    private val inset: Float get() = dp(SeekbarSpec.INSET_DP)
    private val trackStart: Float get() = paddingLeft + inset
    private val trackWidth: Float get() = (width - paddingLeft - paddingRight - 2 * inset).coerceAtLeast(0f)
    private val isRtl: Boolean get() = layoutDirection == LAYOUT_DIRECTION_RTL

    override fun onDraw(canvas: Canvas) {
        val w = trackWidth
        if (w <= 0f) return
        val cy = height / 2f
        val t = engine.thickness
        val stroke = dp(SeekbarSpec.strokeDp(t))
        activePaint.strokeWidth = stroke
        inactivePaint.strokeWidth = stroke
        activePaint.color = activeColor
        inactivePaint.color = inactiveColor
        thumbPaint.color = thumbColor

        val midX = width / 2f
        canvas.withSave {
            if (isRtl) canvas.scale(-1f, 1f, midX, cy)
            val start = trackStart
            val end = start + w
            val thumbX = start + w * engine.fractionAt(now())
            val showThumb = canSeek && engine.durationMs > 0
            if (smokeMode) {
                smoke.draw(
                    canvas, start, end, cy, thumbX, stroke, t,
                    activeColor, inactiveColor, inactivePaint, showThumb, engine.reduceMotion,
                )
                return@withSave
            }
            val halfCap = stroke / 2f
            // Gaps around the thumb (Material 3 Expressive), none without a thumb.
            val gap = dp(SeekbarSpec.gapFromCenterDp(t, showThumb))

            // Played part: a wave tapering into the flat ends, round-capped.
            val activeEnd = thumbX - gap - halfCap
            if (activeEnd > start + halfCap * 0.01f) {
                val from = start + halfCap
                val amp = dp(SeekbarSpec.AMPLITUDE_DP) * engine.amplitude *
                    WavySeekbarEngine.waveScaleForLength(activeEnd - from, dp(SeekbarSpec.WAVE_MIN_LENGTH_DP))
                if (activeEnd <= from) {
                    canvas.drawPoint(from, cy, activePaint)
                } else if (amp <= 0.05f) {
                    canvas.drawLine(from, cy, activeEnd, cy, activePaint)
                } else {
                    val wavelength = dp(SeekbarSpec.WAVELENGTH_DP)
                    val taper = wavelength / 2f
                    wavePath.reset()
                    var x = from
                    val stepPx = max(1f, dp(2f))
                    var first = true
                    while (true) {
                        val edge = min(x - from, activeEnd - x).coerceAtLeast(0f)
                        val k = min(1f, edge / taper)
                        val y = cy + amp * k * sin(2.0 * PI * ((x - start) / wavelength - engine.phase)).toFloat()
                        if (first) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
                        first = false
                        if (x >= activeEnd) break
                        x = min(activeEnd, x + stepPx)
                    }
                    canvas.drawPath(wavePath, activePaint)
                }
            }
            // Remaining part: flat.
            val inactiveStart = thumbX + gap + halfCap
            val inactiveEnd = end - halfCap
            if (inactiveEnd >= inactiveStart) canvas.drawLine(inactiveStart, cy, inactiveEnd, cy, inactivePaint)

            if (showThumb) {
                val tw = dp(SeekbarSpec.thumbWidthDp(t))
                val th = dp(SeekbarSpec.thumbHeightDp(t))
                thumbRect.set(thumbX - tw / 2, cy - th / 2, thumbX + tw / 2, cy + th / 2)
                canvas.drawRoundRect(thumbRect, tw / 2, tw / 2, thumbPaint)
            }
        }
    }

    // ---- touch -----------------------------------------------------------------------------------

    private fun msAt(x: Float): Long =
        engine.msForFraction(WavySeekbarEngine.fractionFromX(x, trackStart, trackWidth, isRtl))

    @SuppressLint("ClickableViewAccessibility") // performClick() is called on every commit
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!canSeek || engine.durationMs <= 0) {
                    HapticBridge.trigger(this, "reject")
                    events.seekRejected()
                    return false
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                val ms = msAt(event.x)
                engine.startDrag(ms)
                lastHapticFraction = fractionOf(ms)
                lastPreviewMs = ms
                events.seekStart()
                events.seekPreview(ms)
                invalidateAndSchedule()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!engine.dragging) return false
                val ms = msAt(event.x)
                engine.updateDrag(ms)
                val f = fractionOf(ms)
                if (abs(f - lastHapticFraction) >= 0.02f) {
                    lastHapticFraction = f
                    HapticBridge.trigger(this, "frequentTick")
                }
                if (abs(ms - lastPreviewMs) >= 250L) {
                    lastPreviewMs = ms
                    events.seekPreview(ms)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!engine.dragging) return false
                engine.updateDrag(msAt(event.x))
                val target = engine.commitDrag(now())
                if (target != lastPreviewMs) events.seekPreview(target)
                events.seekCommit(target)
                HapticBridge.trigger(this, "confirm")
                performClick()
                invalidateAndSchedule()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (!engine.dragging) return false
                engine.cancelDrag()
                events.seekCancel()
                invalidateAndSchedule()
                return true
            }
        }
        return false
    }

    override fun performClick(): Boolean = super.performClick()

    private fun fractionOf(ms: Long): Float =
        if (engine.durationMs <= 0) 0f else (ms.toDouble() / engine.durationMs).toFloat()

    // ---- accessibility (a SeekBar for TalkBack) ------------------------------------------------------

    override fun getAccessibilityClassName(): CharSequence = "android.widget.SeekBar"

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val compat = AccessibilityNodeInfoCompat.wrap(info)
        val duration = engine.durationMs.toFloat()
        compat.stateDescription = "${formatTime(engine.positionAt(now()))} / ${formatTime(engine.durationMs)}"
        compat.rangeInfo = AccessibilityNodeInfoCompat.RangeInfoCompat(
            AccessibilityNodeInfoCompat.RangeInfoCompat.RANGE_TYPE_INT,
            0f,
            duration,
            engine.positionAt(now()).toFloat().coerceIn(0f, max(0f, duration)),
        )
        if (canSeek && engine.durationMs > 0) {
            compat.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SCROLL_FORWARD)
            compat.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SCROLL_BACKWARD)
            compat.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SET_PROGRESS)
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val target: Long = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> engine.positionAt(now()) + 10_000L
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> engine.positionAt(now()) - 10_000L
            android.R.id.accessibilityActionSetProgress -> {
                val v = arguments?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE) ?: return false
                v.toLong()
            }
            else -> return super.performAccessibilityAction(action, arguments)
        }
        if (!canSeek || engine.durationMs <= 0) {
            HapticBridge.trigger(this, "reject")
            events.seekRejected()
            return false
        }
        val ms = engine.commitDirect(target, now())
        events.seekStart()
        events.seekPreview(ms)
        events.seekCommit(ms)
        invalidateAndSchedule()
        return true
    }
}

private const val PREFERRED_WIDTH_DP = 240f

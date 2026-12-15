package mygo_core.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.LinearInterpolator
import androidx.annotation.RequiresApi
import kotlin.math.abs
import kotlin.math.max

/**
 * One lyric row: the main text (per [LyricsController.Style]: Spotify 28sp,
 * Apple 31sp; a credit header line 14sp Medium, compact) and an optional
 * translation (Regular, 22sp / 25sp). Line breaks and height always come from the
 * tier-0 (Black) layout and the lighter tiers (SemiBold / Medium / Regular)
 * reuse them, so switching weight never reflows or changes height. It scales (never above 1) about its text's
 * leading edge and may blur on API 31+ (never a glow). Its alpha, scale and
 * translationY (a resting offset plus a cascade wave) are animated here, by
 * its own two animators only. A pointer tap anywhere on it (text or margin)
 * goes to [onBlankTap] with no press: seeking is the baseline's job; a long
 * press to [onLongPress] (picking lines to share). A
 * non-pointer click (TalkBack, keyboard) still clicks (seeks to the line).
 */
@SuppressLint("ViewConstructor")
class LyricRowView(context: Context) : View(context) {
    private val metrics: DisplayMetrics get() = resources.displayMetrics
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, metrics)
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, metrics)

    /** One paint per emphasis tier (900 / 600 / 500 / 400; all 500 for a credit line). */
    private val tierPaints = Array(LyricsController.MAX_TIER + 1) { TextPaint(Paint.ANTI_ALIAS_FLAG) }
    private val translationPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT }

    private var text = ""
    private var translation = ""
    private var weightTier = LyricsController.MAX_TIER
    private var credit = false
    private var style = LyricsController.Style.SPOTIFY
    /** [0] (the widest, Black weight) sets the line breaks and height; [1..3] reuse its breaks, built on demand. */
    private val tierLayouts = arrayOfNulls<StaticLayout>(LyricsController.MAX_TIER + 1)
    private var forcedText: CharSequence = ""
    private var translationLayout: StaticLayout? = null
    private var builtWidth = -1

    private val padH get() = dp(24f)
    /** Above and below the row's texts, and between them; roomier while picking, for a wash around each. */
    private val padV get() = dp(if (picking) LyricsSelection.MARGIN_DP + LyricsSelection.PAD_DP else LyricsController.verticalPaddingDp(style, credit))
    private val gap get() = dp(if (picking) 2 * LyricsSelection.PAD_DP else LyricsController.translationGapDp(style))
    private var blurPx = 0f

    /** translationY = restingY + waveY, each owned by one animator. */
    private var restingY = 0f
    private var waveY = 0f
    private var stateAnimator: ValueAnimator? = null
    private var waveAnimator: ValueAnimator? = null

    /** A pointer tap anywhere on the row (whether on its translation): no ripple, no click. */
    var onBlankTap: ((translation: Boolean) -> Unit)? = null
    /** A pointer long press (held still): true when it was taken (a haptic, and the tap is dropped). */
    var onLongPress: ((translation: Boolean) -> Boolean)? = null
    private val longPress = Runnable {
        if (tracking && onLongPress?.invoke(downOnTranslation) == true) {
            tracking = false
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }
    /** The line / its translation picked to share: a soft rounded wash behind them in the text's color, one with a picked neighbor row's. */
    private var picking = false
    private var picked = false
    private var pickedTranslation = false
    private var joinsAbove = false
    private var joinsBelow = false
    private val pickPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    /** Screen coordinates: a row moving under a still finger (a cascade wave) is not a drag. */
    private var downRawX = 0f
    private var downRawY = 0f
    private var tracking = false
    private var downOnTranslation = false
    /** Where the line's part of the row ends and its translation's begins (the row's end without one). */
    private val splitY: Float
        get() = if (translationLayout == null) height.toFloat() else padV + (tierLayouts[0]?.height ?: 0) + gap / 2f

    init {
        updateTextSizes()
    }

    private fun updateTextSizes() {
        val main = sp(LyricsController.textSizeSp(style, credit))
        // Credit lines are metadata in one Medium weight (every tier: no weight jump).
        for ((tier, paint) in tierPaints.withIndex()) {
            paint.textSize = main
            paint.typeface = weight(LyricsController.fontWeight(tier, credit))
        }
        translationPaint.textSize = sp(LyricsController.translationSizeSp(style))
    }

    fun bind(text: String, translation: String, credit: Boolean = false, style: LyricsController.Style = this.style) {
        setStyle(style)
        if (text == this.text && translation == this.translation && credit == this.credit) return
        this.text = text
        this.translation = translation
        if (credit != this.credit) {
            this.credit = credit
            updateTextSizes()
        }
        builtWidth = -1
        contentDescription = if (translation.isBlank()) text else "$text\n$translation"
        requestLayout()
        invalidate()
    }

    /** The style's text size, line spacing, padding and translation gap (a relayout when it changes). */
    fun setStyle(v: LyricsController.Style) {
        if (style == v) return
        style = v
        updateTextSizes()
        builtWidth = -1
        requestLayout()
        invalidate()
    }

    /**
     * Alpha, scale and the resting offset, eased together by one animator (or
     * set at once). snapAlpha puts alpha at its target from the first frame
     * (the line becoming active is never faded up through the receding tiers).
     */
    fun applyVisualState(
        alpha: Float,
        scale: Float,
        restingYPx: Float,
        animate: Boolean,
        snapAlpha: Boolean,
        durationMs: Long,
        interpolator: TimeInterpolator,
    ) {
        stateAnimator?.cancel()
        stateAnimator = null
        if (snapAlpha) this.alpha = alpha
        if (!animate || (this.alpha == alpha && scaleX == scale && scaleY == scale && restingY == restingYPx)) {
            this.alpha = alpha
            scaleX = scale
            scaleY = scale
            restingY = restingYPx
            updateTranslation()
            return
        }
        val a0 = this.alpha
        val s0 = scaleX
        val y0 = restingY
        stateAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            this.interpolator = interpolator
            addUpdateListener {
                val f = it.animatedValue as Float
                this@LyricRowView.alpha = a0 + (alpha - a0) * f
                val s = s0 + (scale - s0) * f
                scaleX = s
                scaleY = s
                restingY = y0 + (restingYPx - y0) * f
                updateTranslation()
            }
            start()
        }
    }

    /** Apple's cascade: an elastic dip after delayMs, back to exactly 0 (see [LyricsController.cascadeOffsetDp]). */
    fun triggerCascadeWave(delayMs: Long, amplitudePx: Float) {
        cancelWave()
        if (amplitudePx <= 0f) return
        val total = delayMs + LyricsController.APPLE_CASCADE_DURATION_MS
        val anim = ValueAnimator.ofFloat(0f, total.toFloat())
        anim.duration = total
        anim.interpolator = LinearInterpolator()
        anim.addUpdateListener {
            waveY = LyricsController.cascadeOffsetDp((it.animatedValue as Float).toLong(), delayMs, amplitudePx)
            updateTranslation()
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                // A replaced or folded wave leaves waveY to whoever stopped it.
                if (waveAnimator !== animation) return
                waveAnimator = null
                waveY = 0f
                updateTranslation()
            }
        })
        waveAnimator = anim
        anim.start()
    }

    fun cancelWave() {
        val anim = waveAnimator
        waveAnimator = null
        anim?.cancel()
        if (waveY != 0f) {
            waveY = 0f
            updateTranslation()
        }
    }

    /**
     * Retires the wave where it is: its current offset becomes part of the
     * resting offset (translationY unchanged, no jump), so the next
     * [applyVisualState] eases (or snaps) from where the row actually is.
     */
    fun foldWaveIntoResting() {
        val anim = waveAnimator
        waveAnimator = null
        anim?.cancel()
        if (waveY != 0f) {
            restingY += waveY
            waveY = 0f
            updateTranslation()
        }
    }

    /** Stops both animators where they are (the state is reapplied on rebind / reattach) and drops the wave. */
    fun cancelAnimations() {
        stateAnimator?.cancel()
        stateAnimator = null
        cancelWave()
    }

    private fun updateTranslation() {
        translationY = restingY + waveY
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPress)
        cancelAnimations()
        super.onDetachedFromWindow()
    }

    /** The emphasis tier's weight (0..3), drawn on tier 0's line breaks: never a reflow. */
    fun setWeightTier(tier: Int) {
        val t = tier.coerceIn(0, LyricsController.MAX_TIER)
        if (weightTier == t) return
        weightTier = t
        invalidate()
    }

    /** Picking lines to share: the row makes room for the washes (a relayout when it changes). */
    fun setPicking(v: Boolean) {
        if (picking == v) return
        picking = v
        requestLayout()
        invalidate()
    }

    fun setPicked(line: Boolean, translation: Boolean, joinsAbove: Boolean, joinsBelow: Boolean) {
        if (picked == line && pickedTranslation == translation && this.joinsAbove == joinsAbove && this.joinsBelow == joinsBelow) return
        this.joinsAbove = joinsAbove
        this.joinsBelow = joinsBelow
        picked = line
        pickedTranslation = translation
        invalidate()
    }

    fun setColors(main: Int) {
        if (tierPaints[0].color == main) return
        for (paint in tierPaints) paint.color = main
        translationPaint.color = main
        // A squeezed tier layout holds its own TextPaint copy: rebuild it in the new color.
        for (t in 1..LyricsController.MAX_TIER) tierLayouts[t] = null
        invalidate()
    }

    /** API 31+ depth-of-field blur (px; 0 clears it at once). A no-op before Android 12. */
    fun setBlurPx(px: Float) {
        if (Build.VERSION.SDK_INT < 31 || px == blurPx) return
        blurPx = px
        applyBlur(px)
    }

    @RequiresApi(31)
    private fun applyBlur(px: Float) {
        setRenderEffect(if (px <= 0f) null else RenderEffect.createBlurEffect(px, px, Shader.TileMode.CLAMP))
    }

    private fun updatePivot() {
        pivotX = LyricsController.pivotX(width, padH, layoutDirection == LAYOUT_DIRECTION_RTL)
        pivotY = height / 2f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updatePivot()
    }

    override fun onRtlPropertiesChanged(layoutDirection: Int) {
        super.onRtlPropertiesChanged(layoutDirection)
        updatePivot()
    }

    /**
     * Wrapped lines sit [LyricsLeading]'s height apart, measured as StaticLayout steps
     * (descent − ascent, no font leading). A CJK line takes the primary font's metrics
     * only, so its fallback never stretches it and mixed lyrics keep one rhythm; other
     * scripts keep fallback spacing, so tall Thai / Vietnamese stacks are never cut.
     */
    private fun layoutOf(s: CharSequence, paint: TextPaint, width: Int): StaticLayout {
        paint.getFontMetricsInt(fmi)
        val cjk = LyricsLeading.hasCjk(s)
        val extra = LyricsLeading.extraPx(paint.textSize, dp(1f), (fmi.descent - fmi.ascent).toFloat(), cjk)
        val b = StaticLayout.Builder.obtain(s, 0, s.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(extra, 1f)
        // The builder defaults this to false: set it either way, so only CJK opts out.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) b.setUseLineSpacingFromFallbacks(!cjk)
        return b.build()
    }

    private val fmi = Paint.FontMetricsInt()

    private fun build(width: Int) {
        if (width == builtWidth) return
        builtWidth = width
        val w = max(1, width)
        val b = layoutOf(text, tierPaints[0], w)
        tierLayouts[0] = b
        // The Black line breaks, made explicit, for the (narrower) lighter tiers.
        val forced = StringBuilder(text)
        for (i in b.lineCount - 2 downTo 0) {
            val end = b.getLineEnd(i)
            if (end in 1 until forced.length && forced[end - 1] != '\n') forced.insert(end, '\n')
        }
        forcedText = forced
        for (t in 1..LyricsController.MAX_TIER) tierLayouts[t] = null
        translationLayout = if (translation.isBlank()) null else layoutOf(translation, translationPaint, w)
    }

    /** The main text at a tier's weight, on tier 0's line breaks (built lazily, null before the first measure). */
    private fun layoutForTier(tier: Int): StaticLayout? {
        val base = tierLayouts[0] ?: return null
        // Credit lines are one Medium weight in every tier: always the base layout.
        if (credit || tier <= 0) return base
        tierLayouts[tier]?.let { return it }
        val forced = forcedText
        val w = max(1, builtWidth)
        val paint = tierPaints[tier]
        // A lighter weight can measure a hair wider than Black: squeeze it (never wrap again).
        var sx = LyricsController.fitScaleX(widestSegmentPx(forced, paint), w.toFloat())
        var built = layoutOf(forced, scaled(paint, sx), w)
        if (built.lineCount > base.lineCount && sx > 0.5f) {
            sx = (sx * 0.96f).coerceAtLeast(0.5f)
            built = layoutOf(forced, scaled(paint, sx), w)
        }
        return built.also { tierLayouts[tier] = it }
    }

    private fun scaled(paint: TextPaint, sx: Float): TextPaint =
        if (sx < 1f) TextPaint(paint).apply { textScaleX = sx } else paint

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        build((width - 2 * padH).toInt())
        var h = 2 * padV + (tierLayouts[0]?.height ?: 0)
        translationLayout?.let { h += gap + it.height }
        setMeasuredDimension(width, h.toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val main = layoutForTier(weightTier) ?: return
        // With one of the two picked the row is at full alpha: the other recedes by itself.
        val one = picked != pickedTranslation && translationLayout != null
        val mainH = tierLayouts[0]?.height ?: main.height
        val translationTop = padV + mainH + gap
        if (picked || pickedTranslation) {
            val pad = dp(LyricsSelection.PAD_DP)
            val endsAtTranslation = pickedTranslation && translationLayout != null
            drawWash(
                canvas, (if (picked) padV else translationTop) - pad,
                (if (endsAtTranslation) translationTop + (translationLayout?.height ?: 0) else padV + mainH) + pad,
            )
        }
        drawPart(canvas, main, padV, dim = one && !picked)
        translationLayout?.let {
            drawPart(canvas, it, translationTop, dim = one && picked)
        }
    }

    /** The wash from top to bottom; where it runs on into a neighbor row it reaches the row's edge, uncurved. */
    private fun drawWash(canvas: Canvas, top: Float, bottom: Float) {
        pickPaint.color = (tierPaints[0].color and 0x00FFFFFF) or 0x1F000000
        val r = dp(LyricsController.ROW_RIPPLE_CORNER_DP)
        canvas.save()
        canvas.clipRect(0, 0, width, height)
        canvas.drawRoundRect(padH / 2f, if (joinsAbove) -r else top, width - padH / 2f, if (joinsBelow) height + r else bottom, r, r, pickPaint)
        canvas.restore()
    }

    private fun drawPart(canvas: Canvas, part: Layout, y: Float, dim: Boolean) {
        val saved = canvas.save()
        if (dim) canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), (LyricsSelection.UNPICKED_ALPHA * 255).toInt())
        canvas.translate(padH, y)
        part.draw(canvas)
        canvas.restoreToCount(saved)
    }

    override fun hasOverlappingRendering(): Boolean = false

    /** The drawn text lines' bounds (main text as drawn now, then the translation), in local px. */
    fun textBoxes(): List<LyricsController.TextBox> {
        val main = layoutForTier(weightTier) ?: return emptyList()
        val out = ArrayList<LyricsController.TextBox>(main.lineCount + (translationLayout?.lineCount ?: 0))
        fun add(layout: Layout, yOff: Float) {
            for (i in 0 until layout.lineCount) {
                val l = padH + layout.getLineLeft(i)
                val r = padH + layout.getLineRight(i)
                if (r <= l) continue // a blank line draws nothing to tap
                // nor does a whitespace-only one: no seek target where no glyph is drawn
                if (layout.text.subSequence(layout.getLineStart(i), layout.getLineVisibleEnd(i)).isBlank()) continue
                out += LyricsController.TextBox(l, yOff + layout.getLineTop(i), r, yOff + layout.getLineBottom(i))
            }
        }
        add(main, padV)
        translationLayout?.let { add(it, padV + (tierLayouts[0]?.height ?: main.height) + gap) }
        return out
    }

    /**
     * Pointer taps: anywhere on the row, no press at all, just [onBlankTap].
     * Moving past the touch slop (a drag, a horizontal swipe) or a second
     * finger drops it, and a parent that takes the gesture cancels it.
     * Non-pointer clicks (TalkBack, keyboard) go through performClick untouched.
     */
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                downOnTranslation = event.y >= splitY
                tracking = true
                removeCallbacks(longPress)
                if (onLongPress != null) postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> {
                if (tracking && (abs(event.rawX - downRawX) > touchSlop || abs(event.rawY - downRawY) > touchSlop)) {
                    tracking = false
                    removeCallbacks(longPress)
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                if (tracking) onBlankTap?.invoke(downOnTranslation)
                tracking = false
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                tracking = false
                removeCallbacks(longPress)
            }
        }
        return true
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        updateTextSizes()
        builtWidth = -1
        requestLayout()
    }

    private companion object {
        val MEDIUM_LEGACY: Typeface by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        val BLACK_LEGACY: Typeface by lazy { Typeface.create("sans-serif-black", Typeface.NORMAL) }

        /** The system sans at a weight: exact on API 28+, Black / Bold / Medium / Regular families before. */
        fun weight(w: Int): Typeface = when {
            Build.VERSION.SDK_INT >= 28 -> Typeface.create(Typeface.DEFAULT, w, false)
            w >= 900 -> BLACK_LEGACY
            w >= 600 -> Typeface.DEFAULT_BOLD
            w >= 500 -> MEDIUM_LEGACY
            else -> Typeface.DEFAULT
        }
    }
}

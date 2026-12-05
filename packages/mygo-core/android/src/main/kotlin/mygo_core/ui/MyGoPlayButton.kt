package mygo_core.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import mygo_core.MyGoPlayButton
import mygo_core.MyGoPlayButtonEvents

/** The play button's corner targets (dp): a circle while paused, a squircle while playing, squeezed while pressed. */
object PlayButtonMotion {
    const val SIZE_DP = 76f
    const val PAUSED_CORNER_DP = 38f
    const val PLAYING_CORNER_DP = 24f
    const val PRESSED_CORNER_DP = 16f
    const val DAMPING = 0.6f
    const val STIFFNESS = 800f
    const val ICON_CROSSFADE_MS = 110L
    const val DISABLED_ALPHA = 0.38f
    const val ICON_BASE_DP = 32f
    const val PLAY_OPTICAL_OFFSET_DP = 1.5f
    const val LOADING_STROKE_DP = 3f
    const val LOADING_INSET_DP = 4f

    fun targetCornerDp(playing: Boolean, pressed: Boolean): Float = when {
        pressed -> PRESSED_CORNER_DP
        playing -> PLAYING_CORNER_DP
        else -> PAUSED_CORNER_DP
    }

    /** How much the rendered button is scaled against its [SIZE_DP] base (1 when the bounds are unknown). */
    fun sizeScale(widthPx: Float, heightPx: Float, baseSizePx: Float): Float {
        if (widthPx <= 0f || heightPx <= 0f || baseSizePx <= 0f) return 1f
        return (minOf(widthPx, heightPx) / baseSizePx).coerceIn(0.4f, 1.5f)
    }

    /** A base-size corner (dp) scaled to the rendered bounds, never past a full circle. */
    fun effectiveCornerPx(cornerDp: Float, widthPx: Float, heightPx: Float, density: Float): Float {
        if (widthPx <= 0f || heightPx <= 0f || density <= 0f) return maxOf(0f, cornerDp * density)
        val s = sizeScale(widthPx, heightPx, SIZE_DP * density)
        val maxCorner = minOf(widthPx, heightPx) / 2f
        return (cornerDp * density * s).coerceIn(0f, maxCorner)
    }
}

/**
 * The expressive play/pause button: a 76dp-base container (scaled with its bounds) whose corners
 * spring between a circle (paused) and a rounded square (playing), squeezing while pressed; a
 * vector-morphing Canvas play/pause glyph ([PlayPauseMorph]); a shape-masked Material ripple; a
 * progress arc while loading (revealed after 150 ms, faded in and out: [LoadingReveal]; a static
 * ring under reduce motion) that still lets a tap pause.
 * A transparent container ("#00000000") draws borderless: circular ripple, springy glyph press.
 */
@SuppressLint("ViewConstructor")
class PlayButtonView(context: Context, private val events: MyGoPlayButtonEvents) : View(context) {
    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private var playing = false
    private var loading = false
    private var enabledProp = true
    private var reduceMotion = false
    private var containerColorProp = ""
    private var contentColorProp = ""
    private var containerColor = 0
    private var contentColor = 0

    private val borderless: Boolean get() = Color.alpha(containerColor) == 0

    private val shape = MaterialShapeDrawable(cornerModelPx(dp(PlayButtonMotion.PAUSED_CORNER_DP)))
    /** The ripple's bounding mask, synced with the container shape (a full circle when borderless). */
    private val rippleMask = MaterialShapeDrawable(cornerModelPx(dp(PlayButtonMotion.PAUSED_CORNER_DP))).apply {
        fillColor = ColorStateList.valueOf(Color.WHITE)
    }
    private val ripple = RippleDrawable(ColorStateList.valueOf(Color.TRANSPARENT), null, rippleMask)
    private var cornerDp = PlayButtonMotion.PAUSED_CORNER_DP
    private val cornerHolder = FloatValueHolder(PlayButtonMotion.PAUSED_CORNER_DP)
    private val spring = SpringAnimation(cornerHolder).apply {
        spring = SpringForce(PlayButtonMotion.PAUSED_CORNER_DP)
            .setDampingRatio(PlayButtonMotion.DAMPING)
            .setStiffness(PlayButtonMotion.STIFFNESS)
        minimumVisibleChange = 0.05f
        addUpdateListener { _, value, _ -> applyCorner(value) }
    }

    /** Borderless press feedback: the glyph springs between 1 and [GLYPH_PRESSED_SCALE]. */
    private var glyphPressScale = 1f
    private val glyphScaleHolder = FloatValueHolder(1f)
    private val glyphSpring = SpringAnimation(glyphScaleHolder).apply {
        spring = SpringForce(1f).setDampingRatio(GLYPH_DAMPING).setStiffness(GLYPH_STIFFNESS)
        minimumVisibleChange = SpringAnimation.MIN_VISIBLE_CHANGE_SCALE
        addUpdateListener { _, value, _ ->
            glyphPressScale = value
            invalidate()
        }
    }

    /** 0 = play glyph, 1 = pause glyph. */
    private var iconProgress = 0f
    private var iconAnimator: ValueAnimator? = null
    private var loadingAngle = 0f
    private var loadingAnimator: ValueAnimator? = null
    private val loadingReveal = LoadingReveal()
    /** A loading spell outlasted the reveal delay: the arc starts fading in. */
    private val revealLoading = Runnable {
        updateLoadingAnimator()
        invalidate()
    }

    private val glyph = PlayPauseGlyph()
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private var windowVisible = true
    /** Animations run only while this is true (an ancestor may hide the button). */
    private val live: Boolean get() = isAttachedToWindow && windowVisible && isShown
    private val arcRect = RectF()

    init {
        isClickable = true
        isFocusable = true
        foreground = ripple
        setOnClickListener { onTap() }
        refreshColors()
    }

    private fun cornerModelPx(px: Float): ShapeAppearanceModel =
        ShapeAppearanceModel.builder().setAllCornerSizes(px).build()

    /** Maps the base-size [cornerDp] onto the current bounds so the shape scales with the button. */
    private fun updateShapeCorners() {
        val model = cornerModelPx(
            PlayButtonMotion.effectiveCornerPx(cornerDp, width.toFloat(), height.toFloat(), density),
        )
        shape.shapeAppearanceModel = model
        rippleMask.shapeAppearanceModel =
            if (borderless) cornerModelPx(minOf(width, height) / 2f) else model
    }

    // ---- props --------------------------------------------------------------------------------

    fun setPlaying(v: Boolean) {
        if (playing == v) return
        playing = v
        animateCorner()
        animateIcon()
    }

    fun setLoading(v: Boolean) {
        if (loading == v) return
        loading = v
        loadingReveal.set(v, SystemClock.uptimeMillis(), animate = live && !reduceMotion && animatorsEnabled(context))
        updateLoadingAnimator()
        invalidate()
    }

    fun setEnabledProp(v: Boolean) {
        if (enabledProp == v) return
        enabledProp = v
        alpha = if (v) 1f else PlayButtonMotion.DISABLED_ALPHA
        if (!v && isPressed) isPressed = false
        refreshColors()
    }

    fun setReduceMotion(v: Boolean) {
        if (reduceMotion == v) return
        reduceMotion = v
        if (v) {
            spring.cancel()
            applyCorner(PlayButtonMotion.targetCornerDp(playing, isPressed && enabledProp))
            iconAnimator?.cancel()
            iconProgress = if (playing) 1f else 0f
            settleGlyphScale()
        }
        updateLoadingAnimator()
        invalidate()
    }

    fun setColors(container: String? = null, content: String? = null) {
        container?.let { containerColorProp = it }
        content?.let { contentColorProp = it }
        refreshColors()
        invalidate()
    }

    fun setLabel(v: String) {
        contentDescription = v.ifEmpty { null }
    }

    private fun refreshColors() {
        val ctx = ThemePalette.themedFor(this)
        containerColor = ColorHex.parse(containerColorProp) ?: ThemePalette.color(ctx, ThemePalette.Role.PRIMARY)
        contentColor = ColorHex.parse(contentColorProp) ?: ThemePalette.color(ctx, ThemePalette.Role.ON_PRIMARY)
        shape.fillColor = ColorStateList.valueOf(containerColor)
        val rippleColor = if (enabledProp) withAlpha(contentColor, if (borderless) 0.22f else 0.16f) else Color.TRANSPARENT
        ripple.setColor(ColorStateList.valueOf(rippleColor))
        updateShapeCorners()
    }

    // ---- motion ---------------------------------------------------------------------------------

    private fun applyCorner(value: Float) {
        val clamped = value.coerceIn(0f, PlayButtonMotion.SIZE_DP / 2f)
        if (clamped == cornerDp) return
        cornerDp = clamped
        updateShapeCorners()
        invalidate()
    }

    private fun animateCorner() {
        val target = PlayButtonMotion.targetCornerDp(playing, isPressed && enabledProp)
        if (reduceMotion || !live) {
            spring.cancel()
            cornerHolder.value = target
            applyCorner(target)
            return
        }
        if (!spring.isRunning) cornerHolder.value = cornerDp
        spring.animateToFinalPosition(target)
    }

    private fun animateIcon() {
        val target = if (playing) 1f else 0f
        iconAnimator?.cancel()
        if (reduceMotion || !live) {
            iconProgress = target
            invalidate()
            return
        }
        iconAnimator = ValueAnimator.ofFloat(iconProgress, target).apply {
            duration = PlayPauseMorph.ICON_MORPH_MS
            interpolator = EMPHASIZED
            addUpdateListener {
                iconProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun animateGlyphScale() {
        val target = if (borderless && isPressed && enabledProp) GLYPH_PRESSED_SCALE else 1f
        if (reduceMotion || !live) {
            settleGlyphScale()
            return
        }
        if (!glyphSpring.isRunning) glyphScaleHolder.value = glyphPressScale
        glyphSpring.animateToFinalPosition(target)
    }

    private fun settleGlyphScale() {
        glyphSpring.cancel()
        glyphScaleHolder.value = 1f
        glyphPressScale = 1f
        invalidate()
    }

    /**
     * The arc spins only while it shows or fades (live, motion on); a pending reveal waits on
     * [revealLoading]. Hidden or under reduce motion the reveal snaps (a static ring while loading).
     */
    private fun updateLoadingAnimator() {
        removeCallbacks(revealLoading)
        val now = SystemClock.uptimeMillis()
        // Animator scale 0 snaps too: the arc never freezes at a partial fade.
        if (!live || reduceMotion || !animatorsEnabled(context)) loadingReveal.snap()
        loadingReveal.revealDelayMs(now)?.let { if (live) postDelayed(revealLoading, it) }
        val spin = !reduceMotion && live && loadingReveal.spinning(now)
        if (!spin) {
            loadingAnimator?.cancel()
            loadingAnimator = null
            return
        }
        if (loadingAnimator != null) return
        loadingAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 1100L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                loadingAngle = it.animatedValue as Float
                invalidate()
                // Faded out: the spin stops with it.
                if (!loadingReveal.spinning(SystemClock.uptimeMillis())) updateLoadingAnimator()
            }
            start()
        }
    }

    override fun setPressed(pressed: Boolean) {
        val changed = pressed != isPressed
        super.setPressed(pressed)
        if (changed) {
            animateCorner()
            animateGlyphScale()
            invalidate()
        }
    }

    private fun onTap() {
        if (!enabledProp) {
            HapticBridge.trigger(this, "reject")
            return
        }
        HapticBridge.trigger(this, if (borderless) "tick" else "confirm")
        events.press()
    }

    // ---- lifecycle ------------------------------------------------------------------------------

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshColors()
        updateLoadingAnimator()
    }

    override fun onDetachedFromWindow() {
        settleAnimations(pressed = false)
        removeCallbacks(revealLoading)
        loadingReveal.snap()
        loadingAnimator?.cancel()
        loadingAnimator = null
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

    /** Hidden (window or an ancestor): every animation jumps to its end; shown: the loading arc spins again. */
    private fun syncRunning() {
        if (!live) settleAnimations(pressed = isPressed && enabledProp)
        updateLoadingAnimator()
    }

    private fun settleAnimations(pressed: Boolean) {
        spring.cancel()
        val corner = PlayButtonMotion.targetCornerDp(playing, pressed)
        cornerHolder.value = corner
        applyCorner(corner)
        iconAnimator?.cancel()
        iconAnimator = null
        iconProgress = if (playing) 1f else 0f
        settleGlyphScale()
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        refreshColors()
        invalidate()
    }

    // ---- layout & drawing ---------------------------------------------------------------------------

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = dp(PlayButtonMotion.SIZE_DP).toInt()
        setMeasuredDimension(resolveSize(size, widthMeasureSpec), resolveSize(size, heightMeasureSpec))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateShapeCorners()
        invalidate()
    }

    override fun hasOverlappingRendering(): Boolean = true

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (!borderless) {
            shape.setBounds(0, 0, width, height)
            shape.draw(canvas)
        }

        val cx = w / 2f
        val cy = h / 2f
        val s = PlayButtonMotion.sizeScale(w, h, dp(PlayButtonMotion.SIZE_DP))
        val icon = PlayPauseMorph.iconSizePx(w, h, density, borderless)
        glyph.draw(canvas, cx, cy, iconProgress, icon, if (borderless) glyphPressScale else 1f, contentColor)

        val reveal = loadingReveal.alphaAt(SystemClock.uptimeMillis())
        if (reveal > 0f) {
            val stroke = dp(PlayButtonMotion.LOADING_STROKE_DP) * s
            val radius = minOf(w, h) / 2f - dp(PlayButtonMotion.LOADING_INSET_DP) * s
            if (radius <= 0f) return
            arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
            ringPaint.strokeWidth = stroke
            if (reduceMotion) {
                ringPaint.color = withAlpha(contentColor, 0.35f * reveal)
                canvas.drawOval(arcRect, ringPaint)
            } else {
                ringPaint.color = withAlpha(contentColor, 0.9f * reveal)
                canvas.drawArc(arcRect, loadingAngle - 90f, 100f, false, ringPaint)
            }
        }
    }

    private fun withAlpha(color: Int, a: Float): Int =
        Color.argb((Color.alpha(color) * a).toInt().coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    // ---- accessibility ------------------------------------------------------------------------------

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isEnabled = enabledProp
    }

    private companion object {
        const val GLYPH_PRESSED_SCALE = 0.88f
        const val GLYPH_DAMPING = 0.65f
        const val GLYPH_STIFFNESS = 900f
        /** Material 3 emphasized easing for the glyph morph. */
        val EMPHASIZED = PathInterpolator(0.2f, 0f, 0f, 1f)
    }
}

internal class MyGoPlayButtonImpl(events: MyGoPlayButtonEvents) : MyGoPlayButton {
    private val button = PlayButtonView(events.context, events)
    override val view: View get() = button
    override fun setPlaying(value: Boolean) = button.setPlaying(value)
    override fun setLoading(value: Boolean) = button.setLoading(value)
    override fun setEnabled(value: Boolean) = button.setEnabledProp(value)
    override fun setReduceMotion(value: Boolean) = button.setReduceMotion(value)
    override fun setContainerColor(value: String) = button.setColors(container = value)
    override fun setContentColor(value: String) = button.setColors(content = value)
    override fun setLabel(value: String) = button.setLabel(value)
}

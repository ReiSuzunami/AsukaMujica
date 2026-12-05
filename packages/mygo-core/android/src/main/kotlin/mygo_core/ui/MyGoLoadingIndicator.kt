package mygo_core.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.isVisible
import com.google.android.material.loadingindicator.LoadingIndicator
import kotlin.math.min
import mygo_core.MyGoLoadingIndicator
import mygo_core.MyGoLoadingIndicatorEvents

/** The indicator's geometry: Material's 38dp indicator in a 48dp container, scaled to sizeDp. */
object LoadingIndicatorSpec {
    const val DEFAULT_SIZE_DP = 48f
    const val INDICATOR_RATIO = 38f / 48f

    fun sizeDp(requested: Double): Float =
        if (requested.isNaN() || requested <= 0.0) DEFAULT_SIZE_DP else requested.toFloat().coerceIn(16f, 240f)
}

/**
 * The static stand-in under reduce motion (or when Material's indicator
 * can't be made): a container disc and a still ring, no animation at all.
 */
@SuppressLint("ViewConstructor")
private class StaticRingView(context: Context) : View(context) {
    var ringColor = Color.GRAY
    var containerColor = Color.TRANSPARENT
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    override fun onDraw(canvas: Canvas) {
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        if (Color.alpha(containerColor) > 0) {
            fill.color = containerColor
            canvas.drawCircle(cx, cy, size / 2f, fill)
        }
        ring.color = ringColor
        ring.strokeWidth = size * 0.08f
        val r = size * LoadingIndicatorSpec.INDICATOR_RATIO / 2f - ring.strokeWidth
        canvas.drawCircle(cx, cy, r, ring)
    }
}

/**
 * Material 3 Expressive's LoadingIndicator (MDC 1.14.0, contained or not) in
 * a fixed sizeDp square; a static ring under reduce motion.
 */
@SuppressLint("ViewConstructor")
class LoadingIndicatorRoot(context: Context) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private var sizeDp = LoadingIndicatorSpec.DEFAULT_SIZE_DP
    private var contained = true
    private var reduceMotion = false
    private var indicatorColorProp = ""
    private var containerColorProp = ""

    private val indicator: LoadingIndicator? = try {
        LoadingIndicator(context)
    } catch (e: IllegalArgumentException) {
        // A Context without a Material theme: the static ring stands in.
        Log.w("MyGoLoadingIndicator", "LoadingIndicator unavailable: ${e.javaClass.simpleName}")
        null
    }
    private val ring = StaticRingView(context)
    private var windowVisible = true
    /** Whether the morph drawable was last told to run (it is only told on a change). */
    private var drawableRunning: Boolean? = null

    init {
        indicator?.let { addView(it, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)) }
        addView(ring, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        indicator?.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        apply()
    }

    fun setSizeDp(v: Double) {
        sizeDp = LoadingIndicatorSpec.sizeDp(v)
        apply()
        requestLayout()
    }

    fun setContained(v: Boolean) {
        contained = v
        apply()
    }

    fun setReduceMotion(v: Boolean) {
        reduceMotion = v
        apply()
    }

    fun setColors(indicatorColor: String? = null, containerColor: String? = null) {
        indicatorColor?.let { indicatorColorProp = it }
        containerColor?.let { containerColorProp = it }
        apply()
    }

    fun setLabel(v: String) {
        contentDescription = v.ifEmpty { null }
    }

    private val animating: Boolean get() = indicator != null && !reduceMotion

    private fun apply() {
        val ctx = ThemePalette.themedFor(this)
        val px = (sizeDp * density).toInt()
        val indicatorColor = ColorHex.parse(indicatorColorProp) ?: ThemePalette.color(ctx, ThemePalette.Role.PRIMARY)
        val containerColor = if (!contained) {
            Color.TRANSPARENT
        } else {
            ColorHex.parse(containerColorProp) ?: ThemePalette.color(ctx, ThemePalette.Role.SC_HIGHEST)
        }
        indicator?.let {
            it.containerWidth = px
            it.containerHeight = px
            it.indicatorSize = (px * LoadingIndicatorSpec.INDICATOR_RATIO).toInt()
            it.setIndicatorColor(indicatorColor)
            it.containerColor = containerColor
            it.isVisible = animating
        }
        ring.ringColor = indicatorColor
        ring.containerColor = containerColor
        ring.isVisible = !animating
        ring.invalidate()
        syncDrawable()
    }

    /**
     * Runs the morph only while attached, the window visible, every ancestor
     * shown and motion allowed (LoadingIndicator has no detach hook of its
     * own); the drawable is told only on a change, so a prop update never
     * restarts it, and never starts it while hidden.
     */
    private fun syncDrawable() {
        val ind = indicator ?: return
        val run = animating && isAttachedToWindow && windowVisible && isShown
        if (drawableRunning == run) return
        drawableRunning = run
        ind.drawable.setVisible(run, false)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val px = (sizeDp * density).toInt()
        val w = resolveSize(px, widthMeasureSpec)
        val h = resolveSize(px, heightMeasureSpec)
        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        apply()
    }

    override fun onDetachedFromWindow() {
        drawableRunning = false
        indicator?.drawable?.setVisible(false, false)
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowVisible = visibility == VISIBLE
        syncDrawable()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncDrawable()
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        apply()
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.ProgressBar"
}

internal class MyGoLoadingIndicatorImpl(events: MyGoLoadingIndicatorEvents) : MyGoLoadingIndicator {
    private val root = LoadingIndicatorRoot(events.context)
    override val view: View get() = root
    override fun setSizeDp(value: Double) = root.setSizeDp(value)
    override fun setContained(value: Boolean) = root.setContained(value)
    override fun setReduceMotion(value: Boolean) = root.setReduceMotion(value)
    override fun setIndicatorColor(value: String) = root.setColors(indicatorColor = value)
    override fun setContainerColor(value: String) = root.setColors(containerColor = value)
    override fun setLabel(value: String) = root.setLabel(value)
}

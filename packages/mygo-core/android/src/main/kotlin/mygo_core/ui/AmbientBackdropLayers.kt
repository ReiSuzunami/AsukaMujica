package mygo_core.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import kotlin.math.max

/** The diagonal bgTop → bgBottom wash with the accent's radial breath (under the artwork). */
@SuppressLint("ViewConstructor")
internal class BackdropWashView(context: Context) : View(context) {
    private val basePaint = Paint(Paint.DITHER_FLAG)
    private val tintPaint = Paint(Paint.DITHER_FLAG)
    private var top = 0
    private var bottom = 0
    private var tint = 0
    private var tintAlpha = 0f

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun set(top: Int, bottom: Int, tint: Int, tintAlpha: Float) {
        if (top == this.top && bottom == this.bottom && tint == this.tint && tintAlpha == this.tintAlpha) return
        this.top = top
        this.bottom = bottom
        this.tint = tint
        this.tintAlpha = tintAlpha
        rebuild()
        invalidate()
    }

    private fun rebuild() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        basePaint.shader = LinearGradient(0f, 0f, w, h, top, bottom, Shader.TileMode.CLAMP)
        val opaqueTint = tint or (0xFF shl 24)
        tintPaint.shader = RadialGradient(
            w * 0.12f, h * 0.08f, max(w, h) * 0.85f,
            intArrayOf(opaqueTint, opaqueTint and 0x00FFFFFF), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP,
        )
        tintPaint.alpha = (tintAlpha * 255f).toInt().coerceIn(0, 255)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuild()
    }

    override fun onDraw(canvas: Canvas) {
        if (basePaint.shader == null) return
        canvas.drawPaint(basePaint)
        if (tintPaint.alpha > 0) canvas.drawPaint(tintPaint)
    }
}

/** The top / bottom legibility gradient toward bgBottom (over the artwork). */
@SuppressLint("ViewConstructor")
internal class BackdropVeilView(context: Context) : View(context) {
    private val topPaint = Paint(Paint.DITHER_FLAG)
    private val bottomPaint = Paint(Paint.DITHER_FLAG)
    private var color = 0

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setColor(c: Int) {
        if (c == color && topPaint.shader != null) return
        color = c
        rebuild()
        invalidate()
    }

    /** The bands' edge alphas for a (possibly animating) scrim strength: no shader is rebuilt, nothing allocated. */
    fun setStrength(scrimStrength: Float) {
        val ta = (AmbientBackdropMath.legibilityTopAlpha(scrimStrength) * 255f).toInt().coerceIn(0, 255)
        val ba = (AmbientBackdropMath.legibilityBottomAlpha(scrimStrength) * 255f).toInt().coerceIn(0, 255)
        if (ta == topPaint.alpha && ba == bottomPaint.alpha) return
        topPaint.alpha = ta
        bottomPaint.alpha = ba
        invalidate()
    }

    private fun rebuild() {
        val h = height.toFloat()
        if (h <= 0f) return
        val opaque = color or (0xFF shl 24)
        val clear = opaque and 0x00FFFFFF
        val ta = topPaint.alpha
        val ba = bottomPaint.alpha
        topPaint.shader = LinearGradient(0f, 0f, 0f, h * 0.32f, opaque, clear, Shader.TileMode.CLAMP)
        bottomPaint.shader = LinearGradient(0f, h * 0.45f, 0f, h, clear, opaque, Shader.TileMode.CLAMP)
        // Paint.setShader keeps alpha, but make the intent explicit.
        topPaint.alpha = ta
        bottomPaint.alpha = ba
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuild()
    }

    override fun onDraw(canvas: Canvas) {
        if (topPaint.shader == null) return
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h * 0.32f, topPaint)
        canvas.drawRect(0f, h * 0.45f, w, h, bottomPaint)
    }
}

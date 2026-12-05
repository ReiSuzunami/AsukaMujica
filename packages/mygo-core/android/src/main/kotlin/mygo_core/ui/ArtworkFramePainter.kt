package mygo_core.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.max

/**
 * [ArtworkFrameView]'s drawing: the cover (and, mid-crossfade, the outgoing
 * cover under it at full alpha, so a skip never dips through the fallback)
 * clipped to the rounded corners, the bottom vignette, the 1px specular
 * hairline, and the generative fallback when no cover is fully shown.
 * Shaders depend on the size, the palette and the bitmaps: rebuilt only when
 * one changed ([markDirty]), never per frame.
 */
internal class ArtworkFramePainter(context: Context) {
    val fallback = ArtworkFallbackRenderer(context)
    private val rect = RectF()
    private val inner = RectF()
    private val artMatrix = Matrix()
    private val outgoingMatrix = Matrix()
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val outgoingPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val vignettePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val hairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var dirty = true
    private var dark = false

    fun markDirty() {
        dirty = true
    }

    /** The covers changed: their shaders go now (nothing keeps a dropped bitmap alive) and are rebuilt on draw. */
    fun coversChanged() {
        artPaint.shader = null
        outgoingPaint.shader = null
        dirty = true
    }

    fun setPalette(palette: IntArray, dark: Boolean) {
        this.dark = dark
        fallback.setPalette(palette, dark)
        hairlinePaint.color = ArtworkFrameSpec.hairline(dark)
        dirty = true
    }

    private fun ensureShaders(w: Int, h: Int, cover: Bitmap?, outgoing: Bitmap?) {
        if (!dirty) return
        dirty = false
        fallback.updateShaders(w, h)
        vignettePaint.shader = LinearGradient(
            0f, h * 0.62f, 0f, h.toFloat(),
            0x00000000, if (dark) 0x29000000 else 0x1A000000, Shader.TileMode.CLAMP,
        )
        artPaint.shader = cover?.let { coverShader(it, w, h, artMatrix) }
        outgoingPaint.shader = outgoing?.let { coverShader(it, w, h, outgoingMatrix) }
    }

    /** The bitmap center-cropped over w × h. */
    private fun coverShader(bmp: Bitmap, w: Int, h: Int, m: Matrix): BitmapShader {
        val s = max(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
        m.setScale(s, s)
        m.postTranslate((w - bmp.width * s) / 2f, (h - bmp.height * s) / 2f)
        return BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(m) }
    }

    /**
     * Draws the frame: cover at coverAlpha (0..1) over outgoing (full alpha)
     * or, without one, over the fallback; r is the corner radius (px).
     */
    fun draw(
        canvas: Canvas, w: Int, h: Int, r: Float, cover: Bitmap?, outgoing: Bitmap?, coverAlpha: Float,
        monogram: String, density: Float,
    ) {
        ensureShaders(w, h, cover, outgoing)
        rect.set(0f, 0f, w.toFloat(), h.toFloat())
        val hasArt = cover != null && artPaint.shader != null
        val hasOutgoing = outgoing != null && outgoingPaint.shader != null && hasArt && coverAlpha < 1f
        if (!hasOutgoing && (!hasArt || coverAlpha < 1f)) fallback.draw(canvas, rect, w, h, r, monogram, density)
        if (hasOutgoing) {
            outgoingPaint.alpha = 255
            canvas.drawRoundRect(rect, r, r, outgoingPaint)
        }
        if (hasArt) {
            artPaint.alpha = (coverAlpha * 255f).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(rect, r, r, artPaint)
            // Both covers carry the vignette: under a crossfade it stays at full strength.
            vignettePaint.alpha = if (hasOutgoing) 255 else artPaint.alpha
            canvas.drawRoundRect(rect, r, r, vignettePaint)
        }
        // The crisp 1px specular hairline, inside the edge.
        val stroke = 1f
        hairlinePaint.strokeWidth = stroke
        inner.set(stroke / 2f, stroke / 2f, w - stroke / 2f, h - stroke / 2f)
        val ir = max(0f, r - stroke / 2f)
        canvas.drawRoundRect(inner, ir, ir, hairlinePaint)
    }
}

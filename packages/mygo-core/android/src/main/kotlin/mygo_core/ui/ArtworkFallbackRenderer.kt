package mygo_core.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextPaint
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import kotlin.math.max
import kotlin.math.min
import mygo_core.R

/**
 * [ArtworkFrameView]'s generative fallback: the seed key's triad as a base fill,
 * three soft radial blobs, vinyl micro-grooves and the monogram (or a music
 * note). The frame owns when it is drawn; this owns its paints and shaders.
 */
internal class ArtworkFallbackRenderer(private val context: Context) {
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val blobPaints = Array(3) { Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG) }
    private val groovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glyphPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val fontMetrics = Paint.FontMetrics()
    private var note: Drawable? = null
    private var colors = ArtworkFrameSpec.fallbackColors(0, false)

    /** Re-colors the fallback with [palette] (see [ArtworkFrameSpec.fallbackColors]); the blob shaders need rebuilding. */
    fun setPalette(palette: IntArray, dark: Boolean) {
        colors = palette
        basePaint.color = colors[0]
        glyphPaint.color = colors[4]
        groovePaint.color = if (dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        groovePaint.alpha = (ArtworkFrameSpec.GROOVE_ALPHA * 255f).toInt()
        note?.let { DrawableCompat.setTint(it, colors[4]) }
    }

    /** Rebuilds the blob shaders for a w × h frame. */
    fun updateShaders(w: Int, h: Int) {
        val side = min(w, h).toFloat()
        val anchors = ArtworkFrameSpec.BLOB_ANCHORS
        for (i in 0 until 3) {
            val c = colors[1 + i]
            blobPaints[i].shader = RadialGradient(
                anchors[2 * i] * w, anchors[2 * i + 1] * h, ArtworkFrameSpec.BLOB_RADIUS * side,
                intArrayOf(c, c and 0x00FFFFFF), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP,
            )
        }
    }

    private fun noteDrawable(): Drawable? {
        note?.let { return it }
        val d = ContextCompat.getDrawable(context, R.drawable.mygo_ic_music_note) ?: return null
        return DrawableCompat.wrap(d.mutate()).also {
            DrawableCompat.setTint(it, colors[4])
            note = it
        }
    }

    fun draw(canvas: Canvas, rect: RectF, w: Int, h: Int, r: Float, monogram: String, density: Float) {
        canvas.drawRoundRect(rect, r, r, basePaint)
        for (p in blobPaints) canvas.drawRoundRect(rect, r, r, p)
        val side = min(w, h).toFloat()
        val cx = w / 2f
        val cy = h / 2f
        // Vinyl micro-grooves: skip on compact <=28dp tiles where hairlines muddy small glyphs.
        if (side > 28f * density) {
            groovePaint.strokeWidth = max(1f, side * 0.004f)
            val spacing = max(2f * density, side * 0.022f)
            var radius = side * 0.18f
            while (radius <= side * 0.48f) {
                canvas.drawCircle(cx, cy, radius, groovePaint)
                radius += spacing
            }
        }
        if (monogram.isNotEmpty()) {
            glyphPaint.textSize = side * ArtworkFrameSpec.monogramScale(monogram)
            glyphPaint.getFontMetrics(fontMetrics)
            val nudge = if (ArtworkFrameSpec.isCjk(monogram.codePointAt(0))) 1f * density else 0f
            canvas.drawText(monogram, cx, cy - (fontMetrics.ascent + fontMetrics.descent) / 2f + nudge, glyphPaint)
        } else {
            val d = noteDrawable() ?: return
            val s = (side * ArtworkFrameSpec.NOTE_SCALE).toInt()
            val left = (cx - s / 2f).toInt()
            val top = (cy - s / 2f).toInt()
            d.setBounds(left, top, left + s, top + s)
            d.draw(canvas)
        }
    }
}

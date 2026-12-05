package mygo_core.ui

import android.graphics.Canvas
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Path
import kotlin.math.abs

/**
 * Pure Play <-> Pause glyph geometry: two convex quads (top/bottom halves of the play triangle)
 * that tween vertex-by-vertex into two horizontal bars, which a +90° clockwise rotation turns
 * into the vertical pause bars. `progress` 0 = play, 1 = pause; all coordinates are local,
 * unrotated and centered on (0, 0).
 */
object PlayPauseMorph {
    const val ICON_MORPH_MS = 240L
    /** ~23dp glyph inside a 48dp borderless button, matching adjacent 24dp transport icons. */
    const val BORDERLESS_ICON_RATIO = 0.48f

    private const val PLAY_LEFT = 0.78f
    private const val PLAY_RIGHT = 0.92f
    private const val PLAY_HALF_HEIGHT = 0.96f
    private const val SEAM_PX = 0.5f
    private const val SEAM_FADE_T = 0.08f
    private const val BAR_HALF_LEN = 0.43f
    private const val BAR_WIDTH = 0.28f
    private const val BAR_INNER = 0.10f
    private const val OPTICAL_RATIO = 0.055f
    private const val CORNER_RATIO = 0.28f

    /** The glyph's full size (px) for the button's bounds. */
    fun iconSizePx(widthPx: Float, heightPx: Float, density: Float, borderless: Boolean): Float {
        if (borderless) {
            val side = minOf(widthPx, heightPx)
            return if (side > 0f) side * BORDERLESS_ICON_RATIO else 24f * density
        }
        return PlayButtonMotion.ICON_BASE_DP * density *
            PlayButtonMotion.sizeScale(widthPx, heightPx, PlayButtonMotion.SIZE_DP * density)
    }

    /** Clockwise canvas rotation (degrees) applied around the glyph center. */
    fun rotationDegrees(progress: Float): Float = 90f * progress.coerceIn(0f, 1f)

    /** Optical right-nudge of the play triangle, easing to 0 at pause. */
    fun opticalOffsetPx(progress: Float, iconPx: Float): Float =
        iconPx * OPTICAL_RATIO * (1f - progress.coerceIn(0f, 1f))

    /** Corner rounding: 0 at play (no midline V-notch), rounded bar corners at pause. */
    fun cornerRadiusPx(progress: Float, iconPx: Float): Float =
        (iconPx * BAR_WIDTH * CORNER_RATIO) * progress.coerceIn(0f, 1f)

    /**
     * Writes the two halves as 4 clockwise (x, y) vertices each (8 floats) into [outTop] and
     * [outBottom]. The bottom half always mirrors the top across y = 0 (in reverse order).
     */
    fun writeHalves(progress: Float, iconPx: Float, outTop: FloatArray, outBottom: FloatArray) {
        require(outTop.size >= 8 && outBottom.size >= 8) { "need 8 floats per half" }
        val t = progress.coerceIn(0f, 1f)
        val half = iconPx / 2f
        val pl = PLAY_LEFT * half
        val pr = PLAY_RIGHT * half
        val ph = PLAY_HALF_HEIGHT * half
        val seam = if (t < SEAM_FADE_T) SEAM_PX * (1f - t / SEAM_FADE_T) else 0f
        val bl = BAR_HALF_LEN * iconPx
        val inner = BAR_INNER * iconPx
        val outer = inner + BAR_WIDTH * iconPx

        // Top half (play) -> top horizontal bar (right vertical bar after rotation).
        put(outTop, 0, t, -pl, -ph, -bl, -outer)
        put(outTop, 1, t, pr, 0f, bl, -outer)
        put(outTop, 2, t, pr, seam, bl, -inner)
        put(outTop, 3, t, -pl, seam, -bl, -inner)
        // Bottom half (play) -> bottom horizontal bar (left vertical bar after rotation).
        put(outBottom, 0, t, -pl, -seam, -bl, inner)
        put(outBottom, 1, t, pr, -seam, bl, inner)
        put(outBottom, 2, t, pr, 0f, bl, outer)
        put(outBottom, 3, t, -pl, ph, -bl, outer)
    }

    private fun put(out: FloatArray, i: Int, t: Float, x0: Float, y0: Float, x1: Float, y1: Float) {
        out[i * 2] = x0 + (x1 - x0) * t
        out[i * 2 + 1] = y0 + (y1 - y0) * t
    }
}

/** Draws the [PlayPauseMorph] glyph with a cached corner effect; allocation-free per frame. */
internal class PlayPauseGlyph {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()
    private val top = FloatArray(8)
    private val bottom = FloatArray(8)
    private var cornerEffect: CornerPathEffect? = null
    private var lastCornerR = 0f

    /** Fills the glyph centered on ([cx], [cy]), rotated by the morph and scaled by [scale]. */
    fun draw(canvas: Canvas, cx: Float, cy: Float, progress: Float, iconPx: Float, scale: Float, color: Int) {
        val p = progress.coerceIn(0f, 1f)
        // Both halves in one path: the play seam overlaps (no AA crack), the pause bars stay apart.
        PlayPauseMorph.writeHalves(p, iconPx, top, bottom)
        path.reset()
        addQuad(top)
        addQuad(bottom)
        syncCornerEffect(PlayPauseMorph.cornerRadiusPx(p, iconPx), settled = p == 0f || p == 1f)
        paint.color = color
        canvas.save()
        canvas.translate(cx + PlayPauseMorph.opticalOffsetPx(p, iconPx), cy)
        canvas.rotate(PlayPauseMorph.rotationDegrees(p))
        if (scale != 1f) canvas.scale(scale, scale)
        canvas.drawPath(path, paint)
        canvas.restore()
    }

    private fun addQuad(q: FloatArray) {
        path.moveTo(q[0], q[1])
        path.lineTo(q[2], q[3])
        path.lineTo(q[4], q[5])
        path.lineTo(q[6], q[7])
        path.close()
    }

    /** Rebuilds the cached corner effect only on a visible radius change (or exactly once settled). */
    private fun syncCornerEffect(r: Float, settled: Boolean) {
        if (r < 0.5f) {
            cornerEffect = null
            lastCornerR = 0f
            paint.pathEffect = null
            return
        }
        val stale = cornerEffect == null || abs(r - lastCornerR) > 0.15f || (settled && r != lastCornerR)
        if (!stale) return
        cornerEffect = CornerPathEffect(r)
        lastCornerR = r
        paint.pathEffect = cornerEffect
    }
}

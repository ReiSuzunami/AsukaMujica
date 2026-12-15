package mygo_core.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import mygo_core.ui.LyricsShareLayout as L

/**
 * How a lyric card's QR code draws its modules, after Instagram's codes: each data module a
 * round dot, the finders and the alignment pattern rounded-square rings around rounded-square
 * cores, all in one gradient paint. Every dot is centered in its own module, so a scanner
 * sampling module centers reads the code.
 */
internal object LyricsShareQrMarks {
    /** A data dot's diameter, and the finders' corner radii, in modules. */
    const val DOT = 0.9f
    private const val FINDER_RADIUS = 2.2f
    private const val CORE_RADIUS = 1.1f

    /** The alignment pattern's center for a version 2..6 code (25..41 modules a side), else none. */
    fun alignment(size: Int): Int? = if (size in 25..41) size - 7 else null

    /** Whether (r, c) belongs to a finder or the (single) alignment pattern: drawn as rings. */
    fun inPattern(r: Int, c: Int, size: Int): Boolean {
        if (L.inFinder(r, c, size)) return true
        val a = alignment(size) ?: return false
        return r in a - 2..a + 2 && c in a - 2..a + 2
    }

    /** Draws the code with its top-left module at (ox, oy), m pixels a module. */
    fun draw(canvas: Canvas, size: Int, modules: List<Boolean>, ox: Float, oy: Float, m: Float, ink: Paint) {
        val dots = Path()
        val r = m * DOT / 2f
        for (row in 0 until size) for (col in 0 until size) {
            if (modules[row * size + col] && !inPattern(row, col, size)) {
                dots.addCircle(ox + (col + 0.5f) * m, oy + (row + 0.5f) * m, r, Path.Direction.CW)
            }
        }
        canvas.drawPath(dots, ink)
        for ((row, col) in listOf(0 to 0, 0 to size - 7, size - 7 to 0)) ring(canvas, ox + col * m, oy + row * m, 7, m, ink)
        alignment(size)?.let { a -> ring(canvas, ox + (a - 2) * m, oy + (a - 2) * m, 5, m, ink) }
    }

    /** A span-module rounded-square ring one module thick, around a rounded-square core. */
    private fun ring(canvas: Canvas, x: Float, y: Float, span: Int, m: Float, ink: Paint) {
        val scale = span / 7f
        val outer = Path().apply { fillType = Path.FillType.EVEN_ODD }
        val rr = m * FINDER_RADIUS * scale
        outer.addRoundRect(RectF(x, y, x + span * m, y + span * m), rr, rr, Path.Direction.CW)
        val ri = (rr - m).coerceAtLeast(m * 0.3f)
        outer.addRoundRect(RectF(x + m, y + m, x + (span - 1) * m, y + (span - 1) * m), ri, ri, Path.Direction.CW)
        canvas.drawPath(outer, ink)
        val core = span - 4
        val rc = m * CORE_RADIUS * scale
        canvas.drawRoundRect(RectF(x + 2 * m, y + 2 * m, x + (2 + core) * m, y + (2 + core) * m), rc, rc, ink)
    }
}

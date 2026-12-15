package mygo_core.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import mygo_core.R
import mygo_core.ui.LyricsShareLayout as L

/**
 * A lyric card's footer: the app icon and the brand wordmark ("Asuka" in the Mincho subset,
 * a crimson dot, "Mujica" in blackletter, as in the app's header but with capitals of one
 * height) at the bottom left, and the share page's QR code ([LyricsShareQr], drawn straight on
 * the card) at the bottom right, across from the cover. Icon and code stand on the card's
 * bottom padding line.
 */
internal object LyricsShareFooter {
    private const val MINCHO = "fonts/AsukaMujicaMincho.ttf"
    private const val BLACKLETTER = "fonts/UnifrakturMaguntia.ttf"
    /** The like heart's crimson: on dark cards, and on light ones. */
    private const val DOT_ON_DARK = 0xFFFF4D6D.toInt()
    private const val DOT_ON_LIGHT = 0xFFD92646.toInt()

    @Volatile private var mincho: Typeface? = null
    @Volatile private var blackletter: Typeface? = null

    /** The app's bundled font: an APK asset in a release, pushed under files/asuka/assets by asuka dev. */
    private fun font(ctx: Context, path: String, fallback: Typeface): Typeface =
        try {
            Typeface.createFromAsset(ctx.assets, path)
        } catch (_: RuntimeException) {
            val pushed = java.io.File(ctx.filesDir, "asuka/assets/$path")
            if (pushed.isFile) runCatching { Typeface.createFromFile(pushed) }.getOrDefault(fallback) else fallback
        }

    /** ink: the card's secondary color (the footer stays quieter than the lyrics); dark: a dark card;
     *  seed: the album's color, which the QR code's gradient sweeps around. */
    fun draw(canvas: Canvas, out: android.graphics.Bitmap, ctx: Context, ink: Int, dark: Boolean, qrSize: Int, modules: List<Boolean>, seed: AlbumColorMath.Seed) {
        val hasQr = L.qrValid(qrSize, modules.size)
        if (hasQr) LyricsShareQr.draw(canvas, out, qrSize, modules, L.WIDTH - L.PAD, out.height - L.PAD, dark, seed)
        drawIcon(canvas, ctx, dark, out.height)
        drawWordmark(canvas, ctx, ink, dark, out.height)
    }

    /** The app's default (vinyl) launcher icon, its dark version on dark cards, cut to a rounded square. */
    private fun drawIcon(canvas: Canvas, ctx: Context, dark: Boolean, height: Int) {
        val top = height - L.PAD - L.ICON
        val rect = RectF(L.PAD, top, L.PAD + L.ICON, top + L.ICON)
        // Half size (216px) first: near the drawn size, so the filtering below doesn't alias.
        val options = BitmapFactory.Options().apply { inScaled = false; inSampleSize = 2 }
        val layers = if (dark) intArrayOf(R.drawable.mygo_launcher_dark_bg, R.drawable.mygo_launcher_dark_fg)
        else intArrayOf(R.drawable.mygo_launcher_light_bg, R.drawable.mygo_launcher_light_fg)
        for (id in layers) {
            val layer = BitmapFactory.decodeResource(ctx.resources, id, options) ?: continue
            // An adaptive icon's layers are 108dp with the middle 72dp showing.
            val scale = L.ICON / (layer.width * 72f / 108f)
            val inset = layer.width * scale * 18f / 108f
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            paint.shader = BitmapShader(layer, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(Matrix().apply { setScale(scale, scale); postTranslate(rect.left - inset, rect.top - inset) })
            }
            canvas.drawRoundRect(rect, L.ICON_RADIUS, L.ICON_RADIUS, paint)
            layer.recycle()
        }
    }

    private fun drawWordmark(canvas: Canvas, ctx: Context, ink: Int, dark: Boolean, height: Int) {
        val m = mincho ?: font(ctx, MINCHO, Typeface.create(Typeface.SERIF, Typeface.BOLD)).also { mincho = it }
        val b = blackletter ?: font(ctx, BLACKLETTER, Typeface.SERIF).also { blackletter = it }
        val px = L.WORDMARK_PX
        val baseline = L.wordmarkBaseline(height)
        val asuka = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = m; textSize = px; color = ink }
        val mujica = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = b; textSize = L.WORDMARK_MUJICA_PX; color = ink }
        val gap = px * 0.28f
        val dot = px * 0.21f
        var x = L.PAD + L.ICON + L.ICON_GAP
        canvas.drawText("Asuka", x, baseline, asuka)
        x += asuka.measureText("Asuka") + gap
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (dark) DOT_ON_DARK else DOT_ON_LIGHT }
        // The dot sits on the x-height's middle, as in the app's header.
        canvas.drawCircle(x + dot / 2f, baseline - px * 0.25f, dot / 2f, dotPaint)
        x += dot + gap
        canvas.drawText("Mujica", x, baseline, mujica)
    }
}

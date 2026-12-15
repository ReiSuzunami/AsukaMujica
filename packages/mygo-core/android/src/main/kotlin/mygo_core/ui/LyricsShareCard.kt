package mygo_core.ui

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.graphics.withTranslation
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mygo_core.CallResult
import mygo_core.LyricsCard
import mygo_core.runtime.BridgeCoordinator
import mygo_core.ui.LyricsShareLayout as L

/**
 * Draws a lyric share card (see [LyricsShareLayout]) into a PNG in the app
 * cache: the cover and title / artist on top, the picked lines (and their
 * translations) whole, the footer at the bottom, over the album palette's gradient.
 */
internal object LyricsShareCard {
    /** One card at a time: a 1080 × 1350 bitmap is ~5.8 MB, more for long lyrics. */
    private val lock = Mutex()
    private var seq = 0

    suspend fun render(card: LyricsCard): CallResult = BridgeCoordinator.callResult {
        if (card.lines.none { it.isNotBlank() }) throw IOException("no lyrics to draw")
        lock.withLock { withContext(Dispatchers.Default) { draw(card) } }
    }

    private fun draw(card: LyricsCard): String {
        val file = ThemePalette.validArtwork(card.artworkPath, ThemePalette.artworkRoots())
        var cover: Bitmap? = null
        var out: Bitmap? = null
        try {
            cover = file?.let { ArtworkBitmaps.decodeSquare(it, (L.COVER * 2).toInt(), 2048) }
            val top = ColorHex.parse(card.bgTop) ?: L.FALLBACK_TOP
            val bottom = ColorHex.parse(card.bgBottom) ?: L.FALLBACK_BOTTOM
            val main = L.readableOn(ColorHex.parse(card.onSurface) ?: L.WHITE, top, bottom, 7.0)
            val secondary = L.readableOn(ColorHex.parse(card.onSurfaceVariant) ?: main, top, bottom, 4.5).let { if (it == main) L.quieter(main) else it }
            // The lyrics are laid out first: they decide how tall the card is.
            val hasQr = L.qrValid(card.qrSize.toInt(), card.qrModules.size)
            val lyrics = Lyrics(card, main, secondary, L.blockBottom(hasQr) - L.blockTop)
            val height = L.cardHeight(lyrics.height, hasQr)
            out = Bitmap.createBitmap(L.WIDTH, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val ground = Paint(Paint.DITHER_FLAG)
            ground.shader = LinearGradient(0f, 0f, 0f, height.toFloat(), top, bottom, Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, L.WIDTH.toFloat(), height.toFloat(), ground)
            drawHeader(canvas, card, cover, main, secondary)
            lyrics.draw(canvas, L.blockTop, L.blockBottom(hasQr, height))
            LyricsShareFooter.draw(
                canvas, out, BridgeCoordinator.context, secondary, AlbumColorMath.relativeLuminance(main) > 0.5,
                card.qrSize.toInt(), card.qrModules, LyricsShareQr.seed(cover, ColorHex.parse(card.bgTop) ?: L.FALLBACK_TOP),
            )
            return save(out)
        } finally {
            out?.recycle()
            cover?.recycle()
        }
    }

    private fun drawHeader(canvas: Canvas, card: LyricsCard, cover: Bitmap?, main: Int, secondary: Int) {
        val rect = RectF(L.PAD, L.PAD, L.PAD + L.COVER, L.PAD + L.COVER)
        if (cover != null) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            val shader = BitmapShader(cover, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val scale = L.COVER / cover.width
            shader.setLocalMatrix(android.graphics.Matrix().apply { setScale(scale, scale); postTranslate(rect.left, rect.top) })
            paint.shader = shader
            canvas.drawRoundRect(rect, L.COVER_RADIUS, L.COVER_RADIUS, paint)
        } else {
            val ctx = BridgeCoordinator.context
            val fallback = ArtworkFallbackRenderer(ctx)
            fallback.setPalette(ArtworkFrameSpec.fallbackColors(ArtworkFrameSpec.paletteIndex(card.seedKey), card.dark), card.dark)
            fallback.updateShaders(L.COVER.toInt(), L.COVER.toInt())
            canvas.withTranslation(rect.left, rect.top) {
                fallback.draw(this, RectF(0f, 0f, L.COVER, L.COVER), L.COVER.toInt(), L.COVER.toInt(), L.COVER_RADIUS, ArtworkFrameSpec.monogram(card.title), L.DENSITY)
            }
        }
        val title = oneLine(card.title, paint(L.TITLE_PX, 700, main), L.headerTextWidth)
        val artist = if (card.artist.isBlank()) null else oneLine(card.artist, paint(L.ARTIST_PX, 400, secondary), L.headerTextWidth)
        val textH = title.height + (artist?.let { L.TITLE_ARTIST_GAP + it.height } ?: 0f)
        var y = rect.top + (L.COVER - textH) / 2f
        val x = rect.right + L.HEADER_GAP
        canvas.withTranslation(x, y) { title.draw(this) }
        y += title.height + L.TITLE_ARTIST_GAP
        artist?.let { a -> canvas.withTranslation(x, y) { a.draw(this) } }
    }

    /**
     * The picked lines, each with its translation, whole: at the largest size that fits room (the
     * standard card's), else at the smallest, with the card growing around them ([L.cardHeight]).
     */
    private class Lyrics(card: LyricsCard, main: Int, secondary: Int, room: Float) {
        private val blocks: List<Pair<StaticLayout, StaticLayout?>>
        private val gap: Float
        val height: Float

        init {
            val lines = card.lines.withIndex().filter { it.value.isNotBlank() }
            fun build(size: Float) = lines.map { (i, text) ->
                val tr = card.translations.getOrNull(i).orEmpty().trim()
                Pair(
                    layout(text.trim(), paint(size, 900, main), L.textWidth),
                    if (tr.isEmpty()) null else layout(tr, paint(size * L.TRANSLATION_RATIO, L.TRANSLATION_WEIGHT, secondary), L.textWidth),
                )
            }
            fun stack(b: List<Pair<StaticLayout, StaticLayout?>>, size: Float) = L.stackHeight(b.map(::height), size * L.LINE_GAP_RATIO)
            val size = L.fitSize(room) { s -> stack(build(s), s) }
            blocks = build(size)
            gap = size * L.LINE_GAP_RATIO
            height = stack(blocks, size)
        }

        private fun height(b: Pair<StaticLayout, StaticLayout?>): Float =
            b.first.height + (b.second?.let { L.translationGap(b.first.paint.textSize) + it.height } ?: 0f)

        /** Draws the block centered between top and bottom. */
        fun draw(canvas: Canvas, top: Float, bottom: Float) {
            var y = top + (bottom - top - height) / 2f
            for (b in blocks) {
                canvas.withTranslation(L.PAD, y) { b.first.draw(this) }
                b.second?.let { t -> canvas.withTranslation(L.PAD, y + height(b) - t.height) { t.draw(this) } }
                y += height(b) + gap
            }
        }
    }

    private fun paint(px: Float, weight: Int, color: Int) = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textSize = px
        this.color = color
        typeface = when {
            Build.VERSION.SDK_INT >= 28 -> Typeface.create(Typeface.DEFAULT, weight, false)
            weight >= 900 -> Typeface.create("sans-serif-black", Typeface.NORMAL)
            weight >= 700 -> Typeface.DEFAULT_BOLD
            weight >= 500 -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
            else -> Typeface.DEFAULT
        }
    }

    /** One line, ellipsized at its end (bidi-aware: an RTL title ends on the left). */
    private fun oneLine(s: String, paint: TextPaint, width: Int): StaticLayout =
        StaticLayout.Builder.obtain(s, 0, s.length, paint, width)
            .setMaxLines(1).setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false).build()

    /** The lyrics view's leading ([LyricsLeading]) at the card's density; CJK on its primary font's metrics only. */
    private fun layout(s: String, paint: TextPaint, width: Int): StaticLayout {
        val fmi = paint.fontMetricsInt
        val cjk = LyricsLeading.hasCjk(s)
        val extra = LyricsLeading.extraPx(paint.textSize, L.DENSITY, (fmi.descent - fmi.ascent).toFloat(), cjk)
        val b = StaticLayout.Builder.obtain(s, 0, s.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(extra, 1f)
        if (Build.VERSION.SDK_INT >= 28) b.setUseLineSpacingFromFallbacks(!cjk)
        return b.build()
    }

    private fun save(bitmap: Bitmap): String {
        val dir = File(BridgeCoordinator.context.cacheDir, L.DIR)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("no card folder")
        for (name in L.stale(dir.list()?.toList().orEmpty(), L.KEEP)) File(dir, name).delete()
        seq += 1
        val file = File(dir, "${L.FILE_PREFIX}${System.currentTimeMillis()}-$seq.png")
        try {
            FileOutputStream(file).use { if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("PNG encoding failed") }
        } catch (t: Throwable) {
            file.delete()
            throw t
        }
        return file.absolutePath
    }
}

package mygo_core.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Shader
import androidx.core.graphics.ColorUtils
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import mygo_core.player.AudioEnergyTap

/**
 * Pure JVM-testable Smoke Comet progress bar math ported from `egoist/mygo-music`
 * (`internal/app/ui_player.go` `drawSmoke`): deterministic time-based wisps streaming
 * off a bass-reactive glowing comet playhead, throttled to 30 fps.
 */
object SmokeSeekbarMath {
    const val STYLE_WAVY = "wavy"
    const val STYLE_SMOKE = "smoke"
    const val WISP_COUNT = 36
    const val SMOKE_LIFE_SEC = 1.4f
    const val SETTLE_MS = 600f
    /** 30 fps frame cadence for smoke rendering (~33.3 ms). */
    const val SMOKE_FRAME_INTERVAL_NANOS = 33_333_333L
    const val EPS = 0.005f

    data class Wisp(
        val dxDp: Float,
        val dyDp: Float,
        val radiusDp: Float,
        val alpha: Float,
        val hot: Float,
    )

    class MutableWisp(
        var dxDp: Float = 0f,
        var dyDp: Float = 0f,
        var radiusDp: Float = 0f,
        var alpha: Float = 0f,
        var hot: Float = 0f,
    )

    fun normalizeStyle(raw: String): String =
        if (raw.trim().equals(STYLE_SMOKE, ignoreCase = true)) STYLE_SMOKE else STYLE_WAVY

    /** Whether a smoke frame is due at [sinceLastDrawNanos] (always while dragging/settling, 30fps steady). */
    fun frameDue(draggingOrTransitioning: Boolean, sinceLastDrawNanos: Long): Boolean =
        draggingOrTransitioning || sinceLastDrawNanos >= SMOKE_FRAME_INTERVAL_NANOS

    /**
     * Advances [shown] (`0..1`) linearly over [SETTLE_MS] toward 1 while playing & active
     * or 0 while paused/dragging (instantly under reduceMotion).
     */
    fun stepShown(current: Float, active: Boolean, dtMs: Float, reduceMotion: Boolean): Float {
        val target = if (active && !reduceMotion) 1f else 0f
        if (reduceMotion) return target
        val delta = (dtMs.coerceIn(0f, 100f) / SETTLE_MS)
        return when {
            current < target -> min(target, current + delta)
            current > target -> (current - delta).coerceAtLeast(target)
            else -> target
        }
    }

    /** Smoothly follows [rawBass] (`0..1`) with crisp attack and soft release. */
    fun smoothBass(current: Float, rawBass: Float, dtMs: Float): Float {
        val target = rawBass.coerceIn(0f, 1f)
        val rate = if (target > current) 0.42f else 0.14f
        val scale = (dtMs.coerceIn(1f, 64f) / 33.3f).coerceIn(0.25f, 2f)
        val next = current + (target - current) * (rate * scale).coerceAtMost(1f)
        return if (next < 0.004f) 0f else next.coerceIn(0f, 1f)
    }

    /** Computes deterministic wisp [index] (`0 until WISP_COUNT`) into [out] with zero allocation. */
    fun computeWispInto(
        index: Int,
        timeSec: Float,
        bass: Float,
        shown: Float,
        playedSpanDp: Float,
        out: MutableWisp,
    ): Boolean {
        if (shown <= EPS || playedSpanDp < 2f) return false
        val phaseOffset = index.toFloat() * (SMOKE_LIFE_SEC / WISP_COUNT.toFloat())
        val age = ((timeSec + phaseOffset) % SMOKE_LIFE_SEC + SMOKE_LIFE_SEC) % SMOKE_LIFE_SEC
        val frac = (age / SMOKE_LIFE_SEC).coerceIn(0f, 1f)
        val loud = bass.coerceIn(0f, 1f)

        val spread = sin(index * 1.7) * 2.0 + sin(index * 0.9 + frac * 4.0) * 1.5
        val rawBack = frac * (16.0 + (index % 5) * 4.5) * (0.72 + 0.58 * loud)
        val maxBack = min(playedSpanDp + 6f, 64f).toDouble()
        val dxDp = -min(rawBack, maxBack).toFloat()

        val lift = -(frac * (5.5 + (index % 4) * 1.8) * (0.78 + 0.52 * loud))
        val curl = spread * (0.75 + 0.65 * frac) * (0.85 + 0.35 * loud)
        val dyDp = (lift + curl).toFloat().coerceIn(-16f, 14f)

        val radiusDp = (2.4 + frac * (6.2 + (index % 3) * 1.6) * (0.82 + 0.48 * loud)).toFloat()
        val alpha = (0.50 * (1.0 - frac).pow(1.45) * shown * (0.72 + 0.55 * loud))
            .toFloat()
            .coerceIn(0f, 0.85f)
        if (alpha <= 0.01f) return false
        out.dxDp = dxDp
        out.dyDp = dyDp
        out.radiusDp = radiusDp
        out.alpha = alpha
        out.hot = (1f - frac).pow(2f)
        return true
    }

    /** Computes deterministic wisp [index] (`0 until WISP_COUNT`) relative to playhead `(0, 0)`. */
    fun computeWisp(
        index: Int,
        timeSec: Float,
        bass: Float,
        shown: Float,
        playedSpanDp: Float,
    ): Wisp? {
        val tmp = MutableWisp()
        if (!computeWispInto(index, timeSec, bass, shown, playedSpanDp, tmp)) return null
        return Wisp(dxDp = tmp.dxDp, dyDp = tmp.dyDp, radiusDp = tmp.radiusDp, alpha = tmp.alpha, hot = tmp.hot)
    }
}

/**
 * Hardware-accelerated Android renderer for the Smoke Comet progress bar.
 * Pre-bakes one shared 64×64 radial Gaussian feather sprite Bitmap (16 KB RAM) and
 * draws all wisps and head glow via GPU-accelerated `canvas.drawBitmap` with zero
 * per-frame allocations and zero `BlurMaskFilter` overhead.
 */
internal class SeekbarSmokeRenderer(private val dp: (Float) -> Float) {
    private val cometPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val spritePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dstRect = RectF()
    private val gradMatrix = Matrix()
    private val wispOut = SmokeSeekbarMath.MutableWisp()

    private var shown = 0f
    private var bass = 0f
    private var timeSec = 0f
    private var observingAudio = false

    private var unitGradShader: LinearGradient? = null
    private var cachedGradStart = Float.NaN
    private var cachedGradEnd = Float.NaN
    private var cachedGradColor = 0
    private var cachedColorKey = 0
    private var coolFilter: PorterDuffColorFilter? = null
    private var hotFilter: PorterDuffColorFilter? = null
    private var tipColor = 0

    fun setObservingAudio(observe: Boolean) {
        if (observingAudio == observe) return
        observingAudio = observe
        if (observe) AudioEnergyTap.addObserver() else AudioEnergyTap.removeObserver()
    }

    fun step(dtMs: Float, playing: Boolean, dragging: Boolean, reduceMotion: Boolean) {
        val active = playing && !dragging
        shown = SmokeSeekbarMath.stepShown(shown, active, dtMs, reduceMotion)
        val rawBass = if (active && !reduceMotion) AudioEnergyTap.bassLevel else 0f
        bass = SmokeSeekbarMath.smoothBass(bass, rawBass, dtMs)
        if (shown > SmokeSeekbarMath.EPS && !reduceMotion) {
            timeSec = (timeSec + dtMs / 1000f) % 600f
        }
    }

    fun needsContinuousFrames(playing: Boolean, dragging: Boolean, reduceMotion: Boolean): Boolean {
        if (reduceMotion) return false
        return (playing && !dragging) || shown > SmokeSeekbarMath.EPS
    }

    fun steadySmoke(playing: Boolean, dragging: Boolean, thickness: Float): Boolean =
        playing && !dragging && shown >= 1f - SmokeSeekbarMath.EPS && thickness <= SmokeSeekbarMath.EPS

    fun draw(
        canvas: Canvas,
        start: Float,
        end: Float,
        cy: Float,
        thumbX: Float,
        stroke: Float,
        thickness: Float,
        activeColor: Int,
        inactiveColor: Int,
        inactivePaint: Paint,
        showThumb: Boolean,
        reduceMotion: Boolean,
    ) {
        ensureTintCache(activeColor)
        val halfCap = stroke / 2f
        val from = start + halfCap
        val inactiveEnd = end - halfCap

        // 1. Remaining flat track across the unplayed span.
        inactivePaint.strokeWidth = stroke
        inactivePaint.color = inactiveColor
        if (inactiveEnd > thumbX) {
            canvas.drawLine(thumbX.coerceAtLeast(from), cy, inactiveEnd, cy, inactivePaint)
        }

        // 2. Played comet gradient tail.
        val playedEnd = thumbX.coerceIn(from, inactiveEnd)
        if (playedEnd > from + 0.5f) {
            ensureGradient(from, playedEnd, activeColor)
            cometPaint.strokeWidth = stroke
            canvas.drawLine(from, cy, playedEnd, cy, cometPaint)
        }

        val playedSpanDp = ((playedEnd - from) / dp(1f)).coerceAtLeast(0f)

        // 3. Deterministic smoke wisps & bass-reactive comet bloom (hardware sprite batch).
        if (shown > SmokeSeekbarMath.EPS && !reduceMotion && playedSpanDp >= 2f) {
            val sprite = gaussianSprite()
            val cool = coolFilter
            val hot = hotFilter
            for (i in 0 until SmokeSeekbarMath.WISP_COUNT) {
                if (!SmokeSeekbarMath.computeWispInto(i, timeSec, bass, shown, playedSpanDp, wispOut)) continue
                val cx = playedEnd + dp(wispOut.dxDp)
                if (cx < start - dp(6f)) continue
                val wy = cy + dp(wispOut.dyDp)
                val r = dp(wispOut.radiusDp)
                spritePaint.colorFilter = if (wispOut.hot > 0.35f) hot else cool
                spritePaint.alpha = (wispOut.alpha * 255f).toInt().coerceIn(0, 255)
                dstRect.set(cx - r, wy - r, cx + r, wy + r)
                canvas.drawBitmap(sprite, null, dstRect, spritePaint)
            }
            // Soft radial comet head bloom swelling with bass energy.
            val haloR = dp(10f + 7f * bass)
            spritePaint.colorFilter = cool
            spritePaint.alpha = (shown * (115f + 95f * bass)).toInt().coerceIn(0, 255)
            dstRect.set(playedEnd - haloR, cy - haloR, playedEnd + haloR, cy + haloR)
            canvas.drawBitmap(sprite, null, dstRect, spritePaint)

            val coreR = dp(5.5f + 3.2f * bass)
            spritePaint.colorFilter = hot
            spritePaint.alpha = (shown * (165f + 75f * bass)).toInt().coerceIn(0, 255)
            dstRect.set(playedEnd - coreR, cy - coreR, playedEnd + coreR, cy + coreR)
            canvas.drawBitmap(sprite, null, dstRect, spritePaint)
        }

        // 4. Luminous comet head / thumb (expands cleanly when dragging for touch precision).
        if (showThumb) {
            val baseR = dp(4.2f + 2.8f * thickness + 1.1f * bass * shown)
            headPaint.color = if (shown > 0.2f && !reduceMotion) tipColor else activeColor
            canvas.drawCircle(playedEnd, cy, baseR, headPaint)
        }
    }

    private fun ensureTintCache(activeColor: Int) {
        if (cachedColorKey == activeColor && coolFilter != null) return
        cachedColorKey = activeColor
        val coolColor = ColorUtils.blendARGB(activeColor, Color.WHITE, 0.35f)
        val hotColor = ColorUtils.blendARGB(activeColor, Color.WHITE, 0.72f)
        tipColor = ColorUtils.blendARGB(activeColor, Color.WHITE, 0.55f)
        coolFilter = PorterDuffColorFilter(coolColor, PorterDuff.Mode.SRC_IN)
        hotFilter = PorterDuffColorFilter(hotColor, PorterDuff.Mode.SRC_IN)
    }

    private fun ensureGradient(from: Float, to: Float, activeColor: Int) {
        if (cachedGradColor != activeColor || unitGradShader == null) {
            cachedGradColor = activeColor
            val tail = ColorUtils.setAlphaComponent(activeColor, (0.38f * 255).toInt())
            val mid = ColorUtils.setAlphaComponent(activeColor, (0.86f * 255).toInt())
            val hot = ColorUtils.blendARGB(activeColor, Color.WHITE, 0.50f)
            val shader = LinearGradient(
                0f, 0f, 1f, 0f,
                intArrayOf(tail, mid, hot),
                floatArrayOf(0f, 0.72f, 1f),
                Shader.TileMode.CLAMP,
            )
            unitGradShader = shader
            cometPaint.shader = shader
            cachedGradStart = Float.NaN
            cachedGradEnd = Float.NaN
        }
        val clampedEnd = to.coerceAtLeast(from + 1f)
        if (cachedGradStart == from && cachedGradEnd == clampedEnd) return
        cachedGradStart = from
        cachedGradEnd = clampedEnd
        gradMatrix.setScale(clampedEnd - from, 1f)
        gradMatrix.postTranslate(from, 0f)
        unitGradShader?.setLocalMatrix(gradMatrix)
    }

    companion object {
        private const val SPRITE_SIZE = 64
        @Volatile
        private var sharedSprite: Bitmap? = null

        /** Lazily creates one shared 64×64 white radial Gaussian alpha sprite (16 KB). */
        private fun gaussianSprite(): Bitmap = sharedSprite ?: synchronized(this) {
            sharedSprite ?: buildGaussianSprite().also { sharedSprite = it }
        }

        private fun buildGaussianSprite(): Bitmap {
            val bmp = Bitmap.createBitmap(SPRITE_SIZE, SPRITE_SIZE, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(SPRITE_SIZE * SPRITE_SIZE)
            val half = (SPRITE_SIZE - 1) / 2f
            for (y in 0 until SPRITE_SIZE) {
                val dy = (y - half) / half
                for (x in 0 until SPRITE_SIZE) {
                    val dx = (x - half) / half
                    val r = sqrt(dx * dx + dy * dy)
                    val falloff = if (r >= 1f) {
                        0f
                    } else {
                        val g = exp((-3.4 * r * r)).toFloat()
                        val edge = (0.5f + 0.5f * cos(PI * r).toFloat())
                        (g * edge).coerceIn(0f, 1f)
                    }
                    val a = (falloff * 255f).toInt().coerceIn(0, 255)
                    pixels[y * SPRITE_SIZE + x] = (a shl 24) or 0x00FFFFFF
                }
            }
            bmp.setPixels(pixels, 0, SPRITE_SIZE, 0, 0, SPRITE_SIZE, SPRITE_SIZE)
            return bmp
        }
    }
}

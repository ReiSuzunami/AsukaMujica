package mygo_core.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.os.PowerManager
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mygo_core.MyGoFlowBackdrop
import mygo_core.MyGoFlowBackdropEvents
import mygo_core.player.AudioEnergyTap
import mygo_core.player.PlayheadEnergy

/**
 * The lyrics stage's backdrop: the cover itself, as four turning, twisted and blurred copies laid over each
 * other, over the palette's wash and under its legibility veil. It flows while music plays and slows to a
 * stop on a pause; the low end of what is being heard pushes it along, swells it a little and barely
 * brightens it. The copies are composited opaque in a 1/8-scale layer that shows at one alpha, capped (as
 * the portrait backdrop is) so the lyrics keep their contrast over any mix of the cover's colors.
 *
 * It fades in over whatever is behind once its cover is ready, and stays away without one. Frames run only
 * while attached, shown, its window visible and something moving; reduced motion, animations turned off and
 * battery saver hold it still.
 */
@SuppressLint("ViewConstructor")
class FlowBackdropView(context: Context) : FrameLayout(context) {
    private class Cover(val entry: ArtworkBitmaps.Entry) {
        val bitmap: Bitmap get() = entry.bitmap
        val range: IntArray get() = entry.tones
    }

    /** What a pass of [refresh] worked out off the main thread, applied in one go. */
    private class Ready(val cover: Cover?, val surface: AmbientBackdropMath.Surface, val caps: FloatArray, val dark: Boolean, val colors: IntArray)

    private val wash = BackdropWashView(context)
    private val flow = FlowLayer(context)
    private val veil = BackdropVeilView(context).apply { setStrength(SCRIM) }

    private var artworkPath = ""
    private var bgTopProp = ""
    private var bgBottomProp = ""
    private var primaryProp = ""
    private var dark = false
    private var playing = false
    private var reduceMotion = false

    private var caps = FloatArray(FlowBackdropMath.CAP_STEPS + 1)
    private var windowVisible = true
    private var calm = false
    private val live: Boolean get() = isAttachedToWindow && windowVisible && isShown

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    private val pulse = BeatPulse()
    private val energy = PlayheadEnergy()
    private var speed = 0f
    private var lastFrameNs = 0L
    private var framing = false
    private var observing = false
    private val onFrame = Choreographer.FrameCallback(::frame)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(wash, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(flow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.TOP or Gravity.LEFT))
        addView(veil, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        alpha = 0f
    }

    // ---- props ------------------------------------------------------------------------------------

    fun setArtworkPath(v: String) {
        if (v == artworkPath) return
        artworkPath = v
        refresh()
    }

    fun setColors(top: String = bgTopProp, bottom: String = bgBottomProp, primary: String = primaryProp) {
        if (top == bgTopProp && bottom == bgBottomProp && primary == primaryProp) return
        bgTopProp = top
        bgBottomProp = bottom
        primaryProp = primary
        refresh()
    }

    fun setDark(v: Boolean) {
        if (v == dark) return
        dark = v
        refresh()
    }

    fun setPlaying(v: Boolean) {
        if (v == playing) return
        playing = v
        syncRunning()
    }

    fun setReduceMotion(v: Boolean) {
        if (v == reduceMotion) return
        reduceMotion = v
        syncRunning()
    }

    // ---- the cover and its cap ------------------------------------------------------------------------

    /**
     * Loads the cover for the current props and works out its contrast caps, then shows both at once: never a
     * new color under an old cap. Several props of one batch (and quick changes) share one pass.
     */
    private fun refresh() {
        job?.cancel()
        if (!isAttachedToWindow) return
        job = scope.launch {
            delay(SETTLE_MS)
            // A blank path may be a moment between two covers (a room's handoff): the old one stays meanwhile.
            if (artworkPath.isBlank()) delay(ArtworkSwap.GRACE_CLEAR_MS)
            // One change at a time: a cover that is still arriving finishes first.
            while (live && flow.mix < 1f) delay(40)
            val path = artworkPath
            val night = dark
            val ctx = ThemePalette.themedFor(this@FlowBackdropView)
            val top = ColorHex.parse(bgTopProp) ?: ThemePalette.color(ctx, ThemePalette.Role.SC)
            val bottom = ColorHex.parse(bgBottomProp) ?: ThemePalette.color(ctx, ThemePalette.Role.SURFACE)
            val tint = ColorHex.parse(primaryProp) ?: ThemePalette.color(ctx, ThemePalette.Role.PRIMARY)
            val roles = AmbientBackdropMath.worstCaseTextRoles(
                night, ThemePalette.color(ctx, ThemePalette.Role.ON_SURFACE), ThemePalette.color(ctx, ThemePalette.Role.ON_SURFACE_VARIANT),
            )
            val shown = flow.to
            val ready = withContext(Dispatchers.Default) {
                val entry = if (path.isBlank()) null else {
                    ArtworkBitmaps.load(path, FlowBackdropMath.SIDE_PX, if (night) 1 else 0, cache, FlowBackdropMath.SIDE_PX * 4) { process(it, night) }?.value
                }
                val cover = if (entry === shown?.entry) shown else entry?.let(::Cover)
                val surface = AmbientBackdropMath.surface(top, bottom, tint, AmbientBackdropMath.tintAlpha(night), roles)
                val table = FlowBackdropMath.capTable(shown?.range, cover?.range, surface, FlowBackdropMath.maxAlpha(night))
                Ready(cover, surface, table, night, intArrayOf(top, bottom, tint))
            }
            job = null
            apply(ready)
        }
    }

    private fun process(square: Bitmap, night: Boolean): ArtworkBitmaps.Processed {
        val w = square.width
        val px = IntArray(w * w)
        square.getPixels(px, 0, w, 0, 0, w, w)
        val toned = FlowBackdropMath.toned(AmbientBackdropMath.boxBlur(px, w, w, BLUR_PX), night)
        val out = Bitmap.createBitmap(w, w, Bitmap.Config.ARGB_8888)
        out.setPixels(FlowBackdropMath.feathered(toned, w), 0, w, 0, 0, w, w)
        square.recycle()
        return ArtworkBitmaps.Processed(out, FlowBackdropMath.range(toned))
    }

    private fun apply(r: Ready) {
        caps = r.caps
        wash.set(r.colors[0] or (0xFF shl 24), r.colors[1] or (0xFF shl 24), r.colors[2], AmbientBackdropMath.tintAlpha(r.dark))
        veil.setColor(r.colors[1])
        val cover = r.cover
        if (cover !== flow.to && cover != null) {
            flow.from = flow.to
            flow.to = cover
            flow.mix = if (flow.from == null || !live || calm) 1f else 0f
            if (flow.mix == 1f) flow.from = null
        }
        val target = if (cover == null) 0f else 1f
        animate().cancel()
        if (live && !calm) {
            animate().alpha(target).setDuration(FADE_MS).withEndAction { if (cover == null) dropCover() }.start()
        } else {
            alpha = target
            if (cover == null) dropCover()
        }
        show()
        syncRunning()
    }

    /** Faded out without a cover: nothing is left to draw, to move or to cross over from. */
    private fun dropCover() {
        flow.to = null
        settleMix()
        syncRunning()
    }

    /** The layer at its alpha for this frame, redrawn. */
    private fun show() {
        val cap = AmbientBackdropMath.crossfadeScaleAt(caps, flow.mix)
        flow.alpha = cap * (FlowBackdropMath.REST_ALPHA + (1f - FlowBackdropMath.REST_ALPHA) * flow.beat)
        flow.invalidate()
    }

    // ---- frames ------------------------------------------------------------------------------------------

    private fun isCalm(): Boolean = reduceMotion ||
        (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) ||
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true

    private fun moving(): Boolean = flow.to != null && (playing || speed > 0f || flow.beat > 0f || flow.mix < 1f)

    /** Starts or stops frames and the audio tap to match what is shown and playing. */
    private fun syncRunning() {
        calm = isCalm()
        val run = live && !calm
        val observe = run && playing && flow.to != null
        if (observe != observing) {
            observing = observe
            if (observe) AudioEnergyTap.addObserver() else AudioEnergyTap.removeObserver()
        }
        if (!run) {
            // Still, and settled: a hidden crossfade is over when it is seen again.
            stopFrames()
            speed = 0f
            pulse.reset()
            flow.beat = 0f
            if (flow.mix < 1f) settleMix()
            show()
            return
        }
        if (!framing && moving()) {
            framing = true
            lastFrameNs = 0L
            Choreographer.getInstance().postFrameCallback(onFrame)
        }
    }

    private fun stopFrames() {
        if (!framing) return
        framing = false
        Choreographer.getInstance().removeFrameCallback(onFrame)
    }

    private fun settleMix() {
        flow.mix = 1f
        flow.from = null
    }

    private fun frame(nowNs: Long) {
        if (!framing) return
        val dt = if (lastFrameNs == 0L) 16f else (nowNs - lastFrameNs) / 1e6f
        // At most 60 a second, whatever the display runs at.
        if (dt >= MIN_FRAME_MS) {
            lastFrameNs = nowNs
            step(dt)
        }
        if (moving()) Choreographer.getInstance().postFrameCallback(onFrame) else framing = false
    }

    private fun step(elapsed: Float) {
        // The playhead takes the time that passed; a long stall moves the picture no further than a few frames.
        val level = if (playing) energy.next(elapsed, BeatPulse.LEAD_MS) else null
        val dt = elapsed.coerceAtMost(50f)
        speed = FlowBackdropMath.ease(speed, if (playing) 1f else 0f, dt, if (playing) 500f else 400f)
        flow.beat = pulse.step(level, dt)
        flow.phase += dt / 1000f * speed * (1f + FlowBackdropMath.BEAT_SPEED * flow.beat) * PACE
        if (flow.mix < 1f) {
            flow.mix = (flow.mix + dt / FlowBackdropMath.CROSSFADE_MS).coerceAtMost(1f)
            if (flow.mix >= 1f) settleMix()
        }
        show()
    }

    // ---- lifecycle & layout ---------------------------------------------------------------------------------

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        // Drawn small and scaled up from its top-left corner, on every API level.
        val lw = AmbientBackdropMath.downscaledSide(w)
        val lh = AmbientBackdropMath.downscaledSide(h)
        flow.layoutParams.width = lw
        flow.layoutParams.height = lh
        flow.scaleX = AmbientBackdropMath.upscale(w, lw)
        flow.scaleY = AmbientBackdropMath.upscale(h, lh)
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refresh()
        syncRunning()
    }

    override fun onDetachedFromWindow() {
        job?.cancel()
        job = null
        animate().cancel()
        stopFrames()
        if (observing) {
            observing = false
            AudioEnergyTap.removeObserver()
        }
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowVisible = visibility == VISIBLE
        if (isAttachedToWindow) syncRunning()
    }

    /** Back from the shade or Settings, where battery saver may have been switched. */
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (isAttachedToWindow) syncRunning()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (isAttachedToWindow) syncRunning()
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        refresh()
    }

    /** The turning copies, composited opaque at 1/8 scale. */
    private class FlowLayer(context: Context) : View(context) {
        var from: Cover? = null
        var to: Cover? = null
        var mix = 1f
        var phase = START_PHASE
        var beat = 0f
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        private val verts = FloatArray(FlowBackdropMath.VERTS)

        init {
            pivotX = 0f
            pivotY = 0f
            // Its own small texture, so its alpha and its scale never cost a full-size pass.
            setLayerType(LAYER_TYPE_HARDWARE, null)
            if (Build.VERSION.SDK_INT >= 31) setRenderEffect(RenderEffect.createBlurEffect(EFFECT_PX, EFFECT_PX, Shader.TileMode.CLAMP))
        }

        override fun onDraw(canvas: Canvas) {
            val next = to ?: return
            val old = from
            if (old == null || mix >= 1f) {
                drawCover(canvas, next)
                return
            }
            drawCover(canvas, old)
            val save = canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), (mix * 255f).toInt())
            drawCover(canvas, next)
            canvas.restoreToCount(save)
        }

        private fun drawCover(canvas: Canvas, cover: Cover) {
            // The mean color first: the feathered copies leave a wide view's corners open.
            canvas.drawColor(cover.range[2])
            for (copy in FlowBackdropMath.COPIES) {
                FlowBackdropMath.mesh(copy, width.toFloat(), height.toFloat(), phase, beat, verts)
                canvas.drawBitmapMesh(cover.bitmap, FlowBackdropMath.MESH, FlowBackdropMath.MESH, verts, 0, null, 0, paint)
            }
        }
    }

    internal companion object {
        private const val SCRIM = 0.42f
        private const val BLUR_PX = 3
        private const val EFFECT_PX = 7f
        private const val FADE_MS = 600L
        private const val SETTLE_MS = 16L
        private const val MIN_FRAME_MS = 14f
        private const val START_PHASE = 17f
        /** Flow seconds per second of music. */
        private const val PACE = 1.6f

        /** Toned, feathered 64px covers (16 KiB each). */
        private val cache = BoundedLru<ArtworkBitmaps.Key, ArtworkBitmaps.Entry>(4, 1L shl 17) { it.bitmap.allocationByteCount.toLong() }

        fun trimMemory() = cache.clear()
    }
}

internal class MyGoFlowBackdropImpl(events: MyGoFlowBackdropEvents) : MyGoFlowBackdrop {
    private val root = FlowBackdropView(events.context)
    override val view: View get() = root
    override fun setArtworkPath(value: String) = root.setArtworkPath(value)
    override fun setBgTop(value: String) = root.setColors(top = value)
    override fun setBgBottom(value: String) = root.setColors(bottom = value)
    override fun setPrimaryColor(value: String) = root.setColors(primary = value)
    override fun setDark(value: Boolean) = root.setDark(value)
    override fun setPlaying(value: Boolean) = root.setPlaying(value)
    override fun setReduceMotion(value: Boolean) = root.setReduceMotion(value)
}

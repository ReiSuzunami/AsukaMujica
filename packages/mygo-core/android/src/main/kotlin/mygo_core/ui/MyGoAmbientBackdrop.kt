package mygo_core.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.annotation.RequiresApi
import androidx.core.graphics.drawable.toDrawable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mygo_core.MyGoAmbientBackdrop
import mygo_core.MyGoAmbientBackdropEvents

/**
 * The atmospheric backdrop: the palette's diagonal wash, the album artwork
 * heavily diffused (64px square, box-blurred; on API 31+ pre-blurred and
 * finished by a hardware RenderEffect on 1/8-scale layers scaled back up),
 * cross-faded over 320ms (instantly
 * under reduce motion), at an alpha that recedes with the scrim and is capped
 * so every role over it keeps its ratio on the composed backdrop's worst
 * pixel (see [AmbientBackdropMath.passes]), then a top / bottom legibility
 * gradient toward bgBottom. Fills the size it is offered; animates only while
 * attached, its window visible and every ancestor shown.
 */
@SuppressLint("ViewConstructor")
class AmbientBackdropView(context: Context) : FrameLayout(context) {
    private val density: Float get() = resources.displayMetrics.density

    private val wash = BackdropWashView(context)
    private val layers = arrayOf(newLayer(context), newLayer(context))
    private val layerEntries = arrayOfNulls<ArtworkBitmaps.Entry>(2)
    private val layerCaps = floatArrayOf(1f, 1f)
    /** The surface each layer's cap was computed on (a cap is only recomputed when it changed). */
    private val layerCapSurfaces = arrayOfNulls<AmbientBackdropMath.Surface>(2)
    /** The running crossfade's precomputed contrast scales (see [CrossfadeScaleTable]). */
    private var crossfadeTable: CrossfadeScaleTable? = null
    private val veil = BackdropVeilView(context)
    /** Index of the layer fading in (or shown). */
    private var front = 0
    /** The front layer's share of the crossfade, 0..1 (the other layer holds 1 - mix). */
    private var mix = 1f
    private var outgoingStart = 0f

    private var artworkPath = ""
    private var bgTopProp = ""
    private var bgBottomProp = ""
    private var primaryProp = ""
    private var dark = false
    private var scrimTarget = 0f
    private var scrimShown = 0f
    private var reduceMotion = false

    private var bgTop = 0
    private var bgBottom = 0
    private lateinit var surface: AmbientBackdropMath.Surface
    /** What [surface] was composed from: an unchanged key keeps it (and every cap computed on it). */
    private var surfaceKey: IntArray? = null
    /** Color props changed since the last [refreshColors]: one flush per props batch. */
    private var colorsDirty = false
    private var colorsFlushPosted = false
    private val flushColors = Runnable {
        colorsFlushPosted = false
        if (colorsDirty) refreshColors()
    }
    private var windowVisible = true
    /** Attached, the window visible and every ancestor shown: otherwise nothing animates. */
    private val live: Boolean get() = isAttachedToWindow && windowVisible && isShown

    private var fadeAnimator: ValueAnimator? = null
    private var scrimAnimator: ValueAnimator? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    /** A momentary blank path (a Listen Together handoff) keeps the backdrop for [ArtworkSwap.GRACE_CLEAR_MS]. */
    private val blankClear = Runnable { if (artworkPath.isBlank()) show(null) }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(wash, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // Pinned top-left (the 1/8 layers scale from pivot 0, 0), right to left too.
        for (l in layers) addView(l, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.TOP or Gravity.LEFT))
        addView(veil, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        refreshColors()
        applyAlphas()
    }

    private fun newLayer(ctx: Context): ImageView = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        alpha = 0f
        if (Build.VERSION.SDK_INT >= 31) applyBlur(this)
    }

    @RequiresApi(31)
    private fun applyBlur(view: View) {
        val r = AmbientBackdropMath.DOWNSCALED_RENDER_EFFECT_RADIUS_PX
        view.setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP))
        view.pivotX = 0f
        view.pivotY = 0f
    }

    /** API 31+: both blur layers at 1/8 of w × h, scaled from their top-left corner to cover it exactly. */
    private fun sizeBlurLayers(w: Int, h: Int) {
        val lw = AmbientBackdropMath.downscaledSide(w)
        val lh = AmbientBackdropMath.downscaledSide(h)
        for (l in layers) {
            // Set before super.onMeasure measures them: no extra layout pass.
            val lp = l.layoutParams
            lp.width = lw
            lp.height = lh
            l.scaleX = AmbientBackdropMath.upscale(w, lw)
            l.scaleY = AmbientBackdropMath.upscale(h, lh)
        }
    }

    // ---- props ------------------------------------------------------------------------------------

    fun setArtworkPath(v: String) {
        if (v == artworkPath) return
        artworkPath = v
        // Detached: the old cover must not show for a frame on the next attach.
        requestArtwork(clearNow = !isAttachedToWindow)
    }

    fun setBgTop(v: String) {
        if (v == bgTopProp) return
        bgTopProp = v
        markColorsDirty()
    }

    fun setBgBottom(v: String) {
        if (v == bgBottomProp) return
        bgBottomProp = v
        markColorsDirty()
    }

    fun setPrimaryColor(v: String) {
        if (v == primaryProp) return
        primaryProp = v
        markColorsDirty()
    }

    fun setDark(v: Boolean) {
        if (v == dark) return
        dark = v
        markColorsDirty()
    }

    fun setScrimStrength(v: Double) {
        val next = if (v.isNaN()) 0f else v.toFloat().coerceIn(0f, 1f)
        if (next == scrimTarget) return
        scrimTarget = next
        scrimAnimator?.cancel()
        scrimAnimator = null
        val ms = AmbientBackdropMath.crossfadeMs(reduceMotion)
        if (ms == 0L || !live) {
            scrimShown = next
            applyAlphas()
            return
        }
        val from = scrimShown
        scrimAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                scrimShown = from + (next - from) * (it.animatedValue as Float)
                applyAlphas()
            }
            start()
        }
    }

    fun setReduceMotion(v: Boolean) {
        reduceMotion = v
        if (v) finishAnimations()
    }

    // ---- colors & alphas ------------------------------------------------------------------------------

    /**
     * bgTop / bgBottom / primary / dark usually land in one props batch: one
     * posted flush recomputes for all of them (detached: at once).
     */
    private fun markColorsDirty() {
        colorsDirty = true
        if (!isAttachedToWindow) {
            refreshColors()
        } else if (!colorsFlushPosted) {
            colorsFlushPosted = true
            post(flushColors)
        }
    }

    private fun flushColorsNow() {
        if (colorsDirty) refreshColors()
    }

    private fun refreshColors() {
        colorsDirty = false
        if (colorsFlushPosted) {
            removeCallbacks(flushColors)
            colorsFlushPosted = false
        }
        val ctx = ThemePalette.themedFor(this)
        bgTop = ColorHex.parse(bgTopProp) ?: ThemePalette.color(ctx, ThemePalette.Role.SC)
        bgBottom = ColorHex.parse(bgBottomProp) ?: ThemePalette.color(ctx, ThemePalette.Role.SURFACE)
        val tint = ColorHex.parse(primaryProp) ?: ThemePalette.color(ctx, ThemePalette.Role.PRIMARY)
        val tintAlpha = AmbientBackdropMath.tintAlpha(dark)
        wash.set(bgTop or (0xFF shl 24), bgBottom or (0xFF shl 24), tint, tintAlpha)
        veil.setColor(bgBottom)
        val onSurface = ThemePalette.color(ctx, ThemePalette.Role.ON_SURFACE)
        val onSurfaceVariant = ThemePalette.color(ctx, ThemePalette.Role.ON_SURFACE_VARIANT)
        val key = intArrayOf(bgTop, bgBottom, tint, if (dark) 1 else 0, onSurface, onSurfaceVariant)
        if (!key.contentEquals(surfaceKey)) {
            surfaceKey = key
            val roles = AmbientBackdropMath.worstCaseTextRoles(dark, onSurface, onSurfaceVariant)
            surface = AmbientBackdropMath.surface(bgTop, bgBottom, tint, tintAlpha, roles)
        }
        for (i in 0..1) {
            if (layerCapSurfaces[i] === surface) continue
            layerCaps[i] = capFor(layerEntries[i])
            layerCapSurfaces[i] = surface
        }
        applyAlphas()
    }

    private fun capFor(entry: ArtworkBitmaps.Entry?): Float {
        entry ?: return 0f
        return AmbientBackdropMath.contrastSafeCap(entry.tones, surface, AmbientBackdropMath.artworkAlpha(dark, 0f))
    }

    private fun applyAlphas() {
        val back = 1 - front
        val frontMax = if (layerEntries[front] == null) 0f else AmbientBackdropMath.shownArtworkAlpha(dark, scrimShown, layerCaps[front])
        val backMax = if (layerEntries[back] == null) 0f else minOf(outgoingStart, layerCaps[back])
        var frontAlpha = frontMax * mix
        var backAlpha = backMax * (1f - mix)
        if (frontAlpha > 0f && backAlpha > 0f) {
            // Mid-crossfade both covers show at once: their joint composite keeps every role too.
            val k = if (front == 1) {
                crossfadeScale(layerEntries[back]!!.tones, backMax, layerEntries[front]!!.tones, frontMax, mix)
            } else {
                crossfadeScale(layerEntries[front]!!.tones, frontMax, layerEntries[back]!!.tones, backMax, 1f - mix)
            }
            frontAlpha *= k
            backAlpha *= k
        }
        layers[front].alpha = frontAlpha
        layers[back].alpha = backAlpha
        layers[front].visibility = if (frontAlpha > 0f) VISIBLE else INVISIBLE
        layers[back].visibility = if (backAlpha > 0f) VISIBLE else INVISIBLE
        veil.setStrength(scrimShown)
    }

    /**
     * The joint scale with the top layer at topMax × t over the bottom one at
     * bottomMax × (1 − t): looked up in the crossfade's table, rebuilt once
     * when its inputs changed (a new surface), computed exactly per frame
     * only while a scrim change moves the peaks too.
     */
    private fun crossfadeScale(bottomTones: IntArray, bottomMax: Float, topTones: IntArray, topMax: Float, t: Float): Float {
        crossfadeTable?.takeIf { it.matches(bottomTones, bottomMax, topTones, topMax, surface) }?.let { return it.scaleAt(t) }
        if (scrimAnimator?.isRunning == true) {
            return AmbientBackdropMath.crossfadeScale(bottomTones, bottomMax * (1f - t), topTones, topMax * t, surface)
        }
        return CrossfadeScaleTable.build(bottomTones, bottomMax, topTones, topMax, surface).also { crossfadeTable = it }.scaleAt(t)
    }

    private fun finishAnimations() {
        scrimAnimator?.cancel()
        scrimAnimator = null
        scrimShown = scrimTarget
        fadeAnimator?.cancel()
        fadeAnimator = null
        mix = 1f
        dropBack()
        applyAlphas()
    }

    /** The outgoing layer is gone: its bitmap is no longer referenced by this view. */
    private fun dropBack() {
        val back = 1 - front
        layerEntries[back] = null
        layerCaps[back] = 0f
        layerCapSurfaces[back] = null
        crossfadeTable = null
        layers[back].setImageDrawable(null)
    }

    // ---- loading ----------------------------------------------------------------------------------------

    /**
     * Re-validates and loads the artwork off the main thread: the cache is
     * only consulted after [ThemePalette.validArtwork] (a cover purged from
     * disk is never shown again) and an invalid result clears the backdrop.
     * clearNow: drop the current cover at once (a new path while detached).
     */
    private fun requestArtwork(clearNow: Boolean = false) {
        job?.cancel()
        job = null
        val path = artworkPath
        removeCallbacks(blankClear)
        if (path.isBlank() && !clearNow && ArtworkSwap.holdDuringGrace(isAttachedToWindow, layerEntries[front] != null)) {
            postDelayed(blankClear, ArtworkSwap.GRACE_CLEAR_MS)
            return
        }
        if (path.isBlank() || clearNow) show(null)
        if (path.isBlank() || !isAttachedToWindow) return
        val sdk = Build.VERSION.SDK_INT
        job = scope.launch {
            val loaded = withContext(Dispatchers.Default) {
                ArtworkBitmaps.load(
                    path, AmbientBackdropMath.SAMPLE_MAX_DIM_PX, AmbientBackdropMath.bitmapBlurRadius(sdk), cache,
                    AmbientBackdropMath.SAMPLE_MAX_DIM_PX * 4, ::blurred,
                )
            }
            if (path != artworkPath) return@launch
            val entry = loaded?.value
            // The cover's contrast cap and crossfade table, off the main thread.
            val prep = if (entry == null || entry === layerEntries[front]) null else prepare(entry)
            if (path != artworkPath) return@launch
            job = null
            show(entry, prep)
        }
    }

    /** [BackdropPrep] for entry against the backdrop as it is now (show() re-checks what it can reuse). */
    private suspend fun prepare(entry: ArtworkBitmaps.Entry): BackdropPrep {
        flushColorsNow()
        val s = surface
        val d = dark
        val scrim = scrimShown
        val crossfading = live && AmbientBackdropMath.crossfadeMs(reduceMotion) > 0L
        val outgoing = layerEntries[front]?.takeIf { crossfading }?.tones
        val outgoingMax = minOf(layers[front].alpha, layerCaps[front])
        val incomingOnTop = 1 - front == 1
        return withContext(Dispatchers.Default) {
            BackdropPrep.compute(entry, s, d, scrim, outgoing, outgoingMax, incomingOnTop)
        }
    }

    private fun blurred(square: Bitmap): ArtworkBitmaps.Processed {
        val w = square.width
        val h = square.height
        val px = IntArray(w * h)
        square.getPixels(px, 0, w, 0, 0, w, h)
        val out = AmbientBackdropMath.boxBlur(px, w, h, AmbientBackdropMath.bitmapBlurRadius(Build.VERSION.SDK_INT))
        val bmp = if (square.isMutable) square else square.copy(Bitmap.Config.ARGB_8888, true)
        bmp.setPixels(out, 0, w, 0, 0, w, h)
        return ArtworkBitmaps.Processed(bmp, AmbientBackdropMath.tones(out))
    }

    private fun show(entry: ArtworkBitmaps.Entry?, prep: BackdropPrep? = null) {
        if (entry != null && entry === layerEntries[front]) return
        if (entry == null && layerEntries[front] == null) return
        flushColorsNow()
        fadeAnimator?.cancel()
        fadeAnimator = null
        // The layer leaving fades from wherever it is now.
        outgoingStart = layers[front].alpha
        val incoming = 1 - front
        val fresh = prep?.takeIf { it.entry === entry && it.surface === surface && it.dark == dark }
        layerEntries[incoming] = entry
        layerCaps[incoming] = fresh?.cap ?: capFor(entry)
        layerCapSurfaces[incoming] = surface
        // A stale table simply fails its match in applyAlphas and is rebuilt once.
        crossfadeTable = fresh?.table
        layers[incoming].setImageDrawable(entry?.let { it.bitmap.toDrawable(resources).apply { isFilterBitmap = true } })
        front = incoming
        mix = 0f
        val ms = AmbientBackdropMath.crossfadeMs(reduceMotion)
        if (ms == 0L || !live) {
            mix = 1f
            dropBack()
            applyAlphas()
            return
        }
        applyAlphas()
        fadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                mix = it.animatedValue as Float
                applyAlphas()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationCancel(animation: android.animation.Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (cancelled || fadeAnimator !== animation) return
                    fadeAnimator = null
                    mix = 1f
                    dropBack()
                    applyAlphas()
                }
            })
            start()
        }
    }

    // ---- lifecycle & layout -------------------------------------------------------------------------------

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Asuka adds native views WRAP_CONTENT: take every px offered (EXACTLY or AT_MOST).
        fun fill(spec: Int, fallbackDp: Float): Int =
            if (MeasureSpec.getMode(spec) == MeasureSpec.UNSPECIFIED) (fallbackDp * density).toInt() else MeasureSpec.getSize(spec)
        val w = fill(widthMeasureSpec, 360f)
        val h = fill(heightMeasureSpec, 640f)
        if (Build.VERSION.SDK_INT >= 31) sizeBlurLayers(w, h)
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshColors()
        // Always re-validate on attach: a purge (sign-out, removal, clean reset) while
        // detached clears the cover instead of leaving it on screen.
        if (artworkPath.isNotBlank()) requestArtwork()
    }

    override fun onDetachedFromWindow() {
        job?.cancel()
        job = null
        removeCallbacks(flushColors)
        colorsFlushPosted = false
        // A blank held through its grace window never survives a re-attach.
        if (removeCallbacks(blankClear) || artworkPath.isBlank()) show(null)
        finishAnimations()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowVisible = visibility == VISIBLE
        settleIfHidden()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        settleIfHidden()
    }

    /** Hidden (window or an ancestor): any animation in flight jumps to its end, so no frames run. */
    private fun settleIfHidden() {
        if (live) return
        if (fadeAnimator != null || scrimAnimator != null) finishAnimations()
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        refreshColors()
    }

    internal companion object {
        /** Blurred 64px squares (16 KiB each), shared by every backdrop. */
        val cache = BoundedLru<ArtworkBitmaps.Key, ArtworkBitmaps.Entry>(
            AmbientBackdropMath.BLUR_CACHE_CAPACITY, 1L shl 20,
        ) { it.bitmap.allocationByteCount.toLong() }

        fun trimMemory() = cache.clear()
    }
}

internal class MyGoAmbientBackdropImpl(events: MyGoAmbientBackdropEvents) : MyGoAmbientBackdrop {
    private val root = AmbientBackdropView(events.context)
    override val view: View get() = root
    override fun setArtworkPath(value: String) = root.setArtworkPath(value)
    override fun setBgTop(value: String) = root.setBgTop(value)
    override fun setBgBottom(value: String) = root.setBgBottom(value)
    override fun setPrimaryColor(value: String) = root.setPrimaryColor(value)
    override fun setDark(value: Boolean) = root.setDark(value)
    override fun setScrimStrength(value: Double) = root.setScrimStrength(value)
    override fun setReduceMotion(value: Boolean) = root.setReduceMotion(value)
}

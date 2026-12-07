package mygo_core.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Outline
import android.os.Build
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mygo_core.MyGoArtworkFrame
import mygo_core.MyGoArtworkFrameEvents

/**
 * An album / media cover at sizeDp: the artwork (host-validated, decoded off
 * the main thread into a bucketed ≤ 1024px square, in a two-tier LRU) clipped
 * to its rounded corners with a bottom vignette and a 1px specular hairline;
 * a track skip crossfades cover to cover (see [ArtworkSwap]); without artwork,
 * the seed key's generative triad (three soft radial blobs, vinyl
 * micro-grooves, the monogram or a music note). showGlow casts a true
 * hardware shadow tinted with glowColor (API 28+) outside the exact bounds.
 */
@SuppressLint("ViewConstructor")
class ArtworkFrameView(context: Context) : View(context) {
    private val density: Float get() = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private var artworkPath = ""
    private var seedKey = ""
    private var monogram = ""
    private var sizeDp = ArtworkFrameSpec.DEFAULT_SIZE_DP
    /**
     * The on-screen corner radius and scale asked for (targets), the pair shown
     * now, and the layout-space radius drawn from it (outline and onDraw).
     */
    private var cornerDp = ArtworkFrameSpec.DEFAULT_CORNER_DP
    private var visualScale = 1f
    private var curVisualCornerDp = ArtworkFrameSpec.DEFAULT_CORNER_DP
    private var curVisualScale = 1f
    private var drawnCornerDp = ArtworkFrameSpec.DEFAULT_CORNER_DP
    /** How long corner and glow changes morph (ms); 0: instant. */
    private var cornerMotionMs = 0L
    private var cornerAnimator: ValueAnimator? = null
    private var glowAnimator: ValueAnimator? = null
    private var glowProp = ""
    private var showGlow = false
    private var dark = false

    private var entry: ArtworkBitmaps.Entry? = null
    /** The previous cover, under [entry] while it fades in (a skip crossfade). */
    private var outgoingEntry: ArtworkBitmaps.Entry? = null
    private var artAlpha = 1f
    private var fadeAnimator: ValueAnimator? = null
    /** Clears a cover held for a new path that hasn't loaded within [ArtworkSwap.GRACE_CLEAR_MS]. */
    private val graceClear = Runnable {
        graceActive = false
        setEntry(null, fade = false)
    }
    private var graceActive = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    /** The decode side last asked for (0: none); a resize to another side re-decodes. */
    private var requestedSide = 0

    private val painter = ArtworkFramePainter(context)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val r = ArtworkFrameSpec.cornerPx(dp(drawnCornerDp), view.width, view.height)
                outline.setRoundRect(0, 0, view.width, view.height, r)
                outline.alpha = 1f
            }
        }
        refreshPalette()
        updateGlow()
    }

    // ---- props ------------------------------------------------------------------------------------------

    fun setArtworkPath(v: String) {
        if (v == artworkPath) return
        artworkPath = v
        requestArtwork()
    }

    fun setSeedKey(v: String) {
        if (v == seedKey) return
        seedKey = v
        refreshPalette()
    }

    fun setMonogram(v: String) {
        val m = ArtworkFrameSpec.monogram(v)
        if (m == monogram) return
        monogram = m
        invalidate()
    }

    fun setSizeDp(v: Double) {
        val next = ArtworkFrameSpec.sizeDp(v)
        if (next == sizeDp) return
        sizeDp = next
        requestLayout()
    }

    fun setCornerRadiusDp(v: Double) {
        val next = ArtworkFrameSpec.cornerDp(v)
        if (next == cornerDp) return
        cornerDp = next
        syncCornerMorph()
    }

    fun setVisualScale(v: Double) {
        val next = ArtworkFrameSpec.visualScale(v)
        if (next == visualScale) return
        visualScale = next
        syncCornerMorph()
    }

    /**
     * Moves the shown (radius, scale) pair toward the targets. A radius and a
     * scale set in the same props batch restart from the same settled pair
     * (the first morph hasn't ticked yet), so both land together, no jump.
     */
    private fun syncCornerMorph() {
        cornerAnimator?.cancel()
        cornerAnimator = null
        if (!canMorph()) {
            snapCorner()
            return
        }
        val startR = curVisualCornerDp
        val startS = curVisualScale
        val endR = cornerDp
        val endS = visualScale
        val anim = ValueAnimator.ofFloat(0f, 1f)
        cornerAnimator = anim
        anim.duration = cornerMotionMs
        anim.interpolator = springInterpolator
        anim.addUpdateListener {
            val p = it.animatedValue as Float
            curVisualCornerDp = startR + (endR - startR) * p
            curVisualScale = startS + (endS - startS) * p
            drawnCornerDp = ArtworkFrameSpec.interpolatedCornerDp(startR, endR, startS, endS, p)
            invalidateOutline()
            invalidate()
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }
            override fun onAnimationEnd(animation: Animator) {
                if (cancelled || cornerAnimator !== anim) return
                cornerAnimator = null
                snapCorner()
            }
        })
        anim.start()
    }

    fun setCornerMotionMs(v: Double) {
        val next = ArtworkFrameSpec.motionDurationMs(v)
        if (next == cornerMotionMs) return
        cornerMotionMs = next
        // Motion turned off mid-flight (e.g. reduce motion): land at the targets now.
        if (next == 0L && (cornerAnimator != null || glowAnimator != null)) {
            snapCorner()
            updateGlow(animate = false)
        }
    }

    /** Morph only an on-screen, laid-out frame with motion on; anything else lands instantly. */
    private fun canMorph(): Boolean =
        cornerMotionMs > 0L && isAttachedToWindow && width > 0 && height > 0 && isShown

    /** Lands the shown corner at the targets now (any morph cancelled). */
    private fun snapCorner() {
        cornerAnimator?.cancel()
        cornerAnimator = null
        curVisualCornerDp = cornerDp
        curVisualScale = visualScale
        drawnCornerDp = ArtworkFrameSpec.interpolatedCornerDp(cornerDp, cornerDp, visualScale, visualScale, 1f)
        invalidateOutline()
        invalidate()
    }

    /**
     * A new tint re-colors a shown glow in place (its rise keeps going); while
     * off, a sinking glow keeps its outgoing tint until it has gone.
     */
    fun setGlowColor(v: String) {
        if (v == glowProp) return
        glowProp = v
        if (showGlow) applyGlowColors(tinted = true)
    }

    fun setShowGlow(v: Boolean) {
        if (v == showGlow) return
        showGlow = v
        updateGlow(animate = true)
    }

    fun setDark(v: Boolean) {
        if (v == dark) return
        dark = v
        refreshPalette()
    }

    // ---- colors -----------------------------------------------------------------------------------------

    private fun refreshPalette() {
        painter.setPalette(ArtworkFrameSpec.fallbackColors(ArtworkFrameSpec.paletteIndex(seedKey), dark), dark)
        invalidate()
    }

    /**
     * Elevation and shadow tint for showGlow. animate: the elevation springs
     * over cornerMotionMs; turning on tints first then rises, turning off
     * keeps the tint while it sinks and only then resets it to black (no
     * halo color pop).
     */
    private fun updateGlow(animate: Boolean = false) {
        val target = dp(ArtworkFrameSpec.elevationDp(Build.VERSION.SDK_INT, showGlow))
        glowAnimator?.cancel()
        glowAnimator = null
        // Turning on: the tint goes on before the shadow rises.
        if (showGlow) applyGlowColors(tinted = true)
        if (!animate || !canMorph() || abs(elevation - target) <= 0.05f) {
            elevation = target
            applyGlowColors(tinted = showGlow)
            return
        }
        val anim = ValueAnimator.ofFloat(elevation, target)
        glowAnimator = anim
        anim.duration = cornerMotionMs
        anim.interpolator = springInterpolator
        anim.addUpdateListener { elevation = it.animatedValue as Float }
        anim.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }
            override fun onAnimationEnd(animation: Animator) {
                if (cancelled || glowAnimator !== anim) return
                glowAnimator = null
                elevation = target
                if (!showGlow) applyGlowColors(tinted = false)
            }
        })
        anim.start()
    }

    /** The shadow tint (API 28+): glowColor (or the theme primary) when tinted, else black. */
    private fun applyGlowColors(tinted: Boolean) {
        if (Build.VERSION.SDK_INT < 28) return
        val glow = if (tinted) {
            ColorHex.parse(glowProp) ?: ThemePalette.color(ThemePalette.themedFor(this), ThemePalette.Role.PRIMARY)
        } else {
            0xFF000000.toInt()
        }
        outlineAmbientShadowColor = glow
        outlineSpotShadowColor = glow
    }

    // ---- loading -----------------------------------------------------------------------------------------

    private val desiredPx: Int get() = (sizeDp * density + 0.5f).toInt()

    /**
     * Re-validates and loads the artwork off the main thread: the cache is
     * only consulted after [ThemePalette.validArtwork] (so a cover purged from
     * disk is never shown again), and an invalid result clears the frame.
     * keepCurrent: the same path's cover (a resize, a re-attach) stays until
     * the result lands; a new path keeps the previous cover only through the
     * grace window (then the fallback), never past a failed load.
     */
    private fun requestArtwork(keepCurrent: Boolean = false) {
        job?.cancel()
        job = null
        val path = artworkPath
        if (path.isBlank()) {
            requestedSide = 0
            setEntry(null, fade = false)
            return
        }
        if (!keepCurrent) {
            if (ArtworkSwap.holdDuringGrace(isAttachedToWindow, entry != null)) {
                // Timed from the first skip: rapid skips never hold a stale cover past the window.
                if (!graceActive) {
                    graceActive = true
                    postDelayed(graceClear, ArtworkSwap.GRACE_CLEAR_MS)
                }
            } else {
                setEntry(null, fade = false)
            }
        }
        if (!isAttachedToWindow) {
            requestedSide = 0
            return
        }
        val side = ArtworkFrameSpec.decodeSidePx(if (width > 0 && height > 0) max(width, height) else desiredPx)
        requestedSide = side
        job = scope.launch {
            val loaded = withContext(Dispatchers.Default) {
                ArtworkBitmaps.load(path, side, 0, cache, ArtworkBitmaps.FRAME_MAX_DIM_PX)
            }
            if (path != artworkPath) return@launch
            onArrival(loaded)
        }
    }

    /** A load for the current path landed (see [ArtworkSwap.arrival]). */
    private fun onArrival(loaded: ArtworkBitmaps.Loaded<ArtworkBitmaps.Entry>?) {
        val next = loaded?.value
        val inGrace = graceActive
        cancelGrace()
        val canAnimate = isShown && animatorsEnabled(context)
        when (ArtworkSwap.arrival(next != null, next === entry, inGrace, entry != null, loaded?.cached == true, canAnimate)) {
            ArtworkSwap.Arrival.CLEAR -> setEntry(null, fade = false)
            ArtworkSwap.Arrival.KEEP -> Unit
            ArtworkSwap.Arrival.CROSSFADE -> {
                val under = if (ArtworkSwap.outgoingIsCurrent(artAlpha, outgoingEntry != null)) entry else outgoingEntry
                setEntry(next, fade = true, under = under)
            }
            // A cover decoded now fades in over the fallback; a cache hit simply appears.
            ArtworkSwap.Arrival.FADE_IN -> setEntry(next, fade = true)
            ArtworkSwap.Arrival.APPEAR -> setEntry(next, fade = false)
        }
    }

    private fun cancelGrace() {
        graceActive = false
        removeCallbacks(graceClear)
    }

    /** Shows e (fading in over under, else over the fallback, when fade); null clears every cover. */
    private fun setEntry(e: ArtworkBitmaps.Entry?, fade: Boolean, under: ArtworkBitmaps.Entry? = null) {
        fadeAnimator?.cancel()
        fadeAnimator = null
        if (e == null) cancelGrace()
        entry = e
        outgoingEntry = under?.takeIf { e != null && fade && isShown && it !== e }
        painter.coversChanged()
        if (e == null || !fade || !isShown) {
            artAlpha = 1f
            invalidate()
            return
        }
        artAlpha = 0f
        fadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ArtworkFrameSpec.FADE_IN_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                artAlpha = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (fadeAnimator !== animation) return
                    fadeAnimator = null
                    // The crossfade is over: the outgoing cover is no longer drawn or held.
                    if (outgoingEntry != null) {
                        outgoingEntry = null
                        painter.coversChanged()
                        invalidate()
                    }
                }
            })
            start()
        }
    }

    // ---- layout & drawing ----------------------------------------------------------------------------------

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            MyGoIconSpec.measure(desiredPx, MeasureSpec.getMode(widthMeasureSpec), MeasureSpec.getSize(widthMeasureSpec)),
            MyGoIconSpec.measure(desiredPx, MeasureSpec.getMode(heightMeasureSpec), MeasureSpec.getSize(heightMeasureSpec)),
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        painter.markDirty()
        invalidateOutline()
        // A new side may need a sharper (or smaller) decode.
        val side = ArtworkFrameSpec.decodeSidePx(max(w, h))
        if (artworkPath.isNotBlank() && requestedSide != side) requestArtwork(keepCurrent = true)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val r = ArtworkFrameSpec.cornerPx(dp(drawnCornerDp), w, h)
        painter.draw(canvas, w, h, r, entry?.bitmap, outgoingEntry?.bitmap, artAlpha, monogram, density)
    }

    // ---- lifecycle ------------------------------------------------------------------------------------------

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (cornerAnimator == null) snapCorner()
        updateGlow(animate = false)
        // Always re-validate on attach: a purge (sign-out, removal, clean reset) while
        // detached must not leave its cover on screen.
        if (artworkPath.isNotBlank()) requestArtwork(keepCurrent = true)
    }

    override fun onDetachedFromWindow() {
        job?.cancel()
        job = null
        // No held cover or crossfade survives the window: a re-attach re-validates from here.
        val wasGrace = graceActive
        cancelGrace()
        // A previous track's cover held for the new path never comes back on re-attach.
        if (!ArtworkSwap.keepOnDetach(wasGrace)) setEntry(null, fade = false)
        fadeAnimator?.cancel()
        fadeAnimator = null
        artAlpha = 1f
        if (outgoingEntry != null) {
            outgoingEntry = null
            painter.coversChanged()
        }
        // No animator outlives the window or leaves a half-morphed corner / glow.
        snapCorner()
        updateGlow(animate = false)
        super.onDetachedFromWindow()
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        // Density (display size) may have changed: land every morph, re-measure, re-tint the theme glow.
        snapCorner()
        glowAnimator?.cancel()
        glowAnimator = null
        updateGlow(animate = false)
        requestLayout()
        invalidate()
    }

    internal companion object {
        val springInterpolator = TimeInterpolator { ArtworkFrameSpec.springDamped(it) }

        /** Decoded covers shared by every frame: list thumbnails and a few heroes in their own tiers. */
        val cache: ArtworkTieredCache<ArtworkBitmaps.Entry> = Runtime.getRuntime().maxMemory().let { heap ->
            ArtworkTieredCache(ArtworkTieredCache.thumbMaxBytes(heap), ArtworkTieredCache.heroMaxBytes(heap)) {
                it.bitmap.allocationByteCount.toLong()
            }
        }

        fun trimMemory(aggressive: Boolean) {
            if (aggressive) cache.clearAll() else cache.trimForUiHidden()
        }

        fun cacheStats(): String = cache.statsSummary()
    }
}

internal class MyGoArtworkFrameImpl(events: MyGoArtworkFrameEvents) : MyGoArtworkFrame {
    private val root = ArtworkFrameView(events.context)
    override val view: View get() = root
    override fun setArtworkPath(value: String) = root.setArtworkPath(value)
    override fun setSeedKey(value: String) = root.setSeedKey(value)
    override fun setMonogram(value: String) = root.setMonogram(value)
    override fun setSizeDp(value: Double) = root.setSizeDp(value)
    override fun setCornerRadiusDp(value: Double) = root.setCornerRadiusDp(value)
    override fun setGlowColor(value: String) = root.setGlowColor(value)
    override fun setShowGlow(value: Boolean) = root.setShowGlow(value)
    override fun setDark(value: Boolean) = root.setDark(value)
    override fun setCornerMotionMs(value: Double) = root.setCornerMotionMs(value)
    override fun setVisualScale(value: Double) = root.setVisualScale(value)
}

package mygo_core.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.view.View
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import dev.asuka.AsukaScreen
import dev.asuka.AsukaStack
import mygo_core.R
import java.lang.ref.WeakReference
import kotlin.math.abs

/** Pure geometry helpers for symmetrical full-width horizontal stack transitions. */
internal object StackMotionMath {
    const val PUSH_DURATION_MS = 320L
    const val POP_DURATION_MS = 280L
    const val BAR_PUSH_MS = 240L
    const val BAR_POP_MS = 220L
    const val ENTER_FRACTION = 1.0f
    const val PARALLAX_FRACTION = 0.22f
    const val EXIT_FRACTION = 1.0f
    const val BAR_SHIFT_DP = 18f

    /** Incoming push offset: from the trailing edge (+100% LTR, -100% RTL). */
    fun pushEnterStartX(width: Float, rtl: Boolean): Float {
        if (width <= 0f) return 0f
        val dx = width * ENTER_FRACTION
        return if (rtl) -dx else dx
    }

    /** Outgoing push / incoming pop parallax offset (-22% LTR, +22% RTL). */
    fun parallaxOffsetX(width: Float, rtl: Boolean): Float {
        if (width <= 0f) return 0f
        val dx = width * PARALLAX_FRACTION
        return if (rtl) dx else -dx
    }

    /** Outgoing pop target offset (+100% LTR, -100% RTL). */
    fun popExitEndX(width: Float, rtl: Boolean): Float {
        if (width <= 0f) return 0f
        val dx = width * EXIT_FRACTION
        return if (rtl) -dx else dx
    }

    /** Toolbar child subtle entry offset in px, aligned with push/pop direction. */
    fun barShiftPx(density: Float, push: Boolean, rtl: Boolean): Float {
        val px = BAR_SHIFT_DP * maxOf(0.5f, density)
        val forward = if (push) px else -px
        return if (rtl) -forward else forward
    }

    /** True only during Android 14+ predictive-back drag (Asuka scales the screen down strictly < 0.99). */
    fun isPredictiveBackDrag(scaleX: Float): Boolean = scaleX < 0.99f

    /** Target exit scale for a predictive-back commit: never zooms back up past current drag scale. */
    fun predictiveBackEndScale(currentScale: Float): Float = minOf(currentScale.coerceIn(0.5f, 1f), 0.94f)
}

/**
 * Enhances [AsukaStack] push and pop animations into a cohesive, symmetrical full-width
 * horizontal slide closed loop (+100% incoming / -22% under-page parallax on push and
 * normal pop, seamless continuation on Android 14+ predictive back, plus synchronized
 * toolbar item transitions). Stored directly on each stack via view tag so recreated
 * Activities are never retained by a process-wide map.
 */
object StackMotion {
    private val emphasized by lazy { PathInterpolator(0.2f, 0f, 0f, 1f) }

    fun attach(stack: AsukaStack) {
        if (stack.getTag(R.id.mygo_stack_motion_tag) is Observer) return
        val obs = Observer(stack)
        stack.setTag(R.id.mygo_stack_motion_tag, obs)
        obs.install()
    }

    private class Observer(stack: AsukaStack) : ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
        private val stackRef = WeakReference(stack)
        private var lastSize = stack.screens.size
        private var lastTopRef: WeakReference<View>? = stack.top?.view?.let { WeakReference(it) }
        private var activeDying: View? = null
        private var installed = false

        fun install() {
            if (installed) return
            val stack = stackRef.get() ?: return
            installed = true
            stack.addOnAttachStateChangeListener(this)
            if (stack.isAttachedToWindow) stack.viewTreeObserver.addOnPreDrawListener(this)
        }

        override fun onViewAttachedToWindow(v: View) {
            v.viewTreeObserver.removeOnPreDrawListener(this)
            v.viewTreeObserver.addOnPreDrawListener(this)
        }

        override fun onViewDetachedFromWindow(v: View) {
            v.viewTreeObserver.removeOnPreDrawListener(this)
            finishDyingNow()
        }

        private fun stopViewAnim(v: View) {
            v.animate().setListener(null).withEndAction(null).cancel()
        }

        private fun finishDyingNow() {
            val dying = activeDying ?: return
            activeDying = null
            stopViewAnim(dying)
            val stack = stackRef.get()
            if (stack != null && dying.parent === stack) stack.removeView(dying)
        }

        private fun usesZoom(v: View?): Boolean = (v as? AsukaScreen)?.zoomFrom?.isNotEmpty() == true

        override fun onPreDraw(): Boolean {
            val stack = stackRef.get() ?: return true
            val curSize = stack.screens.size
            val curTop = stack.top?.view
            val prevSize = lastSize
            val prevTop = lastTopRef?.get()
            if (curSize == prevSize && curTop === prevTop) return true
            lastSize = curSize
            lastTopRef = curTop?.let { WeakReference(it) }

            val w = stack.width.toFloat()
            if (w <= 0f || stack.instant || !animatorsEnabled(stack.context)) return true
            if (prevTop == null || curTop == null || prevTop === curTop) return true
            if (usesZoom(curTop) || usesZoom(prevTop)) return true

            val rtl = stack.layoutDirection == View.LAYOUT_DIRECTION_RTL
            if (curSize > prevSize) {
                runPush(stack, curTop, prevTop, w, rtl)
            } else if (curSize < prevSize && prevTop.parent === stack) {
                runPop(stack, curTop, prevTop, w, rtl)
            }
            return true
        }

        private fun animateToolbar(stack: AsukaStack, push: Boolean, rtl: Boolean) {
            val bar = stack.bar
            if (bar.visibility != View.VISIBLE) return
            val shift = StackMotionMath.barShiftPx(bar.resources.displayMetrics.density, push, rtl)
            val dur = if (push) StackMotionMath.BAR_PUSH_MS else StackMotionMath.BAR_POP_MS
            for (i in 0 until bar.childCount) {
                val child = bar.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                stopViewAnim(child)
                child.translationX = shift
                child.alpha = 0f
                child.animate()
                    .translationX(0f)
                    .alpha(1f)
                    .setDuration(dur)
                    .setInterpolator(emphasized)
                    .start()
            }
        }

        private fun runPush(stack: AsukaStack, incoming: View, outgoing: View, w: Float, rtl: Boolean) {
            finishDyingNow()
            stopViewAnim(incoming)
            stopViewAnim(outgoing)
            incoming.visibility = View.VISIBLE
            incoming.scaleX = 1f
            incoming.scaleY = 1f
            incoming.alpha = 1f
            incoming.translationX = StackMotionMath.pushEnterStartX(w, rtl)
            incoming.animate()
                .translationX(0f)
                .setDuration(StackMotionMath.PUSH_DURATION_MS)
                .setInterpolator(emphasized)
                .start()

            outgoing.visibility = View.VISIBLE
            outgoing.scaleX = 1f
            outgoing.scaleY = 1f
            outgoing.translationX = 0f
            outgoing.alpha = 1f
            var cancelled = false
            outgoing.animate()
                .translationX(StackMotionMath.parallaxOffsetX(w, rtl))
                .alpha(0.55f)
                .setDuration(StackMotionMath.PUSH_DURATION_MS)
                .setInterpolator(emphasized)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) { cancelled = true }
                    override fun onAnimationEnd(animation: Animator) {
                        outgoing.animate().setListener(null)
                        if (cancelled) return
                        if (stack.top?.view !== outgoing) {
                            outgoing.visibility = View.INVISIBLE
                        }
                        outgoing.translationX = 0f
                        outgoing.alpha = 1f
                    }
                })
                .start()
            animateToolbar(stack, push = true, rtl = rtl)
        }

        private fun runPop(stack: AsukaStack, returning: View, exiting: View, w: Float, rtl: Boolean) {
            if (activeDying !== exiting) finishDyingNow()
            activeDying = exiting
            val predictive = StackMotionMath.isPredictiveBackDrag(exiting.scaleX)
            val dragX = exiting.translationX
            val dragScale = exiting.scaleX
            stopViewAnim(returning)
            stopViewAnim(exiting)

            val endX = StackMotionMath.popExitEndX(w, rtl)
            val targetX = if (predictive && dragX < 0f && !rtl) -abs(endX) else endX
            val endScale = if (predictive) StackMotionMath.predictiveBackEndScale(dragScale) else 1f
            var exitCancelled = false
            exiting.animate()
                .translationX(targetX)
                .alpha(if (predictive) 0f else 1f)
                .scaleX(endScale)
                .scaleY(endScale)
                .setDuration(StackMotionMath.POP_DURATION_MS)
                .setInterpolator(emphasized)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) { exitCancelled = true }
                    override fun onAnimationEnd(animation: Animator) {
                        exiting.animate().setListener(null)
                        if (activeDying === exiting) activeDying = null
                        if (!exitCancelled && exiting.parent === stack) stack.removeView(exiting)
                    }
                })
                .start()

            returning.visibility = View.VISIBLE
            returning.scaleX = 1f
            returning.scaleY = 1f
            if (!predictive) {
                // Normal button/tap back: returning page glides smoothly from -22% parallax.
                // Predictive back already positioned returning at 0 / alpha 1 during drag; continue smoothly.
                returning.translationX = StackMotionMath.parallaxOffsetX(w, rtl)
                returning.alpha = 0.55f
            }
            var retCancelled = false
            returning.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(StackMotionMath.POP_DURATION_MS)
                .setInterpolator(emphasized)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) { retCancelled = true }
                    override fun onAnimationEnd(animation: Animator) {
                        returning.animate().setListener(null)
                        if (retCancelled) return
                        returning.translationX = 0f
                        returning.alpha = 1f
                    }
                })
                .start()
            animateToolbar(stack, push = false, rtl = rtl)
        }
    }
}

package mygo_core.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import android.view.accessibility.AccessibilityManager
import dev.asuka.AsukaDisplay
import mygo_core.MyGoWindowStage
import mygo_core.MyGoWindowStageEvents

/**
 * An invisible marker that makes its window a stage while it is really what the listener looks at
 * (attached, every ancestor shown, its window focused): the system bars hide, coming back for a moment on
 * an edge swipe, and the screen stays on while [keepScreenOn] asks. A sheet or another app takes the focus,
 * Settings hides it, leaving the stage detaches it: each gives both back.
 */
@SuppressLint("ViewConstructor")
internal class WindowStageView(context: Context, private val events: MyGoWindowStageEvents) : View(context) {
    private var immersive = false
    private var wantsScreenOn = false
    private var applied = false
    /** Not isAttachedToWindow: that is still true inside onDetachedFromWindow. */
    private var attached = false
    private val accessibility = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    private var readerReported = false
    private val onTouchExploration = AccessibilityManager.TouchExplorationStateChangeListener(::reportReader)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setImmersive(v: Boolean) {
        immersive = v
        sync()
    }

    fun setWantsScreenOn(v: Boolean) {
        wantsScreenOn = v
        sync()
    }

    private fun sync() {
        val front = attached && hasWindowFocus() && isShown
        keepScreenOn = front && wantsScreenOn
        val want = front && immersive
        if (want == applied) return
        applied = want
        // Through the host's own display settings: it re-applies them on its passes, which would undo bars hidden here.
        AsukaDisplay.hideStatus = want
        AsukaDisplay.hideNavigation = want
        AsukaDisplay.applyNow()
    }

    private fun reportReader(on: Boolean) {
        if (on == readerReported) return
        readerReported = on
        events.screenReaderChange(on)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        sync()
        accessibility?.addTouchExplorationStateChangeListener(onTouchExploration)
        reportReader(accessibility?.isTouchExplorationEnabled == true)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        attached = false
        accessibility?.removeTouchExplorationStateChangeListener(onTouchExploration)
        sync()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        sync()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        sync()
    }
}

internal class MyGoWindowStageImpl(events: MyGoWindowStageEvents) : MyGoWindowStage {
    private val root = WindowStageView(events.context, events)
    override val view: View get() = root
    override fun setImmersive(value: Boolean) = root.setImmersive(value)
    override fun setKeepScreenOn(value: Boolean) = root.setWantsScreenOn(value)
}

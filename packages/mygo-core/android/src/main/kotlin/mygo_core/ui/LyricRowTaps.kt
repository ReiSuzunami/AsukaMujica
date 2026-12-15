package mygo_core.ui

import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs

/**
 * A lyric row's pointer taps: anywhere on the row, no press at all, just [onTap];
 * held still, [onLongPress]. Moving past the touch slop (a drag, a horizontal
 * swipe) or a second finger drops both, and a parent that takes the gesture
 * cancels it. Each is told whether it began on the row's translation.
 */
internal class LyricRowTaps(private val row: View, private val splitY: () -> Float) {
    /** A pointer tap anywhere on the row (whether on its translation): no ripple, no click. */
    var onTap: ((translation: Boolean) -> Unit)? = null
    /** A pointer long press (held still): true when it was taken (a haptic, and the tap is dropped). */
    var onLongPress: ((translation: Boolean) -> Boolean)? = null
    private val longPress = Runnable {
        if (tracking && onLongPress?.invoke(downOnTranslation) == true) {
            tracking = false
            row.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }
    private val touchSlop = ViewConfiguration.get(row.context).scaledTouchSlop
    /** Screen coordinates: a row moving under a still finger (a cascade wave) is not a drag. */
    private var downRawX = 0f
    private var downRawY = 0f
    private var tracking = false
    private var downOnTranslation = false

    fun cancelLongPress() {
        row.removeCallbacks(longPress)
    }

    fun onTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                downOnTranslation = event.y >= splitY()
                tracking = true
                row.removeCallbacks(longPress)
                if (onLongPress != null) row.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> {
                if (tracking && (abs(event.rawX - downRawX) > touchSlop || abs(event.rawY - downRawY) > touchSlop)) {
                    tracking = false
                    row.removeCallbacks(longPress)
                }
            }
            MotionEvent.ACTION_UP -> {
                row.removeCallbacks(longPress)
                if (tracking) onTap?.invoke(downOnTranslation)
                tracking = false
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                tracking = false
                row.removeCallbacks(longPress)
            }
        }
    }
}

package mygo_core.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel

/**
 * The lyrics' "back to current" pill: shown while the listener browses,
 * sliding in and out (instantly under reduce motion or while hidden).
 */
internal class LyricsBackChip(context: Context, private val dp: (Float) -> Float) {
    val view = TextView(context)
    private val shape = MaterialShapeDrawable(ShapeAppearanceModel.builder().setAllCornerSizes(ShapeAppearanceModel.PILL).build())

    init {
        view.background = shape
        view.gravity = Gravity.CENTER
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        view.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        view.setPadding(dp(20f).toInt(), 0, dp(20f).toInt(), 0)
        view.minHeight = dp(48f).toInt()
        view.elevation = dp(3f)
        view.text = DEFAULT_BACK_LABEL
        view.visibility = View.GONE
        view.isClickable = true
        view.isFocusable = true
    }

    /** Sliding out (still visible until its animation ends). */
    val isHiding: Boolean get() = view.tag == HIDING

    fun setLabel(v: String) {
        view.text = v
        view.contentDescription = v
    }

    fun setColors(bg: Int, fg: Int) {
        shape.fillColor = ColorStateList.valueOf(bg)
        view.setTextColor(fg)
    }

    /** instant: no slide (reduce motion, or nothing on screen to animate). */
    fun setVisible(show: Boolean, instant: Boolean) {
        val visible = view.isVisible && view.tag != HIDING
        if (show == visible) return
        view.animate().cancel()
        if (instant) {
            view.tag = null
            view.alpha = 1f
            view.translationY = 0f
            view.isVisible = show
            return
        }
        if (show) {
            view.tag = null
            view.visibility = View.VISIBLE
            view.alpha = 0f
            view.translationY = dp(12f)
            view.animate().alpha(1f).translationY(0f).setDuration(150L).start()
        } else {
            view.tag = HIDING
            view.animate().alpha(0f).translationY(dp(12f)).setDuration(150L).withEndAction {
                view.visibility = View.GONE
                view.tag = null
            }.start()
        }
    }

    /** Hidden while animating: the chip jumps to where its animation was headed. */
    fun settle() {
        if (view.tag == HIDING) {
            hideNow()
        } else {
            view.animate().cancel()
            view.alpha = 1f
            view.translationY = 0f
        }
    }

    fun hideNow() {
        view.animate().cancel()
        view.visibility = View.GONE
        view.tag = null
        view.alpha = 1f
        view.translationY = 0f
    }

    private companion object {
        val HIDING = Any()
        /** The prop's own default ("Current"), until Asuka sets the localized label. */
        const val DEFAULT_BACK_LABEL = "Current"
    }
}

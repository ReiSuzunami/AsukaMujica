package mygo_core.ui

import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.color.MaterialColors
import com.google.android.material.snackbar.Snackbar
import dev.asuka.AsukaOverlay
import kotlin.math.roundToInt
import mygo_core.R

/**
 * The one look and place of every Snackbar (Asuka's `snackbar(...)`), wherever its window is: the
 * activity's overlay, above the bottom chrome, or a bottom sheet's own window, above the sheet.
 * [WindowPolish] hands it every view added to a window it guards.
 */
internal object SnackbarPolish {
    /** Topmost visible modal AsukaOverlay in [rootFrame] currently covering the root tabs, or null. */
    private fun topmostModalOverlay(rootFrame: ViewGroup): AsukaOverlay? {
        for (i in rootFrame.childCount - 1 downTo 0) {
            val child = rootFrame.getChildAt(i)
            if (child is AsukaOverlay && child.modal && child.visibility == View.VISIBLE && child.childCount > 0) return child
        }
        return null
    }

    /** Window Y of the highest visible bottom chrome (BottomNavigationView or 48dp MiniPlayer/CompactTransport). */
    private fun visibleBottomChromeTopPx(root: View, skipOverlays: Boolean): Pair<Int?, Int?> {
        var navTop: Int? = null
        var miniTop: Int? = null
        val loc = IntArray(2)
        val maxCompactPlayPx = (56f * root.resources.displayMetrics.density).roundToInt()
        fun visit(v: View) {
            if (v.visibility != View.VISIBLE || v.alpha == 0f || !v.isShown || (skipOverlays && v is AsukaOverlay)) return
            if (v is BottomNavigationView && v.height > 0) {
                v.getLocationInWindow(loc)
                if (navTop == null || loc[1] < navTop!!) navTop = loc[1]
                return
            }
            if (v is PlayButtonView && v.height in 1..maxCompactPlayPx) {
                // 48dp PlayButtonView belongs to root MiniPlayer or Queue/Comments CompactTransport (8dp top padding).
                v.getLocationInWindow(loc)
                val pillTop = loc[1] - (8f * v.resources.displayMetrics.density).roundToInt()
                if (miniTop == null || pillTop < miniTop!!) miniTop = pillTop
                return
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) visit(v.getChildAt(i))
            }
        }
        visit(root)
        return navTop to miniTop
    }

    /** Styles every Material Snackbar into a floating 16dp rounded card harmonized with the live Monet theme. */
    @Suppress("RestrictedApi")
    fun apply(view: View) {
        if (view !is Snackbar.SnackbarLayout) return
        val ctx = ThemePalette.themedFor(view)
        val dark = ThemePalette.isDark(ctx)
        val styleKey = if (dark) 2 else 1
        val prevTag = view.getTag(R.id.mygo_snackbar_styled_tag)
        if (prevTag == styleKey) return
        view.setTag(R.id.mygo_snackbar_styled_tag, styleKey)

        val d = maxOf(0.5f, view.resources.displayMetrics.density)
        val (radiusPx, sideMargin, baseBottomMargin) = WindowPolish.snackbarMetricsPx(d)
        val bg: Int
        val fg: Int
        val actionColor: Int
        val strokeColor: Int
        if (dark) {
            bg = ThemePalette.color(ctx, ThemePalette.Role.SC_HIGHEST)
            fg = ThemePalette.color(ctx, ThemePalette.Role.ON_SURFACE)
            actionColor = ThemePalette.color(ctx, ThemePalette.Role.PRIMARY)
            strokeColor = ColorUtils.setAlphaComponent(ThemePalette.color(ctx, ThemePalette.Role.OUTLINE_VARIANT), 115)
        } else {
            bg = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorSurfaceInverse, 0xFF2B2930.toInt())
            fg = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOnSurfaceInverse, 0xFFF5EFF7.toInt())
            actionColor = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorPrimaryInverse, 0xFFD0BCFF.toInt())
            strokeColor = 0
        }
        fun pinMargins() {
            val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
            val overlay = view.parent as? ViewGroup
            val rootFrame = overlay?.parent as? ViewGroup
            val targetBottom = if (overlay != null && rootFrame != null && overlay.tag == "asuka.snackbar") {
                val loc = IntArray(2)
                overlay.getLocationInWindow(loc)
                val usableBottom = loc[1] + overlay.height - overlay.paddingBottom
                val topModal = topmostModalOverlay(rootFrame)
                val (navTop, miniTop) = if (topModal != null) visibleBottomChromeTopPx(topModal, skipOverlays = false) else visibleBottomChromeTopPx(rootFrame, skipOverlays = true)
                WindowPolish.snackbarBottomMarginPx(baseBottomMargin, topModal != null && miniTop == null, usableBottom, navTop, miniTop)
            } else {
                val sheet = overlay?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                if (sheet == null) baseBottomMargin else WindowPolish.sheetSnackbarBottomMarginPx(
                    baseBottomMargin, overlay.height - overlay.paddingBottom, sheet.top, view.height,
                    ViewCompat.getRootWindowInsets(view)?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())?.top ?: 0,
                )
            }
            if (lp.leftMargin != sideMargin || lp.rightMargin != sideMargin || lp.bottomMargin != targetBottom) {
                // Mutate in place (never setLayoutParams) so Material's SnackbarBaseLayout does not
                // capture an anchor-inflated margin into originalMargins and double-count it.
                lp.leftMargin = sideMargin
                lp.rightMargin = sideMargin
                lp.bottomMargin = targetBottom
                view.requestLayout()
            }
        }
        fun applyVisuals() {
            view.backgroundTintList = null
            view.background = GradientDrawable().apply {
                cornerRadius = radiusPx
                setColor(bg)
                if (strokeColor != 0) setStroke((0.8f * d).roundToInt().coerceAtLeast(1), strokeColor)
            }
            view.clipToOutline = true
            view.elevation = 8f * d
            view.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.apply {
                setTextColor(fg)
                textSize = 14f
                maxLines = 3
            }
            view.findViewById<Button>(com.google.android.material.R.id.snackbar_action)?.apply {
                setTextColor(actionColor)
                textSize = 14f
            }
            pinMargins()
        }
        applyVisuals()
        if (prevTag == null) {
            view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> pinMargins() }
        }
        view.post { if (view.isAttachedToWindow) applyVisuals() }
    }
}

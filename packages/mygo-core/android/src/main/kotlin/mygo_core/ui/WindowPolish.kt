package mygo_core.ui

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.WindowCompat
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import com.google.android.material.navigation.NavigationBarView
import com.google.android.material.snackbar.Snackbar
import dev.asuka.AsukaModules
import dev.asuka.AsukaOverlay
import dev.asuka.AsukaStack
import dev.asuka.AsukaTabs
import mygo_core.R
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Window-level polish Asuka's activity doesn't do itself:
 *
 * - Android 12+ (Monet): every activity's own theme gets the dynamic colors
 *   (before it is created where the platform tells us, API 29+, and at once
 *   for the activity already running), so native PopupMenus and platform
 *   dialogs match the app instead of the baseline #6750A4 purple;
 * - Android 7.0–8.0 (API 24–26): androidx's edge-to-edge leaves a
 *   semi-transparent scrim behind three-button navigation (muddy over the
 *   app's surfaces), so the navigation bar is made opaque black (its icons
 *   light) on every created / resumed activity, after every in-place
 *   configuration change (rotation, dark/light: the activity re-applies its
 *   edge-to-edge styling then) and on [polishWindow];
 * - horizontal scrollers never show scrollbars: one pass over each
 *   activity's decor, then a stateless hierarchy listener on every container
 *   disables the scrollbar of any scroller the moment it (or a subtree
 *   holding one) is added, lazily built tabs included, with no per-layout
 *   tree walks; [polishWindow] does a pass;
 * - compact bottom navigation bars keep standard Material 3 vertical
 *   breathing room (80dp minHeight, 12dp top / 16dp bottom item padding) so
 *   labels stay clear of the bottom screen edge when gesture hints are hidden;
 * - diagonal swipes on carousels inside vertical lists stay horizontal
 *   ([HorizontalScrollPriority], wrapped once per activity window);
 * - tabs slide directionally on bar taps and follow horizontal swipes on a
 *   tab's root page ([TabPager], wrapped outside the former);
 * - whether any activity is started ([AppVisibility]: the playback position
 *   ticker publishes only while the app is on screen).
 *
 * The current activity and its window are only ever read on the main thread.
 */
object WindowPolish {
    /** Whether sdkInt's navigation bar needs the opaque black bar (before Android 8.1, API 27). */
    fun shouldForceOpaqueNavBar(sdkInt: Int): Boolean = sdkInt < Build.VERSION_CODES.O_MR1

    /** Whether an activity's theme takes Monet: Android 12+ (API 31) with dynamic colors available. */
    fun shouldApplyDynamicColors(sdkInt: Int, dynamicColorAvailable: Boolean): Boolean = sdkInt >= 31 && dynamicColorAvailable

    /** Material 3 compact bottom navigation bar metrics (minHeight, itemPaddingTop, itemPaddingBottom) in px. */
    internal fun bottomNavMetricsPx(density: Float): Triple<Int, Int, Int> {
        val d = maxOf(0.5f, density)
        return Triple((80f * d).roundToInt(), (12f * d).roundToInt(), (16f * d).roundToInt())
    }

    /** Expressive floating snackbar metrics (cornerRadiusPx, horizontalMarginPx, bottomMarginPx). */
    internal fun snackbarMetricsPx(density: Float): Triple<Float, Int, Int> {
        val d = maxOf(0.5f, density)
        return Triple(16f * d, (16f * d).roundToInt(), (16f * d).roundToInt())
    }

    /**
     * Target bottom margin for an overlay-hosted Snackbar:
     * - Modal AsukaOverlay covering root tabs -> sit `baseBottomMarginPx` above safe/IME padding.
     * - Root tabs -> lift above the highest visible bottom chrome (`miniPlayerTopPx` if a MiniPlayer
     *   is visible, else `bottomNavTopPx`), clamping to 0 when the IME already sits above it.
     */
    internal fun snackbarBottomMarginPx(
        baseBottomMarginPx: Int,
        coveredByModalOverlay: Boolean,
        overlayUsableBottomPx: Int,
        bottomNavTopPx: Int?,
        miniPlayerTopPx: Int? = null,
    ): Int {
        if (coveredByModalOverlay) return baseBottomMarginPx
        val anchorTop = listOfNotNull(bottomNavTopPx, miniPlayerTopPx).minOrNull()
            ?: return baseBottomMarginPx
        return baseBottomMarginPx + (overlayUsableBottomPx - anchorTop).coerceAtLeast(0)
    }

    private var installed = false
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private const val THEME_FADE_TAG = "mygo_theme_fade_overlay"
    private const val THEME_FADE_HOLD_MS = 56L
    private const val THEME_FADE_DURATION_MS = 260L
    private val emphasizedDecelerate by lazy { PathInterpolator(0.2f, 0f, 0f, 1f) }
    /** The activities whose decor is guarded (main thread only; weak keys, removed on destroy). */
    private val guarded = WeakHashMap<Activity, Boolean>()

    /**
     * Shared by every guarded container: it holds no reference (no activity
     * can leak through it) and only looks at the subtree just added.
     */
    private val hierarchyGuard = object : ViewGroup.OnHierarchyChangeListener {
        override fun onChildViewAdded(parent: View, child: View) = guardSubtree(child)
        override fun onChildViewRemoved(parent: View, child: View) = Unit
    }

    private val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
            applyDynamicColors(activity)
            applyPopupMenuTheme(activity)
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) applyPopupMenuTheme(activity)
            applyNavBarPolish(activity)
        }

        override fun onActivityResumed(activity: Activity) {
            applyNavBarPolish(activity)
            attachScrollbarGuard(activity)
            HorizontalScrollPriority.attachToActivity(activity)
            TabPager.attachToActivity(activity)
        }

        override fun onActivityStarted(activity: Activity) = AppVisibility.onStarted(activity)
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = AppVisibility.onStopped(activity)
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            AppVisibility.onDestroyed(activity)
            detachScrollbarGuard(activity)
            HorizontalScrollPriority.detachFromActivity(activity)
            TabPager.detachFromActivity(activity)
        }
    }

    /** In-place configuration changes and Android 14+ memory trim callbacks. */
    private val configCallbacks = object : ComponentCallbacks2 {
        override fun onConfigurationChanged(newConfig: Configuration) {
            if (!shouldForceOpaqueNavBar(Build.VERSION.SDK_INT)) return
            main.post { AsukaModules.activity?.let { applyNavBarPolish(it) } }
        }

        override fun onTrimMemory(level: Int) = MemoryTrimCoordinator.onTrimMemory(level)

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = MemoryTrimCoordinator.onLowMemory()
    }

    /** Registers the lifecycle callbacks once; a no-op before the host starts. */
    fun install() {
        val app = try {
            AsukaModules.context.applicationContext as? Application
        } catch (_: IllegalStateException) {
            null
        } ?: return
        synchronized(this) {
            if (installed) return
            installed = true
        }
        app.registerActivityLifecycleCallbacks(callbacks)
        app.registerComponentCallbacks(configCallbacks)
        MemoryTrimCoordinator.install()
        main.post {
            // The activity already running was created (and started) before we could hook it.
            AppVisibility.startTracking(AsukaModules.activity)
            val activity = AsukaModules.activity ?: return@post
            applyDynamicColors(activity)
            applyPopupMenuTheme(activity)
            applyNavBarPolish(activity)
            attachScrollbarGuard(activity)
            HorizontalScrollPriority.attachToActivity(activity)
            TabPager.attachToActivity(activity)
        }
    }

    /** Monet on activity's own theme (Android 12+; the app's `dynamicColor = true`). */
    private fun applyDynamicColors(activity: Activity) {
        if (!shouldApplyDynamicColors(Build.VERSION.SDK_INT, DynamicColors.isDynamicColorAvailable())) return
        DynamicColors.applyToActivityIfAvailable(activity)
    }

    /** Rounds native PopupMenu / ListPopupWindow surfaces to Material 3 Expressive 16dp corners. */
    private fun applyPopupMenuTheme(activity: Activity) {
        activity.theme?.applyStyle(R.style.ThemeOverlay_MyGo_RoundedPopupMenu, true)
    }

    /**
     * Captures the current window frame onto a transient full-decor overlay before a
     * light/dark color-scheme change, then crossfades it out smoothly once the new theme
     * has drawn underneath. Safe to call from any thread; no-op when animations are disabled.
     */
    fun prepareThemeTransition() {
        val looper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return
        val scale = runCatching { ThemePalette.animatorDurationScale() }.getOrDefault(1.0)
        if (scale <= 0.0) return
        if (Looper.myLooper() == looper) {
            attachThemeFadeSnapshot(scale)
            return
        }
        val latch = CountDownLatch(1)
        main.post {
            try {
                attachThemeFadeSnapshot(scale)
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(80L, TimeUnit.MILLISECONDS) }
    }

    private fun attachThemeFadeSnapshot(durationScale: Double) {
        val activity = AsukaModules.activity ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        val decor = activity.window?.peekDecorView() as? ViewGroup ?: return
        val w = decor.width
        val h = decor.height
        if (w <= 0 || h <= 0) return

        // Cancel any previous in-flight crossfade before taking a clean snapshot.
        decor.findViewWithTag<View>(THEME_FADE_TAG)?.let { prev ->
            prev.animate().cancel()
            decor.removeView(prev)
        }

        val bitmap = runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull() ?: return
        val drawn = runCatching {
            val canvas = Canvas(bitmap)
            decor.draw(canvas)
            true
        }.getOrDefault(false)
        if (!drawn) {
            bitmap.recycle()
            return
        }

        val overlay = ImageView(activity).apply {
            tag = THEME_FADE_TAG
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_XY
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            elevation = 10_000f
            alpha = 1f
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    v.animate().cancel()
                    setImageDrawable(null)
                    if (!bitmap.isRecycled) bitmap.recycle()
                }
            })
        }
        decor.addView(
            overlay,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        val fadeDuration = (THEME_FADE_DURATION_MS * durationScale.coerceIn(0.25, 2.0)).toLong()
        overlay.postDelayed({
            if (!overlay.isAttachedToWindow) return@postDelayed
            overlay.animate()
                .alpha(0f)
                .setDuration(fadeDuration)
                .setInterpolator(emphasizedDecelerate)
                .withEndAction {
                    if (overlay.parent === decor) decor.removeView(overlay)
                }
                .start()
        }, THEME_FADE_HOLD_MS)
    }

    /**
     * Makes activity's navigation bar opaque black with light icons on API
     * 24–26, after the activity's own edge-to-edge styling (posted). Main thread only.
     */
    fun applyNavBarPolish(activity: Activity) {
        if (!shouldForceOpaqueNavBar(Build.VERSION.SDK_INT)) return
        val window = activity.window ?: return
        // Only an existing decor: making it early (onActivityCreated runs inside
        // super.onCreate) would freeze the window's features; onResume follows anyway.
        val decor = window.peekDecorView() ?: return
        decor.post {
            if (activity.isFinishing) return@post
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.BLACK
            // API 26 may have made its icons dark (a light app): they'd vanish on black.
            WindowCompat.getInsetsController(window, decor).isAppearanceLightNavigationBars = false
        }
    }

    /**
     * Guards activity's decor once: one walk now, after which every container
     * reports what is added to it (see [hierarchyGuard]). Main thread only.
     */
    private fun attachScrollbarGuard(activity: Activity) {
        if (guarded.containsKey(activity)) return
        val decor = activity.window?.peekDecorView() ?: return
        guarded[activity] = true
        guardSubtree(decor)
    }

    private fun detachScrollbarGuard(activity: Activity) {
        guarded.remove(activity)
    }

    /**
     * Disables view's (and its descendants') horizontal scrollbars and has
     * every container in it report later additions. Containers that use the
     * listener themselves (RadioGroup, ChipGroup, CoordinatorLayout) override
     * its setter as a pass-through, so their own bookkeeping stays intact;
     * Asuka's views and this package set none.
     */
    private fun guardSubtree(view: View) {
        hideHorizontalScrollbar(view)
        polishBottomNav(view)
        polishSnackbar(view)
        // Bar taps slide between tabs; a restyled / adapted tabs' new bar is re-hooked as it's added.
        if (view is AsukaStack) StackMotion.attach(view)
        if (view is AsukaTabs) TabPager.attachToTabs(view)
        else if (view is NavigationBarView) (view.parent as? AsukaTabs)?.let { TabPager.attachToTabs(it) }
        if (view is ViewGroup) {
            view.setOnHierarchyChangeListener(hierarchyGuard)
            for (i in 0 until view.childCount) guardSubtree(view.getChildAt(i))
        }
    }

    /**
     * The navigation bar polish, then one pass hiding horizontal scrollbars in
     * the current window; callable from any thread (the activity and its
     * window are looked up on the main thread).
     */
    fun polishWindow() {
        install()
        main.post {
            val activity = AsukaModules.activity ?: return@post
            applyNavBarPolish(activity)
            attachScrollbarGuard(activity)
            HorizontalScrollPriority.attachToActivity(activity)
            TabPager.attachToActivity(activity)
            val decor = activity.window?.peekDecorView() ?: return@post
            decor.post { guardSubtree(decor) }
        }
    }

    /** Disables only a scrollbar still enabled (a disabled one is left alone: no relayout, no allocation). */
    private fun hideHorizontalScrollbar(view: View) {
        if (view is HorizontalScrollView && view.isHorizontalScrollBarEnabled) view.isHorizontalScrollBarEnabled = false
    }

    /** Restores standard Material 3 80dp height and 12dp/16dp vertical item padding on compact BottomNavigationView. */
    private fun polishBottomNav(view: View) {
        if (view !is BottomNavigationView) return
        val (minH, padTop, padBottom) = bottomNavMetricsPx(view.resources.displayMetrics.density)
        if (view.minimumHeight != minH) view.minimumHeight = minH
        if (view.itemPaddingTop != padTop) view.itemPaddingTop = padTop
        if (view.itemPaddingBottom != padBottom) view.itemPaddingBottom = padBottom
    }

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
    private fun polishSnackbar(view: View) {
        if (view !is Snackbar.SnackbarLayout) return
        val ctx = ThemePalette.themedFor(view)
        val dark = ThemePalette.isDark(ctx)
        val styleKey = if (dark) 2 else 1
        val prevTag = view.getTag(R.id.mygo_snackbar_styled_tag)
        if (prevTag == styleKey) return
        view.setTag(R.id.mygo_snackbar_styled_tag, styleKey)

        val d = maxOf(0.5f, view.resources.displayMetrics.density)
        val (radiusPx, sideMargin, baseBottomMargin) = snackbarMetricsPx(d)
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
                snackbarBottomMarginPx(baseBottomMargin, topModal != null && miniTop == null, usableBottom, navTop, miniTop)
            } else {
                baseBottomMargin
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

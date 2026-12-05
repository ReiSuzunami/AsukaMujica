package mygo_core.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import dev.asuka.AsukaModules
import dev.asuka.AsukaRuntime
import java.io.File
import java.io.IOException
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mygo_core.AlbumPalette
import mygo_core.ThemeTokens
import mygo_core.runtime.BridgeCoordinator

/** The app shell's live color roles and the album palettes (see `MyGoHost.themeTokens` / `extractAlbumPalette`). */
object ThemePalette {
    private const val MAX_ARTWORK_BYTES = 32L * 1024 * 1024
    /** The decoded artwork's larger axis is subsampled to at most this. */
    const val SAMPLE_MAX_DIM_PX = 128
    /** Pixels a decoded artwork may have at most (its IntArray: 256 KiB). */
    const val MAX_DECODED_PIXELS = 65_536L
    private val cache = PaletteCache(32)

    /** The frame-0 Monet wrapper of one `rt.themed` (reused while that context is current). */
    private var earlyDynamic: Pair<Context, Context>? = null

    /**
     * Whether Asuka's themed Context still needs Monet applied by us: before
     * the runtime's first theme change (themeVersion 0, i.e. before the app's
     * `dynamicColor = true` accent reaches `AsukaRuntime.setAccent`) its
     * Context is the bare `Theme_Asuka` (#6750A4) while every later rebuild
     * is wrapped with DynamicColors. Afterwards the runtime's own Context is
     * already right (Monet, dark mode, locale, accent).
     */
    fun shouldApplyEarlyDynamicColors(themeVersion: Int, dynamicColorAvailable: Boolean): Boolean =
        themeVersion == 0 && dynamicColorAvailable

    /**
     * Asuka's current themed Context (it follows dark/light, Monet and locale
     * changes; on a cold start's frame 0 wrapped with Monet as the app's
     * `dynamicColor = true` will be), else the activity / application; null
     * before the host starts.
     */
    fun themedContext(): Context? {
        val app = try {
            AsukaModules.context
        } catch (_: IllegalStateException) {
            return null
        }
        // The runtime exists once the host has started, so this never creates one.
        return try {
            val rt = AsukaRuntime.get(app)
            val themed = rt.themed
            if (!shouldApplyEarlyDynamicColors(rt.themeVersion, DynamicColors.isDynamicColorAvailable())) return themed
            synchronized(this) {
                earlyDynamic?.takeIf { it.first === themed }?.second
                    ?: DynamicColors.wrapContextIfAvailable(themed).also { earlyDynamic = themed to it }
            }
        } catch (_: RuntimeException) {
            AsukaModules.activity ?: app
        }
    }

    /** The Context a native view resolves theme colors with (Asuka's latest, else its own). */
    fun themedFor(view: View): Context = themedContext() ?: view.context

    fun isDark(ctx: Context): Boolean =
        (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** Fallback roles (the `#7c3aed` accent's tonal scheme) for a Context without Material attributes. */
    internal object Fallback {
        val light = intArrayOf(
            0xFFFEF7FF.toInt(), 0xFFF8F1FA.toInt(), 0xFFF2ECF4.toInt(), 0xFFECE6EE.toInt(), 0xFFE6E0E9.toInt(),
            0xFF7C3AED.toInt(), 0xFFFFFFFF.toInt(), 0xFFEADDFF.toInt(), 0xFF25005A.toInt(),
            0xFFE8DEF8.toInt(), 0xFF1E192B.toInt(), 0xFF1D1B20.toInt(), 0xFF49454F.toInt(),
            0xFF7A757F.toInt(), 0xFFCAC4D0.toInt(), 0xFFBA1A1A.toInt(), 0xFFFFFFFF.toInt(),
            0xFFFFDAD6.toInt(), 0xFF410002.toInt(),
        )
        val dark = intArrayOf(
            0xFF141218.toInt(), 0xFF1D1B20.toInt(), 0xFF211F26.toInt(), 0xFF2B2930.toInt(), 0xFF36343B.toInt(),
            0xFFD2BBFF.toInt(), 0xFF3F008D.toInt(), 0xFF5B21B6.toInt(), 0xFFEADDFF.toInt(),
            0xFF4A4458.toInt(), 0xFFE8DEF8.toInt(), 0xFFE6E0E9.toInt(), 0xFFCAC4D0.toInt(),
            0xFF948F99.toInt(), 0xFF49454F.toInt(), 0xFFFFB4AB.toInt(), 0xFF690005.toInt(),
            0xFF93000A.toInt(), 0xFFFFDAD6.toInt(),
        )
    }

    /** The token order of [Fallback] and [resolveThemeTokens]. */
    private val tokenAttrs: IntArray by lazy {
        intArrayOf(
            com.google.android.material.R.attr.colorSurface,
            com.google.android.material.R.attr.colorSurfaceContainerLow,
            com.google.android.material.R.attr.colorSurfaceContainer,
            com.google.android.material.R.attr.colorSurfaceContainerHigh,
            com.google.android.material.R.attr.colorSurfaceContainerHighest,
            androidx.appcompat.R.attr.colorPrimary,
            com.google.android.material.R.attr.colorOnPrimary,
            com.google.android.material.R.attr.colorPrimaryContainer,
            com.google.android.material.R.attr.colorOnPrimaryContainer,
            com.google.android.material.R.attr.colorSecondaryContainer,
            com.google.android.material.R.attr.colorOnSecondaryContainer,
            com.google.android.material.R.attr.colorOnSurface,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            com.google.android.material.R.attr.colorOutline,
            com.google.android.material.R.attr.colorOutlineVariant,
            androidx.appcompat.R.attr.colorError,
            com.google.android.material.R.attr.colorOnError,
            com.google.android.material.R.attr.colorErrorContainer,
            com.google.android.material.R.attr.colorOnErrorContainer,
        )
    }

    /** Index of a role in [tokenAttrs] / [Fallback]. */
    enum class Role { SURFACE, SC_LOW, SC, SC_HIGH, SC_HIGHEST, PRIMARY, ON_PRIMARY, PRIMARY_CONTAINER, ON_PRIMARY_CONTAINER,
        SECONDARY_CONTAINER, ON_SECONDARY_CONTAINER, ON_SURFACE, ON_SURFACE_VARIANT, OUTLINE, OUTLINE_VARIANT,
        ERROR, ON_ERROR, ERROR_CONTAINER, ON_ERROR_CONTAINER }

    /** One role's live color in ctx (its fallback when the theme lacks it). */
    fun color(ctx: Context?, role: Role): Int {
        val dark = ctx?.let { isDark(it) } ?: false
        val fallback = (if (dark) Fallback.dark else Fallback.light)[role.ordinal]
        if (ctx == null) return fallback
        return MaterialColors.getColor(ctx, tokenAttrs[role.ordinal], fallback)
    }

    /** A read animator duration scale as reported: 0..10, 1 for a negative, NaN or infinite one. */
    fun normalizeDurationScale(raw: Float): Float =
        if (raw.isNaN() || raw.isInfinite() || raw < 0f) 1f else raw.coerceIn(0f, 10f)

    /**
     * The system animator duration scale (0 = animations off): the process's
     * own on API 33+, the global setting before (1 when unreadable).
     */
    fun animatorDurationScale(): Double {
        val raw = if (Build.VERSION.SDK_INT >= 33) {
            android.animation.ValueAnimator.getDurationScale()
        } else {
            runCatching {
                val ctx = themedContext() ?: AsukaModules.context
                android.provider.Settings.Global.getFloat(
                    ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f,
                )
            }.getOrDefault(1f)
        }
        return normalizeDurationScale(raw).toDouble()
    }

    fun resolveThemeTokens(): ThemeTokens {
        val ctx = themedContext()
        val v = Role.entries.map { ColorHex.rgb(color(ctx, it)) }
        return ThemeTokens(
            surface = v[0], surfaceContainerLow = v[1], surfaceContainer = v[2], surfaceContainerHigh = v[3],
            surfaceContainerHighest = v[4], primary = v[5], onPrimary = v[6], primaryContainer = v[7],
            onPrimaryContainer = v[8], secondaryContainer = v[9], onSecondaryContainer = v[10], onSurface = v[11],
            onSurfaceVariant = v[12], outline = v[13], outlineVariant = v[14], error = v[15], onError = v[16],
            errorContainer = v[17], onErrorContainer = v[18],
        )
    }

    /**
     * The roots a palette's artwork may come from: exactly where
     * `MyGoHost.resolveArtwork` answers from (the artwork cache under the
     * app's cacheDir, and installed plugins' own directories). A seam for JVM
     * tests; production never replaces it.
     */
    @Volatile internal var artworkRoots: () -> List<File> = { BridgeCoordinator.artworkRoots() }

    /**
     * The palette of a host-validated local artwork file: the neutral fallback
     * for a blank path, a file outside [artworkRoots], a missing / unreadable /
     * oversized / non-regular file, or one that doesn't decode within the pixel
     * budget. Cached (LRU 32) by (canonical path, mtime, dark).
     */
    suspend fun extractAlbumPalette(artworkPath: String, dark: Boolean): AlbumPalette = withContext(Dispatchers.Default) {
        try {
            val file = validArtwork(artworkPath, artworkRoots())
                ?: return@withContext AlbumColorMath.neutral(dark).toAlbumPalette()
            val key = PaletteCache.Key(file.path, file.lastModified(), dark)
            cache.get(key)?.let { return@withContext it }
            val pixels = decodePixels(file) ?: return@withContext AlbumColorMath.neutral(dark).toAlbumPalette()
            val palette = AlbumColorMath.fromPixels(pixels, dark).toAlbumPalette()
            cache.put(key, palette)
            palette
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            AlbumColorMath.neutral(dark).toAlbumPalette()
        } catch (_: OutOfMemoryError) {
            AlbumColorMath.neutral(dark).toAlbumPalette()
        }
    }

    /**
     * The canonical artwork file when it is strictly inside one of roots
     * (canonically: `..` and symlinks out are rejected) and a readable,
     * non-empty regular file of sane size; else null.
     */
    internal fun validArtwork(path: String, roots: List<File>): File? {
        if (path.isBlank() || path.indexOf('\u0000') >= 0) return null
        return try {
            val f = File(path).canonicalFile
            val inside = roots.any { root ->
                val base = try {
                    root.canonicalPath
                } catch (_: IOException) {
                    return@any false
                }
                f.path.startsWith(base + File.separator)
            }
            if (inside && f.isFile && f.canRead() && f.length() in 1..MAX_ARTWORK_BYTES) f else null
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /**
     * The power-of-two inSampleSize that brings the LARGER axis of a
     * width×height image to at most maxDim (decoders round up: ceil); 1 for
     * an image already within it, 0 for invalid dimensions.
     */
    fun computeSampleSize(width: Int, height: Int, maxDim: Int): Int {
        if (width <= 0 || height <= 0 || maxDim <= 0) return 0
        val larger = max(width, height).toLong()
        var sample = 1L
        while ((larger + sample - 1) / sample > maxDim && sample < (1L shl 30)) sample *= 2
        return sample.toInt()
    }

    /** Whether a width×height image decoded at sampleSize (rounded up) stays within maxPixels (Long math). */
    fun isWithinPixelBudget(width: Int, height: Int, sampleSize: Int, maxPixels: Long): Boolean {
        if (width <= 0 || height <= 0 || sampleSize <= 0) return false
        val w = (width.toLong() + sampleSize - 1) / sampleSize
        val h = (height.toLong() + sampleSize - 1) / sampleSize
        return w * h <= maxPixels
    }

    /** Power-of-two subsampling of the larger axis to [SAMPLE_MAX_DIM_PX], within [MAX_DECODED_PIXELS]; the bitmap recycled. */
    private fun decodePixels(file: File): IntArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val sample = computeSampleSize(bounds.outWidth, bounds.outHeight, SAMPLE_MAX_DIM_PX)
        if (sample <= 0 || !isWithinPixelBudget(bounds.outWidth, bounds.outHeight, sample, MAX_DECODED_PIXELS)) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = BitmapFactory.decodeFile(file.path, opts) ?: return null
        return try {
            val w = bmp.width
            val h = bmp.height
            // A decoder that ignored inSampleSize must not allocate past the budget either.
            if (w <= 0 || h <= 0 || w.toLong() * h.toLong() > MAX_DECODED_PIXELS) return null
            IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }
        } finally {
            bmp.recycle()
        }
    }
}

/**
 * API-tiered haptics (API 24–36). Constants are literal (the framework's
 * newer ones are inlined at compile time anyway) so the tiering is a pure,
 * tested function of the SDK level.
 */
object HapticBridge {
    private const val LONG_PRESS = 0
    private const val VIRTUAL_KEY = 1
    private const val CLOCK_TICK = 4
    private const val CONTEXT_CLICK = 6
    private const val CONFIRM = 16
    private const val REJECT = 17
    private const val GESTURE_THRESHOLD_ACTIVATE = 23
    private const val GESTURE_THRESHOLD_DEACTIVATE = 24
    private const val SEGMENT_TICK = 26
    private const val SEGMENT_FREQUENT_TICK = 27

    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** The HapticFeedbackConstants value for kind on sdkInt; -1 for an unknown kind. */
    fun resolveHapticConstant(kind: String, sdkInt: Int): Int = when (kind) {
        "confirm" -> if (sdkInt >= 30) CONFIRM else VIRTUAL_KEY
        "reject" -> if (sdkInt >= 30) REJECT else LONG_PRESS
        "thresholdActivate" -> if (sdkInt >= 34) GESTURE_THRESHOLD_ACTIVATE else CONTEXT_CLICK
        "thresholdDeactivate" -> if (sdkInt >= 34) GESTURE_THRESHOLD_DEACTIVATE else CLOCK_TICK
        "tick" -> if (sdkInt >= 34) SEGMENT_TICK else CLOCK_TICK
        "frequentTick" -> if (sdkInt >= 34) SEGMENT_FREQUENT_TICK else CLOCK_TICK
        else -> -1
    }

    /** Performs kind on view (honoring the user's touch-feedback setting). */
    fun trigger(view: View?, kind: String) {
        val constant = resolveHapticConstant(kind, Build.VERSION.SDK_INT)
        if (view == null || constant < 0) return
        view.performHapticFeedback(constant)
    }

    /** Performs kind on the current activity's window (main thread; a no-op without one). */
    fun triggerGlobal(kind: String) {
        val run = Runnable { trigger(AsukaModules.activity?.window?.decorView, kind) }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else main.post(run)
    }
}

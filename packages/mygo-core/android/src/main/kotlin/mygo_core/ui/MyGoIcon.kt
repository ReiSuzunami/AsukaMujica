package mygo_core.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import mygo_core.MyGoIcon
import mygo_core.MyGoIconEvents
import mygo_core.R

/** MyGoIcon's names, sizes and accessibility as plain JVM code. */
object MyGoIconSpec {
    const val DEFAULT_SIZE_DP = 24f

    /** The canonical icon names (each a `mygo_ic_<name>` drawable). */
    val NAMES: List<String> = listOf(
        "lyrics", "shuffle", "sequence", "repeat", "repeat_one", "queue_add", "album", "music_note",
        "headphones", "bluetooth", "comment", "queue_music",
    )

    private val ALIASES = mapOf(
        "repeat.1" to "repeat_one",
        "playlist_add" to "queue_add",
        "music.note" to "music_note",
    )

    /** The canonical name raw stands for (its own, or an alias's; trimmed, case-insensitive); null for none. */
    fun resolveMyGoIconName(raw: String): String? {
        val key = raw.trim().lowercase()
        if (key in NAMES) return key
        return ALIASES[key]
    }

    /** The icon's side (dp): the requested size, the default for a non-positive or NaN one, at most 512. */
    fun sizeDp(requested: Double): Float =
        if (requested.isNaN() || requested <= 0.0) DEFAULT_SIZE_DP else requested.toFloat().coerceAtMost(512f)

    /**
     * The measured side for one axis: exactly the spec's size under EXACTLY,
     * the icon's size capped by it under AT_MOST, the icon's size under
     * UNSPECIFIED (the [android.view.View.MeasureSpec] modes, as ints).
     */
    fun measure(desiredPx: Int, specMode: Int, specSize: Int): Int = when (specMode) {
        MODE_EXACTLY -> specSize
        MODE_AT_MOST -> minOf(desiredPx, specSize)
        else -> desiredPx
    }

    /** The tint: the color prop when it parses, else the theme's fallback (onSurface). */
    fun tint(colorProp: String, themeFallback: Int): Int = ColorHex.parse(colorProp) ?: themeFallback

    /** Whether TalkBack announces the icon on its own: only with a label (else its parent speaks). */
    fun announced(label: String): Boolean = label.isNotBlank()

    // View.MeasureSpec's modes (literal: android.jar's stubs answer 0 on the JVM).
    const val MODE_UNSPECIFIED = 0
    const val MODE_EXACTLY = 1 shl 30
    const val MODE_AT_MOST = 2 shl 30
}

/**
 * A Material Symbols Rounded vector icon (the music glyphs Asuka's symbol
 * table lacks) at sizeDp, tinted with the color prop or the theme's
 * onSurface. Silent for TalkBack unless labeled.
 */
@SuppressLint("ViewConstructor")
class MyGoIconView(context: Context) : View(context) {
    /** Read live: a display-size / density change resizes an attached icon. */
    private val density: Float get() = resources.displayMetrics.density
    private var name: String? = null
    private var sizeDp = MyGoIconSpec.DEFAULT_SIZE_DP
    private var colorProp = ""
    private var icon: Drawable? = null

    init {
        setLabel("")
    }

    fun setName(raw: String) {
        val resolved = MyGoIconSpec.resolveMyGoIconName(raw)
        if (resolved == name && (icon != null || resolved == null)) return
        name = resolved
        icon = resolved?.let { drawableFor(it) }?.let { DrawableCompat.wrap(it.mutate()) }
        icon?.callback = this
        applyTint()
        invalidate()
    }

    fun setSizeDp(v: Double) {
        val next = MyGoIconSpec.sizeDp(v)
        if (next == sizeDp) return
        sizeDp = next
        requestLayout()
        invalidate()
    }

    fun setColor(v: String) {
        colorProp = v
        applyTint()
    }

    fun setLabel(v: String) {
        if (MyGoIconSpec.announced(v)) {
            contentDescription = v
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        } else {
            contentDescription = null
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    }

    private fun drawableFor(name: String): Drawable? {
        val id = when (name) {
            "lyrics" -> R.drawable.mygo_ic_lyrics
            "shuffle" -> R.drawable.mygo_ic_shuffle
            "sequence" -> R.drawable.mygo_ic_sequence
            "repeat" -> R.drawable.mygo_ic_repeat
            "repeat_one" -> R.drawable.mygo_ic_repeat_one
            "queue_add" -> R.drawable.mygo_ic_queue_add
            "album" -> R.drawable.mygo_ic_album
            "music_note" -> R.drawable.mygo_ic_music_note
            "headphones" -> R.drawable.mygo_ic_headphones
            "bluetooth" -> R.drawable.mygo_ic_bluetooth
            "comment" -> R.drawable.mygo_ic_comment
            "queue_music" -> R.drawable.mygo_ic_queue_music
            else -> return null
        }
        return ContextCompat.getDrawable(context, id)
    }

    private fun applyTint() {
        val d = icon ?: return
        val fallback = ThemePalette.color(ThemePalette.themedFor(this), ThemePalette.Role.ON_SURFACE)
        DrawableCompat.setTint(d, MyGoIconSpec.tint(colorProp, fallback))
        invalidate()
    }

    private val desiredPx: Int get() = (sizeDp * density + 0.5f).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            MyGoIconSpec.measure(desiredPx, MeasureSpec.getMode(widthMeasureSpec), MeasureSpec.getSize(widthMeasureSpec)),
            MyGoIconSpec.measure(desiredPx, MeasureSpec.getMode(heightMeasureSpec), MeasureSpec.getSize(heightMeasureSpec)),
        )
    }

    override fun onDraw(canvas: Canvas) {
        val d = icon ?: return
        val side = minOf(desiredPx, width - paddingLeft - paddingRight, height - paddingTop - paddingBottom)
        if (side <= 0) return
        // Centered in whatever box the layout gave it.
        val left = paddingLeft + (width - paddingLeft - paddingRight - side) / 2
        val top = paddingTop + (height - paddingTop - paddingBottom - side) / 2
        d.setBounds(left, top, left + side, top + side)
        d.layoutDirection = layoutDirection
        d.draw(canvas)
    }

    override fun verifyDrawable(who: Drawable): Boolean = who === icon || super.verifyDrawable(who)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyTint()
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        applyTint()
        requestLayout()
        invalidate()
    }

    override fun onRtlPropertiesChanged(layoutDirection: Int) {
        super.onRtlPropertiesChanged(layoutDirection)
        invalidate()
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.ImageView"
}

internal class MyGoIconImpl(events: MyGoIconEvents) : MyGoIcon {
    private val root = MyGoIconView(events.context)
    override val view: View get() = root
    override fun setName(value: String) = root.setName(value)
    override fun setSizeDp(value: Double) = root.setSizeDp(value)
    override fun setColor(value: String) = root.setColor(value)
    override fun setLabel(value: String) = root.setLabel(value)
}

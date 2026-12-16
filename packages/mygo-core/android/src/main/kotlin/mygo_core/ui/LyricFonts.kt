package mygo_core.ui

import android.graphics.Typeface
import android.os.Build

/** The lyrics' typefaces. */
internal object LyricFonts {
    private val MEDIUM_LEGACY: Typeface by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val BLACK_LEGACY: Typeface by lazy { Typeface.create("sans-serif-black", Typeface.NORMAL) }

    /** The system sans at a weight: exact on API 28+, Black / Bold / Medium / Regular families before. */
    fun weight(w: Int): Typeface = when {
        Build.VERSION.SDK_INT >= 28 -> Typeface.create(Typeface.DEFAULT, w, false)
        w >= 900 -> BLACK_LEGACY
        w >= 600 -> Typeface.DEFAULT_BOLD
        w >= 500 -> MEDIUM_LEGACY
        else -> Typeface.DEFAULT
    }
}

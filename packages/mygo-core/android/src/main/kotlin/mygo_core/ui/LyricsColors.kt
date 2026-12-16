package mygo_core.ui

import android.view.View

/** The lyrics view's colors: the host's "#rrggbb" props, each falling back to a theme role while unset. */
internal class LyricsColors {
    private var activeProp = ""
    private var inactiveProp = ""
    private var chipBgProp = ""
    private var chipFgProp = ""
    var active = 0
        private set
    var inactive = 0
        private set
    var chipBg = 0
        private set
    var chipFg = 0
        private set
    var empty = 0
        private set

    fun set(active: String? = null, inactive: String? = null, chipBg: String? = null, chipFg: String? = null) {
        active?.let { activeProp = it }
        inactive?.let { inactiveProp = it }
        chipBg?.let { chipBgProp = it }
        chipFg?.let { chipFgProp = it }
    }

    /** Re-reads every color against [view]'s current theme. */
    fun resolve(view: View) {
        val ctx = ThemePalette.themedFor(view)
        active = ColorHex.parse(activeProp) ?: ThemePalette.color(ctx, ThemePalette.Role.ON_SURFACE)
        inactive = ColorHex.parse(inactiveProp) ?: active
        chipBg = ColorHex.parse(chipBgProp) ?: ThemePalette.color(ctx, ThemePalette.Role.SECONDARY_CONTAINER)
        chipFg = ColorHex.parse(chipFgProp) ?: ThemePalette.color(ctx, ThemePalette.Role.ON_SECONDARY_CONTAINER)
        empty = ColorHex.parse(inactiveProp) ?: ThemePalette.color(ctx, ThemePalette.Role.ON_SURFACE_VARIANT)
    }
}

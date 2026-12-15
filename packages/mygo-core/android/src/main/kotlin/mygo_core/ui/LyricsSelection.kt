package mygo_core.ui

import androidx.recyclerview.widget.LinearLayoutManager
import mygo_core.MyGoLyricsViewEvents

/**
 * Picking lines to share in [LyricsRootView]: whether picking is on and which
 * lines are picked (the app owns both and passes them back as props). A line and
 * its translation are picked apart: the line by its id, the translation by the id
 * with [TRANSLATION_SUFFIX]. Only a line with text can be picked; a long press (or
 * TalkBack's share action) starts picking, then a tap on either toggles it.
 */
internal class LyricsSelection(
    private val controller: LyricsController,
    private val events: MyGoLyricsViewEvents,
    private val layout: LinearLayoutManager,
) {
    var active = false
        private set
    private var ids: Set<String> = emptySet()
    /** The row whose long press started picking, or -1. */
    private var pressed = -1

    /** Whether v changed it. Rows grow when picking starts: the pressed one keeps its place under the finger. */
    fun setActive(v: Boolean): Boolean {
        if (active == v) return false
        active = v
        if (v) layout.findViewByPosition(pressed)?.let { layout.scrollToPositionWithOffset(pressed, layout.getDecoratedTop(it) - layout.paddingTop) }
        pressed = -1
        return true
    }

    /** Whether raw (newline-separated ids) changed the picked lines. */
    fun setIds(raw: String): Boolean {
        val next = parseIds(raw)
        if (next == ids) return false
        ids = next
        return true
    }

    fun isPicked(index: Int, translation: Boolean): Boolean {
        val line = controller.lines.getOrNull(index) ?: return false
        return active && partId(line.id, translation) in ids
    }

    /** Whether rows index and index + 1 meet in picked texts: one wash then runs through both. */
    fun joinsNext(index: Int): Boolean = active && joined(partsAt(index), partsAt(index + 1), ids)

    private fun partsAt(index: Int): List<String> =
        controller.lines.getOrNull(index)?.takeIf { selectable(it.text) }?.let { parts(it.id, it.translation.isNotBlank()) }.orEmpty()

    /** A long press on row index: starts picking with its line or its translation (false: nothing to share there, or already picking). */
    fun begin(index: Int, translation: Boolean): Boolean {
        if (active) return false
        val line = controller.lines.getOrNull(index)?.takeIf { selectable(it.text) } ?: return false
        pressed = index
        events.lineLongPress(partId(line.id, translation))
        return true
    }

    /** A tap on row index while picking: toggles its line or its translation (blank rows ignore it). False when not picking. */
    fun toggle(index: Int, translation: Boolean): Boolean {
        if (!active) return false
        controller.lines.getOrNull(index)?.takeIf { selectable(it.text) }?.let { events.lineToggle(partId(it.id, translation)) }
        return true
    }

    /** TalkBack's or a key's click, which has no position: the line and its translation together. False when not picking. */
    fun togglePair(index: Int): Boolean {
        if (!active) return false
        val line = controller.lines.getOrNull(index)?.takeIf { selectable(it.text) } ?: return true
        for (id in pairToggles(line.id, line.translation.isNotBlank(), ids)) events.lineToggle(id)
        return true
    }

    companion object {
        /** Unpicked rows while picking: readable, clearly behind the picked ones. */
        const val UNPICKED_ALPHA = 0.55f

        /**
         * While picking (dp): the space a wash keeps around its texts (twice it between a line and its
         * translation), and the margin above and below a row, so lines stand further apart than that.
         */
        const val PAD_DP = 8f
        const val MARGIN_DP = 4f

        /** After a line's id: its translation (src/models/lyrics_share.asuka's lyricTranslationId). */
        const val TRANSLATION_SUFFIX = "#tr"

        fun partId(id: String, translation: Boolean): String = if (translation) id + TRANSLATION_SUFFIX else id

        /** The ids to toggle so a line and its translation end up both picked, or neither when both were. */
        fun pairToggles(id: String, hasTranslation: Boolean, picked: Set<String>): List<String> {
            val parts = parts(id, hasTranslation)
            return parts.filter { it !in picked }.ifEmpty { parts }
        }

        /** A row's pickable texts, top to bottom. */
        fun parts(id: String, hasTranslation: Boolean): List<String> =
            if (hasTranslation) listOf(partId(id, false), partId(id, true)) else listOf(id)

        /** Whether the last text of the row above and the first of the row below are both picked. */
        fun joined(above: List<String>, below: List<String>, picked: Set<String>): Boolean =
            above.isNotEmpty() && below.isNotEmpty() && above.last() in picked && below.first() in picked

        fun parseIds(raw: String): Set<String> =
            raw.split('\n').map { it.trim() }.filterTo(LinkedHashSet()) { it.isNotEmpty() }

        /** Blank rows (an interlude's gap) carry nothing to share. */
        fun selectable(text: String): Boolean = text.isNotBlank()
    }
}

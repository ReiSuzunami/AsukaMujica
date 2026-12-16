package mygo_core.ui

import android.view.View
import mygo_core.MyGoLyricsView
import mygo_core.MyGoLyricsViewEvents

internal class MyGoLyricsViewImpl(events: MyGoLyricsViewEvents) : MyGoLyricsView {
    private val root = LyricsRootView(events.context, events)
    override val view: View get() = root
    override fun setLinesJson(value: String) = root.setLinesJson(value)
    override fun setPositionMs(value: Long) = root.setPositionMs(value)
    override fun setPlaying(value: Boolean) = root.setPlaying(value)
    override fun setCanSeek(value: Boolean) = root.setCanSeek(value)
    override fun setReduceMotion(value: Boolean) = root.setReduceMotion(value)
    override fun setTrackKey(value: String) = root.setTrackKey(value)
    override fun setActiveColor(value: String) = root.setColors(active = value)
    override fun setInactiveColor(value: String) = root.setColors(inactive = value)
    override fun setChipBgColor(value: String) = root.setColors(chipBg = value)
    override fun setChipFgColor(value: String) = root.setColors(chipFg = value)
    override fun setBackToCurrentLabel(value: String) = root.setBackToCurrentLabel(value)
    override fun setEmptyLabel(value: String) = root.setEmptyLabel(value)
    override fun setLyricsStyle(value: String) = root.setStyle(value)
    override fun setFocusAnchorDp(value: Double) = root.setFocusAnchorDp(value.toFloat())
    override fun setFocusFraction(value: Double) = root.setGeometry(focusFraction = value.toFloat())
    override fun setTextScale(value: Double) = root.setGeometry(textScale = value.toFloat())
    override fun setCovered(value: Boolean) = root.setCovered(value)
    override fun setSeekHereLabel(value: String) = root.setSeekHereLabel(value)
    override fun setSelecting(value: Boolean) = root.setSelecting(value)
    override fun setSelection(value: String) = root.setSelection(value)
    override fun setShareLineLabel(value: String) = root.setShareLineLabel(value)
}

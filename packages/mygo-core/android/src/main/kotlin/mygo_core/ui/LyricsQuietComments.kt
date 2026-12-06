package mygo_core.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import org.json.JSONArray
import org.json.JSONException

/**
 * Pure JVM-testable quiet-span and hot-comment rotation planner ported from
 * upstream `egoist/mygo-music` (`internal/lyrics/lyrics.go` `Quiets` / `IsCredit`
 * and `internal/app/ui_quiet.go`):
 *
 * - Quiet spans are intro, mid-track interludes, and outro gaps >= [QUIET_LEAST_MS] (8 s),
 *   skipping blank and credit header lines; instrumental tracks with no synced lines and
 *   duration >= 8 s treat the whole track as one quiet span.
 * - Within each quiet span, eligible hot comments (1..[QUIET_MAX_RUNES] code points)
 *   rotate smoothly every [QUIET_SLOT_MS] (10 s) and leave [QUIET_LEAD_MS] / [QUIET_TAIL_MS]
 *   margins so vocals never collide with the card.
 */
object LyricsQuietPlanner {
    const val QUIET_LEAST_MS = 8_000L
    const val QUIET_LEAD_MS = 1_200L
    const val QUIET_INTRO_LEAD_MS = 800L
    const val QUIET_TAIL_MS = 1_000L
    const val QUIET_SLOT_MS = 10_000L
    const val QUIET_MAX_RUNES = 140
    const val MAX_CREDIT_HEAD_RUNES = 12

    data class QuietSpan(
        val startMs: Long,
        val endMs: Long,
        val visibleStartMs: Long,
        val visibleEndMs: Long,
    )

    data class QuietComment(
        val id: String,
        val author: String,
        val text: String,
        val likes: Int,
    )

    data class ActiveQuietComment(
        val comment: QuietComment,
        val spanIndex: Int,
        val slotIndex: Int,
        val nextBoundaryMs: Long,
    )

    private val EXTENDED_CREDIT = Regex(
        "^(?:作词|作詞|作曲|编曲|編曲|词|詞|曲|制作人|製作人|制作|製作|监制|監製|录音|錄音|混音|母带|母帶|和声|和聲|吉他|贝斯|鼓|弦乐|钢琴|统筹|出品|策划|企划|人声|演唱|原唱|翻唱|lyricist|lyrics|composer|composed|arranger|arranged|producer|produced|mixed|mixing|mastered|mastering|vocal|vocals|guitar|bass|drums|piano|written\\s+by|lyrics\\s+by)$",
        RegexOption.IGNORE_CASE,
    )

    /** Matches opening/closing credit lines (both standard prefixes and `Label : Name` with short credit head). */
    fun isCreditLine(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (LyricsController.isCreditText(t)) return true
        val colonIdx = t.indexOfFirst { it == ':' || it == '：' }
        if (colonIdx <= 0) return false
        val head = t.substring(0, colonIdx).trim()
        if (head.codePointCount(0, head.length) > MAX_CREDIT_HEAD_RUNES) return false
        return EXTENDED_CREDIT.matches(head)
    }

    /** Computes visible quiet spans (intro, interludes, outro, or instrumental full track). */
    fun computeQuietSpans(
        lines: List<LyricLine>,
        isUnsynced: Boolean,
        durationMs: Long,
        minGapMs: Long = QUIET_LEAST_MS,
    ): List<QuietSpan> {
        if (isUnsynced) return emptyList()
        val sung = lines.filter { it.text.isNotBlank() && !isCreditLine(it.text) }
        val out = ArrayList<QuietSpan>()

        fun maybeAdd(startMs: Long, endMs: Long, isIntro: Boolean) {
            if (endMs - startMs < minGapMs) return
            val lead = if (isIntro) QUIET_INTRO_LEAD_MS else QUIET_LEAD_MS
            val vStart = startMs + lead
            val vEnd = endMs - QUIET_TAIL_MS
            if (vEnd - vStart >= 2_500L) {
                out += QuietSpan(startMs, endMs, vStart, vEnd)
            }
        }

        if (sung.isEmpty()) {
            if (durationMs >= minGapMs) maybeAdd(0L, durationMs, isIntro = true)
            return out
        }

        // Intro before first sung line.
        maybeAdd(0L, sung[0].startMs, isIntro = true)

        // Interludes between sung lines.
        for (i in 0 until sung.size - 1) {
            maybeAdd(sung[i].startMs, sung[i + 1].startMs, isIntro = false)
        }

        // Outro after final sung line.
        if (durationMs > sung.last().startMs) {
            maybeAdd(sung.last().startMs, durationMs, isIntro = false)
        }
        return out
    }

    /** Parses `[{id, author, text, likes}]`, filters 1..140 rune comments, sorted by likes desc. */
    fun parseHotComments(json: String): List<QuietComment> {
        if (json.isBlank() || json == "[]") return emptyList()
        val arr = try {
            JSONArray(json)
        } catch (_: JSONException) {
            return emptyList()
        }
        val out = ArrayList<QuietComment>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rawText = o.optString("text").replace(Regex("\\s+"), " ").trim()
            val runes = rawText.codePointCount(0, rawText.length)
            if (runes !in 1..QUIET_MAX_RUNES) continue
            out += QuietComment(
                id = o.optString("id").ifEmpty { "$i" },
                author = o.optString("author").trim(),
                text = rawText,
                likes = o.optInt("likes", 0).coerceAtLeast(0),
            )
        }
        return out.sortedByDescending { it.likes }
    }

    /** Picks the active hot comment at [positionMs], or null outside a quiet span / without comments. */
    fun pickAt(
        spans: List<QuietSpan>,
        comments: List<QuietComment>,
        positionMs: Long,
    ): ActiveQuietComment? {
        if (spans.isEmpty() || comments.isEmpty()) return null
        var priorSlots = 0
        for (idx in spans.indices) {
            val s = spans[idx]
            if (positionMs < s.visibleStartMs) return null
            if (positionMs < s.visibleEndMs) {
                val localSlot = ((positionMs - s.visibleStartMs) / QUIET_SLOT_MS).toInt().coerceAtLeast(0)
                val globalSlot = priorSlots + localSlot
                val comment = comments[globalSlot % comments.size]
                val nextSlotAt = s.visibleStartMs + (localSlot + 1).toLong() * QUIET_SLOT_MS
                val nextBoundary = minOf(nextSlotAt, s.visibleEndMs)
                return ActiveQuietComment(comment, idx, globalSlot, nextBoundary)
            }
            val spanSlots = (((s.visibleEndMs - s.visibleStartMs) + QUIET_SLOT_MS - 1L) / QUIET_SLOT_MS)
                .toInt().coerceAtLeast(1)
            priorSlots += spanSlots
        }
        return null
    }

    /** Next timestamp after [positionMs] when quiet-comment visibility or slot changes (null if none). */
    fun nextBoundary(spans: List<QuietSpan>, comments: List<QuietComment>, positionMs: Long): Long? {
        if (spans.isEmpty() || comments.isEmpty()) return null
        for (s in spans) {
            if (positionMs < s.visibleStartMs) return s.visibleStartMs
            if (positionMs < s.visibleEndMs) {
                val localSlot = ((positionMs - s.visibleStartMs) / QUIET_SLOT_MS).toInt().coerceAtLeast(0)
                val nextSlotAt = s.visibleStartMs + (localSlot + 1).toLong() * QUIET_SLOT_MS
                return minOf(nextSlotAt, s.visibleEndMs)
            }
        }
        return null
    }
}

/**
 * Clickable translucent hot-comment card floated gently over dimmed lyrics during
 * quiet spans (`>= 8 s` intro / interlude / outro / instrumental).
 */
internal class LyricsQuietCard(
    context: Context,
    private val dp: (Float) -> Float,
    onTap: () -> Unit,
) {
    private val root = LinearLayout(context)
    private val headerRow = LinearLayout(context)
    private val badgeView = TextView(context)
    private val likesView = TextView(context)
    private val bodyView = TextView(context)
    private val authorView = TextView(context)
    private val bgDrawable = GradientDrawable()

    private var shown = false
    private var currentCommentKey = ""
    private var badgeText = "Top Comment"

    val view: View get() = root

    init {
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(18f).toInt(), dp(14f).toInt(), dp(18f).toInt(), dp(14f).toInt())
        root.isClickable = true
        root.isFocusable = true
        root.visibility = View.GONE
        root.alpha = 0f
        root.setOnClickListener {
            HapticBridge.trigger(root, "tick")
            onTap()
        }

        bgDrawable.cornerRadius = dp(20f)
        root.background = bgDrawable

        headerRow.orientation = LinearLayout.HORIZONTAL
        headerRow.gravity = Gravity.CENTER_VERTICAL
        badgeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        badgeView.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        badgeView.text = badgeText
        headerRow.addView(
            badgeView,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        likesView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        headerRow.addView(likesView)
        root.addView(headerRow)

        bodyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        bodyView.setLineSpacing(dp(3f), 1.0f)
        bodyView.maxLines = 4
        bodyView.ellipsize = TextUtils.TruncateAt.END
        root.addView(
            bodyView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8f).toInt()
            },
        )

        authorView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        authorView.maxLines = 1
        authorView.ellipsize = TextUtils.TruncateAt.END
        root.addView(
            authorView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8f).toInt()
            },
        )
    }

    fun setLabel(label: String) {
        badgeText = label.ifBlank { "Top Comment" }
        badgeView.text = badgeText
    }

    fun setColors(activeColor: Int, chipBg: Int, chipFg: Int) {
        val cardFill = ColorUtils.setAlphaComponent(chipBg, (0.72f * 255).toInt())
        val stroke = ColorUtils.setAlphaComponent(activeColor, (0.16f * 255).toInt())
        bgDrawable.setColor(cardFill)
        bgDrawable.setStroke(dp(0.75f).toInt().coerceAtLeast(1), stroke)
        val rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(activeColor, 0x26))
        root.background = RippleDrawable(rippleColor, bgDrawable, bgDrawable)
        badgeView.setTextColor(ColorUtils.setAlphaComponent(chipFg, (0.86f * 255).toInt()))
        likesView.setTextColor(ColorUtils.setAlphaComponent(chipFg, (0.72f * 255).toInt()))
        bodyView.setTextColor(activeColor)
        authorView.setTextColor(ColorUtils.setAlphaComponent(activeColor, (0.72f * 255).toInt()))
    }

    /** Displays [comment] (or hides if null), returning whether the card is currently active. */
    fun update(comment: LyricsQuietPlanner.QuietComment?, instant: Boolean): Boolean {
        if (comment == null) {
            if (!shown) return false
            shown = false
            currentCommentKey = ""
            root.animate().cancel()
            if (instant) {
                root.alpha = 0f
                root.translationY = dp(8f)
                root.visibility = View.GONE
            } else {
                root.animate()
                    .alpha(0f)
                    .translationY(dp(8f))
                    .setDuration(220L)
                    .withEndAction { if (!shown) root.visibility = View.GONE }
                    .start()
            }
            return false
        }

        val key = "${comment.id}|${comment.text}"
        val changed = key != currentCommentKey
        currentCommentKey = key
        if (changed) {
            bodyView.text = "“${comment.text}”"
            authorView.text = if (comment.author.isNotEmpty()) "— ${comment.author}" else ""
            authorView.isVisible = comment.author.isNotEmpty()
            likesView.text = if (comment.likes > 0) "♥ ${comment.likes}" else ""
            likesView.isVisible = comment.likes > 0
            root.contentDescription = "$badgeText. ${comment.text} ${comment.author}".trim()
        }

        if (!shown) {
            shown = true
            root.animate().cancel()
            root.visibility = View.VISIBLE
            if (instant) {
                root.alpha = 1f
                root.translationY = 0f
            } else {
                root.alpha = 0f
                root.translationY = dp(10f)
                root.animate().alpha(1f).translationY(0f).setDuration(280L).start()
            }
        } else if (changed && !instant) {
            root.animate().cancel()
            root.alpha = 0.65f
            root.animate().alpha(1f).setDuration(220L).start()
        }
        return true
    }

    fun hideNow() {
        shown = false
        currentCommentKey = ""
        root.animate().cancel()
        root.alpha = 0f
        root.visibility = View.GONE
    }
}

/**
 * Coordinates quiet-span calculation, hot-comment card visibility, and gentle dimming
 * of the underlying lyrics / empty views inside [LyricsRootView].
 */
internal class LyricsQuietOverlay(
    context: Context,
    dp: (Float) -> Float,
    private val dimTargets: List<View>,
    onTap: () -> Unit,
) {
    private val card = LyricsQuietCard(context, dp, onTap)
    private var durationMs = 0L
    private var showHotComments = false
    private var hotCommentsJson = "[]"
    private var hotComments: List<LyricsQuietPlanner.QuietComment> = emptyList()
    private var quietSpans: List<LyricsQuietPlanner.QuietSpan> = emptyList()
    private var active = false

    val view: View get() = card.view

    fun setLabel(label: String) = card.setLabel(label)
    fun setColors(activeColor: Int, chipBg: Int, chipFg: Int) = card.setColors(activeColor, chipBg, chipFg)

    fun rebuildSpans(lines: List<LyricLine>, isUnsynced: Boolean) {
        quietSpans = LyricsQuietPlanner.computeQuietSpans(lines, isUnsynced, durationMs)
    }

    fun setDurationMs(v: Long, lines: List<LyricLine>, isUnsynced: Boolean): Boolean {
        val next = v.coerceAtLeast(0L)
        if (durationMs == next) return false
        durationMs = next
        rebuildSpans(lines, isUnsynced)
        return true
    }

    fun setHotCommentsJson(v: String): Boolean {
        if (hotCommentsJson == v) return false
        hotCommentsJson = v
        hotComments = LyricsQuietPlanner.parseHotComments(v)
        return true
    }

    fun setEnabled(v: Boolean): Boolean {
        if (showHotComments == v) return false
        showHotComments = v
        return true
    }

    fun sync(pos: Long, followPaused: Boolean, instant: Boolean) {
        val picked = if (showHotComments && !followPaused && hotComments.isNotEmpty()) {
            LyricsQuietPlanner.pickAt(quietSpans, hotComments, pos)
        } else {
            null
        }
        val nowActive = card.update(picked?.comment, instant = instant)
        if (nowActive != active) {
            active = nowActive
            val targetAlpha = if (nowActive) 0.24f else 1.0f
            for (v in dimTargets) {
                if (instant) {
                    v.animate().cancel()
                    v.alpha = targetAlpha
                } else {
                    v.animate().alpha(targetAlpha).setDuration(260L).start()
                }
            }
        }
    }

    fun nextBoundary(pos: Long, followPaused: Boolean): Long? =
        if (showHotComments && !followPaused) LyricsQuietPlanner.nextBoundary(quietSpans, hotComments, pos) else null

    fun hideNow() {
        card.hideNow()
        active = false
        for (v in dimTargets) {
            v.animate().cancel()
            v.alpha = 1f
        }
    }
}

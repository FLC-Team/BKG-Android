package cn.flc.bk.lyrics

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.widget.TextView
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Track the real playback position. There is no scrolling timer that can run on after pause. */
internal data class FloatingFrame(val index: Int, val anchor: Int = 0)

internal data class FloatingStep(val frame: FloatingFrame, val word: LyricWord?, val started: LyricWord? = word)

/** Anchor a scaled page to the same logical edge as the unscaled TextView. */
internal fun floatingPageInset(gravity: Int, rtl: Boolean, spare: Float): Float =
    when (gravity and Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK) {
        Gravity.CENTER_HORIZONTAL -> spare / 2f
        Gravity.END -> if (rtl) 0f else spare
        else -> if (rtl) spare else 0f
    }

/** Keep the last KRC onset across gaps. LRC always starts on the first page and
 * never moves the reader's page in response to inline timestamps.
 */
internal fun LyricTimeline.floatingStep(positionMs: Long, settings: LyricSettings): FloatingStep {
    val index = activeIndex(positionMs, settings.offset)
    val line = lines.getOrNull(index)
    if (line == null || line.text.isBlank() || breakProgress(positionMs, index, settings.offset) != null) {
        return FloatingStep(FloatingFrame(-1), null)
    }
    val time = positionMs + settings.offset
    val word = if (settings.highlightWords && line.hasKrcTiming)
        line.wordAt(time)?.clippedForPlayback(settings.offset) else null
    return FloatingStep(FloatingFrame(index, word?.from ?: 0), word?.takeIf {
        it.endMs == it.startMs || time < it.endMs
    }, word)
}

internal fun LyricTimeline.floatingFrame(positionMs: Long, settings: LyricSettings): FloatingFrame =
    floatingStep(positionMs, settings).frame

/** Use the same row index as the player, skipping blank instrumental markers. */
internal fun LyricTimeline.nextFloatingText(index: Int): String? {
    if (index !in lines.indices) return null
    val next = rows.target(index) + 1
    if (next >= rows.size) return null
    return lines[rows.sourceAt(next, null)].text.takeIf { it.isNotBlank() }
}

internal fun LyricLine.captions(settings: LyricSettings): List<String> = buildList {
    if (settings.reading && reading.isNotBlank()) add(reading)
    if (settings.translation && translation.isNotBlank()) add(translation)
}

/** A transparent lyric-only viewport keeps all wrapped text, including
 * captions, so a tap can expose the rest even on an ordinary line with no timed tokens.
 */
internal class FloatingLyricText(context: Context) : TextView(context) {
    private val exposed = MutableStateFlow(false)
    private var windowShown = false
    val displayed: StateFlow<Boolean> get() = exposed
    private var anchor = 0
    private var manual = false
    private val brush = FloatingWordBrush()
    private val glyphEffects = FloatingGlyphEffects()
    private var effects = FloatingEffects()
    private var coverAccent: Int? = null
    private var glyphStyle = effects.glyphStyle(resources.displayMetrics.density, null)
    private var shadowX = 0
    private var shadowY = 0
    private var activeColor = Color.WHITE
    private var pendingColor = Color.WHITE
    private var word: LyricWord? = null
    private var progress = 1f
    private var marker: LyricFill? = null
    private var overlaps: OverlappingWords? = null
    private var overlapTime = 0L
    private var displayWords = emptyList<LyricWord>()
    private var primaryLength = 0
    private var upcoming: String? = null
    private var motion: FloatingLineMotion? = null
    internal val changingLine get() = motion != null
    internal var visibleLines = IntRange.EMPTY
        private set

    init {
        background = null
        setTextColor(Color.WHITE)
        textSize = DEFAULT_FLOATING_SIZE.toFloat()
        minHeight = (48 * resources.displayMetrics.density).roundToInt()
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        isClickable = true
    }

    /** Drag taps and accessibility clicks must advance exactly one page. */
    override fun performClick(): Boolean {
        if (!isEnabled) return false
        stopTransition()
        super.performClick()
        nextPage()
        return true
    }

    /** The overlay is deliberately not focusable. Window/ancestor visibility, rather
     * than keyboard focus or the main activity's lifecycle, determines whether it draws.
     */
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        windowShown = isShown && windowVisibility == VISIBLE
        updateVisibility()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        windowShown = isVisible
        updateVisibility()
    }

    private fun updateVisibility() {
        exposed.value = windowShown && isAttachedToWindow && width > 0 && height > 0
        if (!exposed.value) stopTransition()
    }

    override fun onDetachedFromWindow() {
        windowShown = false
        exposed.value = false
        stopTransition()
        glyphEffects.reset()
        super.onDetachedFromWindow()
    }

    /** Artwork can arrive after the line. Reuse the existing shadow mask and its geometry. */
    fun setCoverAccent(rgb: Int?) {
        val color = rgb?.and(0xffffff)
        if (coverAccent == color) return
        coverAccent = color
        if (!effects.needsCover) return
        val next = effects.glyphStyle(resources.displayMetrics.density, color)
        if (glyphStyle.shadowArgb == next.shadowArgb) return
        glyphStyle = next
        invalidate()
    }

    /** Discard both pages and paint state, including the previous second line. */
    fun clearLine() {
        stopTransition()
        upcoming = null
        primaryLength = 0
        visibleLines = IntRange.EMPTY
        anchor = 0
        manual = false
        word = null
        marker = null
        overlaps = null
        displayWords = emptyList()
        brush.reset()
        glyphEffects.reset()
        text = ""
    }

    /** End an interrupted transition synchronously. Release the retiring display list
     * before another document, account, accessibility action or pause can paint it.
     */
    fun stopTransition() {
        val old = motion ?: return
        motion = null
        old.stop()
        if (old.held) requestLayout()
        invalidate()
    }

    fun showLine(line: LyricLine, settings: LyricSettings,
                 options: FloatingOptions = FloatingOptions(), next: String? = null,
                 transition: Boolean = false) {
        if (line.text.isBlank()) return clearLine()
        stopTransition()
        val previous = layout
        if (transition && options.animateLines && exposed.value && !manual && !isLayoutRequested &&
            previous != null && visibleLines.first == 0 && visibleLines.last == previous.lineCount - 1 &&
            ValueAnimator.areAnimatorsEnabled()) {
            val stage = stage(previous)
            motion = FloatingLineMotion(stage, upcoming == line.text && stage.split < stage.bottom,
                options.transitionBlur, resources.displayMetrics.density) { canvas ->
                drawPage(canvas, previous, visibleLines)
            }
        }
        textSize = options.size.toFloat()
        typeface = when (settings.font) {
            "serif" -> Typeface.SERIF
            "mono" -> Typeface.MONOSPACE
            else -> Typeface.DEFAULT
        }
        gravity = Gravity.CENTER_VERTICAL or when (options.alignment) {
            "start" -> Gravity.START
            "end" -> Gravity.END
            "center" -> Gravity.CENTER_HORIZONTAL
            else -> when {
                settings.centered -> Gravity.CENTER_HORIZONTAL
                settings.alignEnd -> Gravity.END
                else -> Gravity.START
            }
        }
        manual = false
        anchor = 0
        visibleLines = IntRange.EMPTY
        scrollTo(0, 0)
        primaryLength = line.text.length
        brush.reset()
        glyphEffects.reset()
        effects = options.effects
        glyphStyle = effects.glyphStyle(resources.displayMetrics.density, coverAccent)
        word = null
        marker = null
        overlaps = null
        displayWords = if (line.hasKrcTiming) line.words else emptyList()
        progress = 1f
        val ink = options.ink
        activeColor = ink.active
        pendingColor = ink.pending
        val secondary = ink.secondary
        setTextColor(pendingColor)
        val content = SpannableStringBuilder(line.text)
        val annotations = if (options.second == "auto" || options.second == "captions")
            line.captions(settings) else emptyList()
        upcoming = next?.takeIf { it.isNotBlank() && annotations.isEmpty() &&
            (options.second == "next" || options.second == "auto") }
        val captions = if (annotations.isEmpty()) listOfNotNull(upcoming) else annotations
        captions.forEach { caption ->
            content.append('\n')
            val start = content.length
            content.append(caption)
            content.setSpan(RelativeSizeSpan(.8f), start, content.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            content.setSpan(ForegroundColorSpan(secondary), start, content.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        setText(content, BufferType.SPANNABLE)
        requestLayout()
    }

    /** An absolute, reversible paint position. No span edits, layout requests or text
     * announcements during playback. A null word selects only pending or whole-line ink.
     */
    fun fill(word: LyricWord?, fraction: Float) = applyInk(word, fraction, null, 0L)

    /** Only the last onset anchors automatic pagination. A page may contain several
     * unfinished tokens, even when the anchor itself has already finished.
     */
    fun fillOverlaps(group: OverlappingWords, anchor: LyricWord?, ms: Long) =
        applyInk(anchor, anchor?.progress(ms) ?: 0f, group, ms)

    private fun applyInk(word: LyricWord?, fraction: Float, group: OverlappingWords?, ms: Long) {
        if (primaryLength == 0) return
        val token = word?.takeIf { it.withinPrimary(text, primaryLength) }
        val value = when {
            !fraction.isFinite() || word != null && token == null -> 0f
            token == null && fraction < 1f -> 0f
            else -> fraction.coerceIn(0f, 1f)
        }
        val sameBrush = overlaps === group
        val prior = overlapTime
        if (sameBrush && this.word == token && progress == value && prior == ms) return
        overlaps = group
        overlapTime = ms
        this.word = token
        progress = value
        val rows = layout
        if (rows != null && !isLayoutRequested) {
            val before = marker
            val next = brush.locate(rows, token, value)
            marker = next
            if (!manual && before?.fragment?.from != next?.fragment?.from) reveal()
            if (sameBrush && manual && !visibleLines.isEmpty()) {
                // Retain the new position for a tap or reflow, even on an unchanged page.
                val first = rows.getLineStart(visibleLines.first)
                val limit = rows.getLineEnd(visibleLines.last)
                if (group != null) {
                    if (!displayWords.changesFloatingPage(first, limit, prior, ms)) return
                } else if (before != null && next != null) {
                    val tone = next.pageInk(first, limit)
                    if (tone != FloatingPageInk.MIXED && tone == before.pageInk(first, limit)) return
                }
            }
        }
        invalidate()
    }

    // Leave the caller's absolute/relative padding intact. TextView, the fill and the pager
    // must all see the same inner bounds, including after RTL changes and repeated measures.
    override fun getCompoundPaddingLeft() = super.getCompoundPaddingLeft() + maxOf(0, -shadowX)
    override fun getCompoundPaddingRight() = super.getCompoundPaddingRight() + maxOf(0, shadowX)
    override fun getCompoundPaddingTop() = super.getCompoundPaddingTop() + maxOf(0, -shadowY)
    override fun getCompoundPaddingBottom() = super.getCompoundPaddingBottom() + maxOf(0, shadowY)

    /** Lay out at the final width first. Fallback fonts and smaller captions have different row heights. */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val cap = (resources.displayMetrics.heightPixels / 3).coerceAtLeast(minHeight)
        val limit = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) cap
            else minOf(cap, MeasureSpec.getSize(heightMeasureSpec))
        shadowX = glyphStyle.shadowInset(glyphStyle.dx, MeasureSpec.getSize(widthMeasureSpec),
            super.getCompoundPaddingLeft(), super.getCompoundPaddingRight(), ceil(textSize).toInt())
        shadowY = if (glyphStyle.shadowArgb ushr 24 == 0) 0 else {
            val metrics = paint.fontMetricsInt
            glyphStyle.shadowInset(glyphStyle.dy, limit, super.getCompoundPaddingTop(),
                super.getCompoundPaddingBottom(), metrics.bottom - metrics.top)
        }
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
        // Keep the outgoing text within the original touch bounds until it retires.
        // Remeasure with the wider width so RTL, start/end and centered lines stay aligned.
        val shift = motion
        val capWidth = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED)
            Int.MAX_VALUE else MeasureSpec.getSize(widthMeasureSpec)
        val retained = minOf(shift?.previous?.width ?: 0, capWidth)
        if (shift != null && measuredWidth < retained) {
            shift.held = true
            super.onMeasure(MeasureSpec.makeMeasureSpec(retained, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
        }
        val rows = layout ?: return
        val padding = compoundPaddingTop + compoundPaddingBottom
        val last = rows.pageEnd(0, measuredHeight - padding)
        val wanted = (rows.getLineBottom(last) + padding).coerceAtLeast(minHeight)
        val live = minOf(measuredHeight, wanted)
        shift?.liveHeight = live
        val held = minOf(limit, shift?.previous?.height ?: 0)
        if (shift != null && held > live) shift.held = true
        val needed = maxOf(live, held)
        if (needed != measuredHeight) setMeasuredDimension(measuredWidthAndState, needed)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        updateVisibility()
        brush.reset()
        marker = layout?.let { brush.locate(it, word, progress) }
        reveal(reflow = true)
        motion?.let { shift ->
            shift.start({ invalidate() }) { if (motion === shift) stopTransition() }
        }
    }

    fun follow(offset: Int) {
        if (manual || anchor == offset) return
        anchor = offset
        if (!isLayoutRequested) reveal()
    }

    private val textHeight get() = motion?.liveHeight?.takeIf { it > 0 } ?: height
    private val viewport get() = (textHeight - compoundPaddingTop - compoundPaddingBottom).coerceAtLeast(1)

    /** Keep page boundaries stable as playback advances. One oversized row is fitted during drawing. */
    private fun Layout.pageEnd(first: Int, available: Int): Int {
        val top = getLineTop(first)
        var last = first
        while (last < lineCount - 1 && last < first + 3 && getLineBottom(last + 1) - top <= available) last++
        return last
    }

    private fun reveal(reflow: Boolean = false) {
        val rows = layout ?: return
        val offset = if (!manual && word?.from == anchor) marker?.fragment?.from ?: anchor else anchor
        val line = rows.getLineForOffset(offset.coerceIn(0, rows.text.length))
        if (!reflow && line in visibleLines) return
        var first = if (!reflow && line > visibleLines.last) visibleLines.last + 1 else 0
        var last = rows.pageEnd(first, viewport)
        while (line > last) {
            first = last + 1
            last = rows.pageEnd(first, viewport)
        }
        visibleLines = first..last
        scrollTo(0, rows.getLineTop(first))
        invalidate()
    }

    /** Clip the original shaped layout at complete line edges. A short last page stays
     * centered without pulling fragments of the previous page back into view or resizing the window.
     */
    override fun onDraw(canvas: Canvas) {
        if (text.isNullOrEmpty()) return
        val rows = layout
        val page = visibleLines
        if (rows == null || page.isEmpty() || page.last >= rows.lineCount) {
            super.onDraw(canvas)
            return
        }
        // Translate once from the scrolled TextView space into window-local coordinates.
        val save = canvas.save()
        try {
            canvas.translate(0f, scrollY.toFloat())
            canvas.clipRect(0, 0, width, height)
            val shift = motion
            if (shift == null) drawPage(canvas, rows, page)
            else shift.draw(canvas, stage(rows)) { drawPage(it, rows, page) }
        } finally {
            canvas.restoreToCount(save)
        }
    }

    /** Capture the actual visible origins. A caption can wrap independently of its
     * primary text, and the last page can be shorter than this window.
     */
    private fun stage(rows: Layout): FloatingStage {
        val page = visibleLines
        val start = rows.getLineTop(page.first)
        val pageHeight = (rows.getLineBottom(page.last) - start).coerceAtLeast(1)
        val scale = minOf(1f, viewport.toFloat() / pageHeight)
        val top = (compoundPaddingTop + (viewport - minOf(viewport, pageHeight)) / 2).toFloat()
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val align = floatingPageInset(gravity, rtl, 1f)
        val inset = compoundPaddingLeft + align * rows.width * (1f - scale)
        val secondary = if (primaryLength < rows.text.length) rows.getLineForOffset(primaryLength + 1)
            .takeIf { it in page && it > page.first } else null
        val bottom = top + pageHeight * scale
        return FloatingStage(width, textHeight, top,
            secondary?.let { top + (rows.getLineTop(it) - start) * scale } ?: bottom,
            bottom, inset + rows.getLineLeft(page.first) * scale,
            secondary?.let { inset + rows.getLineLeft(it) * scale } ?: inset, align)
    }

    private fun drawPage(canvas: Canvas, rows: Layout, page: IntRange) {
        val start = rows.getLineTop(page.first)
        val pageHeight = (rows.getLineBottom(page.last) - start).coerceAtLeast(1)
        val scale = minOf(1f, viewport.toFloat() / pageHeight)
        val top = compoundPaddingTop + (viewport - minOf(viewport, pageHeight)) / 2
        val spare = rows.width * (1f - scale)
        val inset = floatingPageInset(gravity, layoutDirection == LAYOUT_DIRECTION_RTL, spare)
        val save = canvas.save()
        val original = rows.paint.color
        try {
            canvas.clipRect(0, 0, width, textHeight)
            canvas.translate(compoundPaddingLeft + inset, top.toFloat())
            canvas.scale(scale, scale)
            canvas.translate(0f, -start.toFloat())
            rows.paint.drawableState = drawableState
            glyphEffects.draw(canvas, rows, page, glyphStyle)
            // The shadow may extend into unused padding. The live text must stay on this page.
            canvas.clipRect(-inset / scale, start.toFloat(),
                (width - compoundPaddingLeft - compoundPaddingRight - inset) / scale, (start + pageHeight).toFloat())
            val group = overlaps
            if (group != null) {
                brush.drawOverlaps(canvas, rows, page, primaryLength, group, overlapTime, activeColor, pendingColor)
            } else {
                brush.draw(canvas, rows, page, marker, word == null && progress == 1f, activeColor, pendingColor)
            }
        } finally {
            rows.paint.color = original
            canvas.restoreToCount(save)
        }
    }

    private fun nextPage() {
        val rows = layout ?: return
        if (visibleLines.isEmpty() || visibleLines.count() == rows.lineCount || isLayoutRequested) return
        val next = (visibleLines.last + 1).takeIf { it < rows.lineCount } ?: 0
        anchor = rows.getLineStart(next)
        manual = true
        reveal()
    }
}

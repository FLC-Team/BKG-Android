package cn.flc.bk.lyrics

import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import android.text.Layout

/** The API 35 compile stubs and older devices only expose the two-argument overload.
 * Android ignores the legacy exactness flag when returning the path bounds.
 */
@Suppress("DEPRECATION")
private fun Path.readBounds(target: RectF) {
    computeBounds(target, false)
}

/** UTF-16 offsets refer only to the primary line. A corrupt range must not color a
 * caption, a song title or one half of a surrogate pair.
 */
internal fun LyricWord.withinPrimary(text: CharSequence, length: Int) =
    primaryRange(text, length, from, until)

private fun primaryRange(text: CharSequence, length: Int, from: Int, until: Int) =
    from >= 0 && until > from && until <= length && until <= text.length &&
        !text[from].isLowSurrogate() && !text[until - 1].isHighSurrogate()

/** On a manually pinned page the newest onset may be off screen while a previous
 * word is still moving. Inspect only tokens whose text intersects that page.
 */
internal fun List<LyricWord>.changesFloatingPage(first: Int, limit: Int, before: Long, after: Long): Boolean {
    var low = 0
    var high = size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (this[mid].until <= first) low = mid + 1 else high = mid
    }
    while (low < size) {
        val word = this[low++]
        if (word.from >= limit) break
        if (word.progress(before) != word.progress(after)) return true
    }
    return false
}

/** Clip each voice independently. A completed fragment of a wrapped word only
 * fills back to that word's own start, never through another voice's pending text.
 */
internal inline fun OverlappingWords.paintFloatingPage(
    ms: Long, text: CharSequence, length: Int, first: Int, limit: Int,
    locate: (LyricWord, Float) -> LyricFill?,
    completed: (Int, Int) -> Unit,
    partial: (LyricFill) -> Unit
) {
    if (first >= length) return
    paint(ms, completed = { from, until ->
        if (from < limit && until > first && primaryRange(text, length, from, until)) {
            completed(maxOf(first, from), minOf(limit, until))
        }
    }, partial = { word, fraction ->
        if (word.from < limit && word.until > first && word.withinPrimary(text, length)) {
            val fill = locate(word, fraction)
            if (fill != null) {
                val start = maxOf(first, word.from)
                val end = minOf(limit, fill.completed)
                if (end > start) completed(start, end)
                if (fill.fragment.from in first until limit && fill.fraction > 0f && fill.fraction < 1f) {
                    partial(fill)
                }
            }
        }
    })
}

/** A manual page wholly before or after the moving run has no changing pixels.
 * Keep the exact same boundaries for scheduling and painting, including a reverse seek.
 */
internal enum class FloatingPageInk { ACTIVE, PENDING, MIXED }

internal fun LyricFill.pageInk(first: Int, limit: Int) = when {
    completed >= limit -> FloatingPageInk.ACTIVE
    fragment.until <= first -> FloatingPageInk.PENDING
    else -> FloatingPageInk.MIXED
}

/** A token may cover many pages. Index its measured runs once and seek directly to
 * the current one, including backwards after a seek. No glyph count or inferred timing.
 */
internal class FloatingWordRuns(private val parts: List<LyricFragment>) {
    private val ends = DoubleArray(parts.size)

    init {
        var width = 0.0
        for (i in parts.indices) {
            width += parts[i].width
            ends[i] = width
        }
    }

    fun at(fraction: Float): LyricFill? {
        if (parts.isEmpty()) return null
        if (!(fraction > 0f)) return LyricFill(parts.first(), 0f)
        if (fraction >= 1f) return LyricFill(parts.last(), 1f)
        val distance = ends.last() * fraction
        var low = 0
        var high = parts.lastIndex
        while (low < high) {
            val middle = (low + high) ushr 1
            if (ends[middle] <= distance) low = middle + 1 else high = middle
        }
        val part = parts[low]
        val start = if (low == 0) 0.0 else ends[low - 1]
        val progress = if (part.width > 0f) ((distance - start) / part.width).toFloat() else 0f
        return LyricFill(part, progress.coerceIn(0f, 1f))
    }
}

/** Owned by one TextView. Keep the layout's shaping and bidi ordering. Rebuild the
 * stationary prefix only when a run completes or the visible page changes.
 */
internal class FloatingWordBrush {
    private var current: LyricWord? = null
    private var runs: FloatingWordRuns? = null
    private val prefix = Path()
    private val mask = Path()
    private val rowClip = Path()
    private val bounds = RectF()
    private var start = -1
    private var end = -1
    private var pageRuns: MutableMap<LyricWord, FloatingWordRuns>? = null
    private var pageStart = -1

    fun reset() {
        current = null
        runs = null
        start = -1
        end = -1
        pageRuns = null
        pageStart = -1
    }

    fun locate(rows: Layout, token: LyricWord?, fraction: Float): LyricFill? {
        if (token == null) return null
        if (token != current) {
            runs = FloatingWordRuns(rows.fragments(token))
            current = token
        }
        return runs?.at(fraction)
    }

    /** A logical word may contain several visual directions on the same line. Android's
     * selection path includes the paragraph margin at soft wraps, so intersect that end
     * with the actual row bounds before assigning it any share of the word duration.
     */
    private fun Layout.fragments(word: LyricWord): List<LyricFragment> = buildList {
        val first = getLineForOffset(word.from)
        val last = getLineForOffset(word.until - 1)
        for (line in first..last) {
            var from = maxOf(word.from, getLineStart(line))
            val limit = minOf(word.until, getLineEnd(line))
            while (from < limit) {
                val rtl = isRtlCharAt(from)
                var until = from + 1
                while (until < limit && isRtlCharAt(until) == rtl) until++
                getSelectionPath(from, until, mask)
                if (line < lineCount - 1 && until == getLineEnd(line)) {
                    bounds.set(getLineLeft(line), getLineTop(line).toFloat(),
                        getLineRight(line), getLineBottom(line).toFloat())
                    rowClip.rewind()
                    rowClip.addRect(bounds, Path.Direction.CW)
                    mask.op(rowClip, Path.Op.INTERSECT)
                }
                mask.readBounds(bounds)
                if (bounds.width() > 0f) add(LyricFragment(from, until, bounds.left, bounds.right, rtl))
                from = until
            }
        }
        // A zero-width token still has a sung prefix, even while progress is at zero.
        if (isEmpty()) add(LyricFragment(word.from, word.until, 0f, 0f, false))
    }

    /** Clip both complementary colors in layout space, before the viewport's translation
     * and scale. Repainting on top of the pending glyphs would darken antialiased edges.
     */
    fun draw(canvas: Canvas, rows: Layout, page: IntRange, fill: LyricFill?, whole: Boolean,
             active: Int, pending: Int) {
        val first = rows.getLineStart(page.first)
        val limit = rows.getLineEnd(page.last)
        val tone = fill?.pageInk(first, limit)
        if (fill == null || tone != FloatingPageInk.MIXED) {
            rows.paint.color = if (whole || tone == FloatingPageInk.ACTIVE) active else pending
            rows.draw(canvas)
            return
        }
        val completed = fill.completed.coerceIn(first, limit)
        if (start != first || end != completed) {
            start = first
            end = completed
            prefix.rewind()
            if (completed > first) rows.getSelectionPath(first, completed, prefix)
        }
        mask.set(prefix)
        if (fill.fragment.from in first until limit && fill.fraction > 0f && fill.fraction < 1f) {
            mask.addFill(rows, fill)
        }
        drawMask(canvas, rows, mask, active, pending)
    }

    /** Assemble one visible mask for all voices. Keep the scratch path used by
     * fragments() separate from the accumulating path, and measure each glyph once per page.
     */
    fun drawOverlaps(canvas: Canvas, rows: Layout, page: IntRange, length: Int,
                     words: OverlappingWords, time: Long, active: Int, pending: Int) {
        val first = rows.getLineStart(page.first)
        val limit = rows.getLineEnd(page.last)
        if (pageStart != first) {
            pageRuns?.clear()
            pageStart = first
        }
        start = -1
        prefix.rewind()
        words.paintFloatingPage(time, rows.text, length, first, limit, locate = { token, progress ->
            if (token == current) runs?.at(progress)
            else {
                val cache = pageRuns ?: HashMap<LyricWord, FloatingWordRuns>().also { pageRuns = it }
                cache.getOrPut(token) { FloatingWordRuns(rows.fragments(token)) }.at(progress)
            }
        }, completed = { from, until ->
            rows.getSelectionPath(from, until, mask)
            prefix.addPath(mask)
        }, partial = { prefix.addFill(rows, it) })
        drawMask(canvas, rows, prefix, active, pending)
    }

    private fun Path.addFill(rows: Layout, fill: LyricFill) {
        val row = rows.getLineForOffset(fill.fragment.from)
        addRect(fill.clipLeft, rows.getLineTop(row).toFloat(), fill.clipRight, rows.getLineBottom(row).toFloat(),
            Path.Direction.CW)
    }

    private fun drawMask(canvas: Canvas, rows: Layout, mask: Path, active: Int, pending: Int) {
        val save = canvas.save()
        try {
            canvas.clipOutPath(mask)
            rows.paint.color = pending
            rows.draw(canvas)
        } finally {
            canvas.restoreToCount(save)
        }
        if (!mask.isEmpty) {
            canvas.clipPath(mask)
            rows.paint.color = active
            rows.draw(canvas)
        }
    }
}

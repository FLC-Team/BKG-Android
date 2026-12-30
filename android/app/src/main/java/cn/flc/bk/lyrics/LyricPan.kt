package cn.flc.bk.lyrics

import kotlin.math.ceil

/** For non-overlapping words, the first instant of a positive-duration word
 * has no ink yet. Keep the previous edge then, but include instantaneous cues.
 */
internal fun LyricLine.lastPaintedWord(position: Long): LyricWord? {
    var low = 0
    var high = words.size
    while (low < high) {
        val mid = (low + high) ushr 1
        val word = words[mid]
        if (word.startMs < position || word.endMs <= position) low = mid + 1 else high = mid
    }
    return words.getOrNull(low - 1)
}

/** Keep long lines readable even in whole-line mode. A missing row end affects
 * viewport travel only, never creates tokens, and cannot extend into a long break.
 */
internal fun LyricTimeline.panEnd(index: Int, durationMs: Long = 0L): Long {
    val line = lines[index]
    val next = lines.getOrNull(index + 1)?.startMs?.takeIf { it > line.startMs }
    val last = line.lastWordEndMs?.takeIf { line.hasKrcTiming && it > line.startMs }
        ?: line.endMs?.takeIf { it > line.startMs }
    if (last != null) return minOf(last, next ?: last)
    return (next ?: durationMs).takeIf { it > 0 && it - line.startMs in 1..MAX_LYRIC_ESTIMATE_MS }
        ?: (line.startMs + LYRIC_FALLBACK_MS)
}

/** Move the viewport in reading order, preserving alignment when the entire line fits.
 * A reduced-motion reader advances one page at a time, including a partial final page.
 */
internal class LyricPan(
    private val left: Float,
    private val width: Float,
    viewport: Float,
    private val rtl: Boolean
) {
    private val overflow = (width - viewport).coerceAtLeast(0f)
    private val margin = viewport * .25f
    private val pages = ceil(width / viewport.coerceAtLeast(1f)).toInt().coerceAtLeast(2)
    val scrolls = viewport > 0f && overflow > 0f
    val origin = if (rtl) left + width else left

    /** The desktop follows the last painted edge, with a quarter viewport at both
     * ends. The edge is in unshifted layout coordinates, including text alignment.
     * Without measured source ink, retain the line clock and reduced-motion pages.
     */
    fun translation(position: Long, start: Long, end: Long, continuous: Boolean, edge: Float? = null): Float {
        if (!scrolls) return 0f
        val fraction = when {
            continuous && edge != null && edge.isFinite() -> {
                val distance = if (rtl) origin - edge else edge - origin
                ((distance - margin) / (width - 2 * margin)).coerceIn(0f, 1f)
            }
            position <= start || end <= start -> 0f
            position >= end -> 1f
            else -> (position - start).toFloat() / (end - start)
        }
        val progress = if (continuous) fraction
            else (fraction * pages).toInt().coerceAtMost(pages - 1).toFloat() / (pages - 1)
        return -left - overflow * (if (rtl) 1f - progress else progress)
    }
}

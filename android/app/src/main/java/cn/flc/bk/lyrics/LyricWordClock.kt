package cn.flc.bk.lyrics

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.isActive

/** The measured decoder position is for painting only. A missing sample during a handoff
 * freezes the old paint. Never project a stale clock or publish it back to the player.
 */
internal class WordTime(private val coarse: LongState) : LongState {
    private var sample by mutableLongStateOf(-1L)
    private var painted = -1L
    override val longValue: Long get() = sample.takeIf { it >= 0L } ?: coarse.longValue

    fun update(position: Long?) {
        if (position != null && position >= 0L) sample = position
    }

    /** A frame callback can run before the recomposition that hides this pane. Freeze
     * the last drawn value, not a newer sample which never reached the visible layer.
     */
    fun markPainted(ms: Long) { painted = ms }

    fun freeze(): LongState = mutableLongStateOf(painted.takeIf { it >= 0L } ?: coarse.longValue)

    fun reset() {
        sample = -1L
        painted = -1L
    }
}

// One 100 ms position publication plus one display frame of scheduling margin.
internal const val WORD_LOOKAHEAD_MS = 120L

/** A short first token can start and finish entirely between two public position ticks.
 * Skip empty timing markers using the existing row index. Never advance a plain LRC line.
 */
internal fun LyricTimeline.upcomingWord(index: Int, position: Long, offset: Int): Int? {
    if (rows.size == 0 || index >= lines.lastIndex) return null
    val source = rows.sourceAt(rows.target(index + 1), null)
    if (source <= index) return null
    val next = lines[source]
    if (!next.hasKrcTiming) return null
    val first = next.words.first()
    if (first.startMs > position + offset + WORD_LOOKAHEAD_MS || next.text.isBlank()) return null
    return source
}

internal data class WordPaint(val screen: LyricFrame, val time: LongState)

/** Earlier voices can outlast a short response. Keep their own end times, without
 * changing which row owns the centered position, gestures or accessibility state.
 */
internal fun LyricLine.needsKrcClock(position: Long): Boolean =
    hasKrcTiming && words.first().startMs <= position + WORD_LOOKAHEAD_MS &&
        position < checkNotNull(lastWordEndMs) && text.isNotBlank()

/** Share a single reader across visible rows. The next onset wakes the reader, but
 * cannot cap the displayed row. Several syllable lines may fit in one public tick.
 * Only the row and remaining second enter composition. Ink and the meter read raw time.
 */
@Composable
internal fun rememberWordPaint(
    state: LazyListState, wheel: LyricWheel?, timeline: LyricTimeline, coarse: LyricFrame, time: LongState, offset: Int,
    visible: Boolean, clock: (() -> Long?)?, seekOwner: (Long) -> Unit, seekRevision: Long,
    panEnd: Long? = null, highlight: Boolean = true, meterSlot: Int? = null
): WordPaint {
    val frame = remember(timeline, time, offset, seekOwner, seekRevision) { WordTime(time) }
    val window by remember(state, wheel, timeline, coarse.index, coarse.interval?.slot, time, offset,
        panEnd, highlight, meterSlot) {
        derivedStateOf(structuralEqualityPolicy()) {
            val ms = time.longValue
            val info = state.layoutInfo
            fun onScreen(item: LazyListItemInfo) =
                item.offset < info.viewportEndOffset && item.offset + item.size > info.viewportStartOffset &&
                    (wheel == null || wheel.canFocus(item.offset + item.size / 2f -
                        (info.viewportStartOffset + info.viewportEndOffset) / 2f))
            fun inView(source: Int) = info.visibleItemsInfo.any { it.key == source && onScreen(it) }
            val next = if (highlight) timeline.upcomingWord(coarse.index, ms, offset)?.takeIf(::inView) else null
            val active = highlight && coarse.interval == null && info.visibleItemsInfo.any {
                val source = it.key as? Int ?: return@any false
                source in 0..coarse.index && onScreen(it) &&
                    timeline.lines.getOrNull(source)?.needsKrcClock(ms + offset) == true
            }
            val scrolling = panEnd != null && ms + offset < panEnd && inView(coarse.index)
            // Changing the line is independent of the fill. Before the first line and
            // on empty markers there is no current key, so check the next real row.
            val boundary = coarse.interval == null &&
                timeline.wheelRemaining(coarse, ms, offset)?.let { it in 1L..WORD_LOOKAHEAD_MS } == true &&
                (coarse.index >= 0 && inView(coarse.index) ||
                    inView(timeline.rows.sourceAt(timeline.rows.target(coarse.index + 1), null)))
            val meter = coarse.interval?.let { interval ->
                // The decoder may already have removed the meter at the last frame.
                // Keep its successor in sync until the corresponding public tick.
                state.bridgeVisible(timeline.rows, meterSlot, interval.slot, wheel) ||
                    interval.endMs - ms in 1L..WORD_LOOKAHEAD_MS && inView(timeline.rows.sourceAt(interval.slot, null))
            } == true
            active || scrolling || boundary || next != null || meter
        }
    }
    val reader = clock?.takeIf { visible && window }
    LaunchedEffect(frame, visible, reader) {
        if (!visible) return@LaunchedEffect
        frame.reset()
        if (reader != null) while (isActive) {
            withFrameNanos { frame.update(reader()) }
        }
    }
    val paint = when {
        !visible -> remember(frame) { frame.freeze() }
        reader != null -> frame
        else -> time
    }
    if (paint === time) return WordPaint(coarse, time)
    val measured by remember(timeline, paint, offset) {
        derivedStateOf(structuralEqualityPolicy()) {
            timeline.screenFrame(paint.longValue, offset, animated = false)
        }
    }
    return WordPaint(measured, paint)
}

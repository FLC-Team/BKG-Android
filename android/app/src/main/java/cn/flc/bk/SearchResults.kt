package cn.flc.bk

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uniffi.bk_core.CollectionInfo

/** The first list slot is a header. Preserve the visible occurrence, even when cards
 * with identical IDs appear in several rows. An unchanged anchor survives a round trip.
 */
internal class SearchPosition(
    val list: LazyListState = LazyListState(),
    private var columns: Int = 1,
    private var anchor: Int = -1
) {
    private var maximumOffset = Int.MAX_VALUE
    private var generation = 0

    /** Use the same occurrence coordinate in the drawer and for in-place resizing.
     * Slot zero is the header. Offsets from a tall cover cannot hide a shorter row.
     */
    fun capture(): SourceLocation {
        val row = list.firstVisibleItemIndex - 1
        val item = when {
            row < 0 -> -1
            anchor >= 0 && anchor / columns == row -> anchor
            else -> row * columns
        }
        return SourceLocation(item, list.firstVisibleItemScrollOffset, columns, generation)
    }

    private fun location(saved: SourceLocation): Pair<Int, Int> {
        anchor = saved.item
        if (anchor < 0) return 0 to saved.offset
        val offset = if (columns == saved.columns) saved.offset else saved.offset.coerceAtMost(maximumOffset)
        return 1 + anchor / columns to offset
    }

    suspend fun restore(saved: SourceLocation) {
        if (saved.generation != generation) return
        val (row, offset) = location(saved)
        list.scrollToItem(row, offset)
    }

    fun resize(next: Int, count: Int, limit: Int) {
        if (count <= 0) return
        maximumOffset = limit
        if (next == columns) return
        val saved = capture()
        columns = next
        val (row, clamped) = location(saved.copy(item = saved.item.coerceAtMost(count - 1)))
        list.requestScrollToItem(row, clamped)
    }

    fun reset() {
        generation++
        anchor = -1
        list.requestScrollToItem(0)
    }

    companion object {
        fun from(saved: SourceLocation?): SearchPosition {
            if (saved == null) return SearchPosition()
            val row = if (saved.item < 0) 0 else 1 + saved.item / saved.columns
            return SearchPosition(LazyListState(row, saved.offset), saved.columns, saved.item)
        }

        val Saver = listSaver<SearchPosition, Int>(
            save = { listOf(it.list.firstVisibleItemIndex, it.list.firstVisibleItemScrollOffset, it.columns, it.anchor) },
            restore = { SearchPosition(LazyListState(it[0], it[1]), it[2], it[3]) }
        )
    }
}

@Composable
internal fun SearchHeading(result: Results) {
    Column(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 10.dp).scrollReveal()) {
        Eyebrow("SEARCH RESULTS")
        Subtitle(if (result.estimated) "已显示 " + result.count + " 条"
            else "共 " + result.total + " 条  ·  已显示 " + result.count + " 条")
    }
}

/** Size the grid against the visible pane, including split view and large fonts. */
@Composable
internal fun SearchCards(
    type: Kind, result: Results, position: SearchPosition, retry: () -> Unit,
    open: (CollectionInfo) -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val columns = ((maxWidth.value + 14) / (156f * scale)).toInt().coerceIn(1, 6)
        val limit = with(LocalDensity.current) { (if (columns == 1) 48.dp else 136.dp).roundToPx() }
        SideEffect { position.resize(columns, result.cards.size, limit) }
        RevealColumn(state = position.list, contentPadding = PaddingValues(bottom = 24.dp)) {
            if (result.count > 0) item { SearchHeading(result) }
            items((result.cards.size + columns - 1) / columns) { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    repeat(columns) { col ->
                        val index = row * columns + col
                        val card = result.cards.getOrNull(index)
                        if (card == null) Spacer(Modifier.weight(1f))
                        else key(index, card.id) {
                            val hint = result.searchCaptions.getOrNull(index).orEmpty().ifBlank { "查看详情" }
                            if (columns == 1) CardRow(card, hint) { open(card) }
                            else Column(Modifier.weight(1f).padding(bottom = 18.dp).scrollReveal()
                                .clip(RoundedCornerShape(12.dp)).coverClick(
                                    onClickLabel = "查看" + type.label, onClick = { open(card) })) {
                                val shape = if (type == Kind.ARTIST) CircleShape else RoundedCornerShape(12.dp)
                                PageCover(card, Modifier.fillMaxWidth().aspectRatio(1f).clip(shape))
                                Text(card.title, Modifier.padding(top = 8.dp, bottom = 2.dp).pageTitle(card),
                                    fontSize = 15.sp, lineHeight = 21.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Subtitle(hint)
                            }
                        }
                    }
                }
            }
            item { Feedback(result, "没有找到匹配的" + type.label + "，换个关键词试试", retry) }
        }
    }
}

/** Display only the server's optional match, without fetching a lyric or retaining it in Track. */
@Composable
internal fun SearchMatch(hint: String, term: String) {
    if (hint.isBlank()) return
    val emphasis = SpanStyle(color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
    val text = buildAnnotatedString {
        append(hint)
        val start = hint.indexOf(term, ignoreCase = true)
        if (start >= 0 && term.isNotEmpty()) addStyle(emphasis, start, start + term.length)
    }
    Text(text, Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, bottom = 12.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, lineHeight = 20.sp,
        maxLines = 2, overflow = TextOverflow.Ellipsis)
}

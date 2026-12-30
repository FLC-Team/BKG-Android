package cn.flc.bk.player

import android.view.KeyEvent
import cn.flc.bk.CreditQuery
import cn.flc.bk.canFindTitle
import cn.flc.bk.searchWord
import cn.flc.bk.shareText
import java.util.IdentityHashMap

/** The same recording can occur repeatedly. Filtering must never renumber a command or
 * move a menu to another copy. The service accepts row indexes for play and removal.
 */
internal data class QueueRow(val index: Int, val song: Track, val first: Int, val occurrence: Int) {
    val key get() = "row:${song.id}#$occurrence"
}

internal class QueueRows(queue: List<Track>) {
    private val first = HashMap<String, Int>()
    val all: List<QueueRow> = buildList(queue.size) {
        val seen = HashMap<String, Int>()
        queue.forEachIndexed { index, song ->
            val occurrence = seen[song.id] ?: 0
            seen[song.id] = occurrence + 1
            add(QueueRow(index, song, first.getOrPut(song.id) { index }, occurrence))
        }
    }
    // Avoid scanning the full list for each secondary occurrence in a restored order.
    // The usual FIFO path never allocates this second index.
    private val byInstance by lazy(LazyThreadSafetyMode.NONE) {
        IdentityHashMap<Track, QueueRow>().apply { all.forEach { putIfAbsent(it.song, it) } }
    }

    /** Keep the full list and row identities intact while searching only display credits. */
    fun filter(query: String, checkActive: () -> Unit = {}): List<QueueRow> {
        if (query.isBlank()) return all
        val credits = CreditQuery(query)
        return all.filter {
            if (it.index % 128 == 0) checkActive()
            credits.matches(it.song)
        }
    }

    /** FIFO operations use the first occurrence per ID. For a restored order the service
     * supplies the actual track instance, which can point at a later occurrence.
     */
    fun priorities(upcoming: List<Track>, indices: List<Int> = emptyList()): QueuePriorities {
        val rows = upcoming.mapIndexedNotNull { i, song ->
            val exact = indices.getOrNull(i)?.let(all::getOrNull)
            if (exact?.song == song) return@mapIndexedNotNull exact
            val original = first[song.id]?.let { all[it] } ?: return@mapIndexedNotNull null
            if (original.song === song) original
            else byInstance[song] ?: original.takeIf { it.song == song }
        }
        return QueuePriorities(rows)
    }
}

internal class QueuePriorities(val rows: List<QueueRow>) {
    private val positions = rows.mapIndexed { index, row -> row.index to (index + 1) }.toMap()
    private val exact = HashMap<String, QueueRow>()
    private val firstQueued = HashMap<String, QueueRow>()
    init {
        rows.forEach { row ->
            exact.putIfAbsent(row.song.id, row)
            firstQueued.putIfAbsent(row.song.queueRecording, row)
        }
    }
    val prefix get() = if (rows.isEmpty()) 0 else rows.size + 2
    fun number(row: QueueRow) = positions[row.index]

    /** Match cancelNext's preference for the exact occurrence in a restored queue. */
    fun actionLabel(row: QueueRow): String {
        val key = row.song.queueRecording
        val target = exact[row.song.id]?.takeIf { it.song.queueRecording == key } ?: firstQueued[key]
        return when {
            number(row) != null -> "取消插播"
            target != null -> "取消第 ${target.index + 1} 首的插播"
            row.first != row.index -> "插播同曲的第 ${row.first + 1} 首"
            else -> "下一首播放"
        }
    }

    fun queued(row: QueueRow) = row.song.queueRecording in firstQueued
}

/** A missing current occurrence is different from a match on another row with the same ID. */
internal fun List<QueueRow>.queuePosition(original: Int, prefix: Int): Int? =
    binarySearchBy(original) { it.index }.takeIf { it >= 0 }?.plus(prefix)

/** Ignore a stale menu or an outgoing row after deletion, a filter change or a new queue.
 * A progress tick and a normal change of the current index leave the command valid.
 */
internal fun PlaybackState.acceptsQueueAction(live: PlaybackState, row: QueueRow, checkPriority: Boolean): Boolean =
    queue == live.queue && queue.getOrNull(row.index) == row.song &&
        (!checkPriority || queueRevision == live.queueRevision && upcoming == live.upcoming)

internal fun Track.queueSearchTitle(): String? = if (canFindTitle()) searchWord(title) else null

/** Search the selected occurrence even if playback has moved on. Reject a retired session
 * (no live queue), replaced row or changed FIFO before forwarding only the checked title.
 */
internal fun PlaybackState.findQueueTitle(
    row: QueueRow, live: PlaybackState?, find: (String) -> Boolean
): Boolean {
    if (live == null || !acceptsQueueAction(live, row, checkPriority = true)) return false
    return find(row.song.queueSearchTitle() ?: return false)
}

/** Recheck the exact occurrence and its public metadata before opening the system
 * chooser. Neither a duplicate id nor the now-playing row identifies the selection.
 */
internal fun PlaybackState.shareQueueSong(row: QueueRow, live: PlaybackState?, share: (Track) -> Boolean): Boolean {
    if (live == null || !acceptsQueueAction(live, row, checkPriority = true)) return false
    return row.song.shareText() != null && share(row.song)
}

internal enum class QueueAction { Play, Details, Enqueue, Cancel, Remove }

/** Physical navigation is local to the queue. Android HOME and media keys belong to the system. */
internal fun queueJump(code: Int, first: Int, visible: Int, size: Int): Int? {
    if (size <= 0) return null
    val step = (visible - 1).coerceAtLeast(1)
    return when (code) {
        KeyEvent.KEYCODE_MOVE_HOME -> 0
        KeyEvent.KEYCODE_MOVE_END -> size - 1
        KeyEvent.KEYCODE_PAGE_UP -> (first - step).coerceAtLeast(0)
        KeyEvent.KEYCODE_PAGE_DOWN -> (first + step).coerceAtMost(size - 1)
        else -> null
    }
}

package cn.flc.bk.player

/** Only show actual ordered turns, history or an already reserved shuffle draw. */
internal fun PlayQueue.knownNext(): Int? {
    if (current == null) return null
    priority.firstOrNull()?.let { return it }
    if (mode == PlayMode.SHUFFLE) return history.getOrNull(cursor + 1)
    return resumeAt?.takeIf { it != index } ?: ((index + 1) % tracks.size)
}

internal fun PlayQueue.knownPrevious(): Int? = when {
    current == null -> null
    mode == PlayMode.SHUFFLE -> history.getOrNull(cursor - 1)
    index == 0 -> tracks.lastIndex
    else -> index - 1
}

internal fun previewNeighbour(state: PlaybackState, direction: Int): Track? {
    if (state.current == null || state.pending != null || state.failed != null) return null
    val forward = direction == 1
    if (!forward && direction != -1) return null
    if (forward && state.upcoming.isNotEmpty()) return state.upcoming.first()
    val hint = if (forward) state.nextRow else state.previousRow
    if (hint != null) return state.queue.getOrNull(hint)
    if (state.mode == PlayMode.SHUFFLE) return null
    return state.queue[(state.currentIndex + direction + state.queue.size) % state.queue.size]
}

/** Ordinary moves refer to queue indices. Priority moves refer to positions in the FIFO.
 * Active-song removal is deferred separately so an undo never needs to resurrect audio.
 */
internal sealed interface QueueEdit {
    data class Move(val from: Int, val to: Int, val priority: Boolean) : QueueEdit
    data class Insert(val song: Track) : QueueEdit
    data class Remove(val index: Int) : QueueEdit
    data class Withdraw(val song: Track) : QueueEdit
    data object ClearPriorities : QueueEdit
    data class Undo(val before: PlayQueue, val previous: LastPlayedRow?) : QueueEdit
}

internal fun PlayQueue.edited(action: QueueEdit): PlayQueue = when (action) {
    is QueueEdit.Move -> move(action.from, action.to, action.priority)
    is QueueEdit.Insert -> if (current == null) this else enqueue(action.song)
    is QueueEdit.Remove -> if (index == action.index) this else remove(action.index)
    is QueueEdit.Withdraw -> cancelNext(action.song)
    QueueEdit.ClearPriorities -> if (priority.isEmpty()) this else copy(priority = emptyList())
    is QueueEdit.Undo -> if (current != null && current == action.before.current &&
        mode == action.before.mode && localOnly == action.before.localOnly) action.before else this
}

internal fun PlaybackState.editMessage(action: QueueEdit): String = when (action) {
    is QueueEdit.Move -> if (action.priority) "已调整插播顺序" else "已调整播放顺序"
    is QueueEdit.Insert -> "已加入插播队列 · 第 ${upcoming.size} 首"
    is QueueEdit.Remove -> "已从播放队列移除"
    is QueueEdit.Withdraw -> "已取消插播"
    QueueEdit.ClearPriorities -> "已清空插播，保留全部歌曲"
    is QueueEdit.Undo -> "已撤销"
}

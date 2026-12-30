package cn.flc.bk.player

import cn.flc.bk.recordingId
import kotlin.random.Random

/** Resolve a cycle against the mode in effect when the command reaches the service. */
internal fun PlayMode.cycled(): PlayMode = PlayMode.entries[(ordinal + 1) % PlayMode.entries.size]

/** Single-song commands may arrive from a search, a favorite or a playlist occurrence.
 * Keep both catalogue IDs in the key. Cloud owners and local grants keep their own row IDs.
 */
internal val Track.queueRecording: String
    get() = when {
        uri != null -> "local:$id"
        id.startsWith("kg:") && cloudAudioId.isEmpty() && cloudName.isEmpty() -> recordingId.lowercase()
        else -> "source:$id"
    }

/** A proposal can be previewed or discarded without consuming any queue or shuffle turns. */
internal data class Choice(
    val base: PlayQueue,
    val index: Int,
    val direct: Boolean = false,
    val priorityCount: Int = 0,
    val historyIndex: Int? = null,
    val newRound: Boolean = false,
    val direction: Int = 0,
    val skipped: Set<Int> = emptySet(),
    // A direct selection fulfils only the priority turn that existed when it was requested.
    val queuedSelection: Boolean = direct && index in base.priority,
    // Transport and replay keep the current occurrence's restriction, never a sibling's.
    val localOnly: Boolean = base.localOnly && index == base.index
) {
    val track: Track get() = base.tracks[index]

    /** An explicit row from another queue or a replacement local grant needs its own decoder. */
    fun reselects(order: PlayQueue) = direct && base === order && index == order.index && order.current != null

    /** Appending, withdrawing a turn or switching mode never changes track ordinals. Preserve the
     * consumed prefix, and detach a direct selection from a cancelled (possibly re-added) turn.
     */
    fun afterEdit(updated: PlayQueue): Choice {
        if (base === updated) return this
        val consumed = if (priorityCount == 0 || base.priority === updated.priority) priorityCount else {
            val remaining = updated.priority.take(priorityCount).toHashSet()
            base.priority.take(priorityCount).count { it in remaining }
        }
        // Keep the pending row, including its FIFO prefix, across mode changes. A history
        // cursor or new-round proposal must not leak into a later, independent shuffle.
        val sameMode = base.mode == updated.mode
        return copy(base = updated, priorityCount = consumed, queuedSelection = queuedSelection && index in updated.priority,
            historyIndex = if (sameMode) historyIndex else null, newRound = sameMode && newRound,
            skipped = if (sameMode) skipped else emptySet())
    }

    /** Reversing an uncommitted skip back to the precise live occurrence can keep its decoder.
     * A new playlist, explicit replay, active-row removal or intentional priority replay cannot.
     */
    fun reversesNavigation(order: PlayQueue, previous: Choice?, direction: Int): Boolean =
        previous != null && previous.direction == -direction && previous.index != order.index &&
            previous.base === order && base === order && index == order.index && !direct &&
            priorityCount == 0 && !newRound && historyIndex == null

    /** Apply a deletion from the visible queue without replacing an in-flight decoder. The
     * candidate may have inserted a new song or proposed removing the current one. Match exact
     * occurrences, not hashes, and never project old indices into an independent play-all request.
     */
    fun afterRemoval(previous: PlayQueue, row: Int, updated: PlayQueue): Choice? {
        if (base.index < 0 && !base.removingCurrent) return this
        if (!base.removingCurrent && (base.index != previous.index || base.current?.id != previous.current?.id)) {
            return this
        }
        val removed = if (base.tracks === previous.tracks) row else {
            val id = previous.tracks[row].id
            var occurrence = (0 until row).count {
                (!base.removingCurrent || it != previous.index) && previous.tracks[it].id == id
            }
            val exact = base.tracks.indexOfFirst { it.id == id && occurrence-- == 0 }
            if (exact >= 0) exact else {
                // A newly selected search result may still be loading when a playlist alias
                // is queued and then removed. Only map an unambiguous one-to-one recording.
                val key = previous.tracks[row].queueRecording
                if (previous.tracks.indices.any { it != row && previous.tracks[it].queueRecording == key }) return this
                base.tracks.indices.singleOrNull { base.tracks[it].queueRecording == key } ?: return this
            }
        }
        if (index == removed) return null
        fun shift(i: Int) = if (i > removed) i - 1 else i
        return copy(
            base = if (base === previous) updated else base.remove(removed),
            index = shift(index),
            priorityCount = base.priority.take(priorityCount).count { it != removed },
            historyIndex = historyIndex?.let { i -> i - base.history.take(i).count { it == removed } },
            skipped = skipped.filterNot { it == removed }.mapTo(mutableSetOf(), ::shift)
        )
    }

    /** Called exactly once when this source is ready. Retain duplicate playlist occurrences by index. */
    fun confirm(): PlayQueue {
        val priority = if (queuedSelection) base.priority.filterNot { it == index } else base.priority.drop(priorityCount)
        val returnTo = when {
            base.mode != PlayMode.LOOP -> null
            direction > 0 && priorityCount > 0 && base.priority.getOrNull(priorityCount - 1) == index ->
                base.afterPriority()
            index == base.index && direction == 0 -> base.resumeAt
            else -> null
        }
        val queue = base.copy(index = index, priority = priority, removingCurrent = false, localOnly = localOnly,
            resumeAt = returnTo)
        if (queue.mode != PlayMode.SHUFFLE) return queue
        if (historyIndex != null && queue.history.getOrNull(historyIndex) == index) {
            return queue.copy(cursor = historyIndex)
        }
        val pool = if (newRound) queue.tracks.indices.toSet() else queue.remaining
        val history = when {
            queue.history.getOrNull(queue.cursor) == index -> queue.history
            direction < 0 -> (listOf(index) + queue.history).take(200)
            else -> (queue.history.take(queue.cursor + 1) + index).takeLast(200)
        }
        val cursor = when {
            queue.history.getOrNull(queue.cursor) == index -> queue.cursor
            direction < 0 -> 0
            else -> history.lastIndex
        }
        return queue.copy(remaining = pool - index, history = history, cursor = cursor)
    }
}

internal data class PlayQueue(
    val tracks: List<Track> = emptyList(),
    val index: Int = -1,
    val mode: PlayMode = PlayMode.LOOP,
    val priority: List<Int> = emptyList(),
    val remaining: Set<Int> = emptySet(),
    val history: List<Int> = emptyList(),
    val cursor: Int = -1,
    // A transactional replacement has no cursor until confirmation, like a new playlist.
    // Only the former still belongs to the displayed queue. Never persisted.
    val removingCurrent: Boolean = false,
    // An explicit local-match play belongs to the confirmed occurrence, not the recording ID.
    val localOnly: Boolean = false,
    // Position in the original list to continue from once the temporary FIFO is spent.
    val resumeAt: Int? = null
) {
    val current: Track? get() = tracks.getOrNull(index)

    /** A new shuffle session starts with the already confirmed song marked heard. */
    fun withMode(value: PlayMode): PlayQueue {
        if (value == mode) return this
        val shuffle = value == PlayMode.SHUFFLE
        val heard = shuffle && current != null
        return copy(
            mode = value,
            resumeAt = null,
            remaining = if (shuffle) tracks.indices.toSet() - index else emptySet(),
            history = if (heard) listOf(index) else emptyList(),
            cursor = if (heard) 0 else -1
        )
    }

    fun at(row: Int): Choice? = if (row in tracks.indices) Choice(this, row, direct = true) else null

    /** An explicit file number selects its own row. A catalogue result without a file number
     * prefers the active occurrence, then an already requested turn, then a matching row.
     */
    private fun occurrence(track: Track): Int {
        val key = track.queueRecording
        val live = current?.queueRecording == key
        val explicit = track.id != track.recordingId
        if (live && (!explicit || current?.id == track.id)) return index
        val exact = tracks.indexOfFirst { it.id == track.id && it.queueRecording == key }
        if (explicit && exact >= 0) return exact
        if (live) return index
        priority.firstOrNull { tracks[it].queueRecording == key }?.let { return it }
        return if (exact >= 0) exact else tracks.indexOfFirst { it.queueRecording == key }
    }

    /** Reuse an existing position, inserting a new selection immediately after the active row. */
    fun select(track: Track, localOnly: Boolean = false): Choice {
        val row = occurrence(track)
        if (row >= 0) {
            // A new read grant can replace a revoked one without changing the local row identity.
            val base = if (track.uri != null && tracks[row].uri != null && track.uri != tracks[row].uri) {
                copy(tracks = tracks.map { if (it.id == track.id && it.uri != null) track else it })
            } else this
            return Choice(base, row, direct = true, localOnly = localOnly)
        }
        val slot = index + 1
        fun shift(i: Int) = if (i >= slot) i + 1 else i
        val updated = copy(
            tracks = tracks.toMutableList().apply { add(slot, track) },
            priority = priority.map(::shift),
            resumeAt = resumeAt?.let(::shift),
            remaining = if (mode == PlayMode.SHUFFLE) remaining.map(::shift).toSet() + slot else remaining,
            history = history.map(::shift)
        )
        return Choice(updated, slot, direct = true, localOnly = localOnly)
    }

    /** Insertion priority is FIFO and independent of the original album or playlist ordering. */
    fun enqueue(track: Track): PlayQueue {
        val key = track.queueRecording
        if (priority.any { tracks[it].queueRecording == key }) return this
        val exact = tracks.indexOfFirst { it.id == track.id && it.queueRecording == key }
        val row = if (exact >= 0) exact else tracks.indexOfFirst { it.queueRecording == key }
        return if (row >= 0) copy(priority = priority + row)
        else copy(
            tracks = tracks + track,
            priority = priority + tracks.size,
            remaining = if (mode == PlayMode.SHUFFLE) remaining + tracks.size else remaining
        )
    }

    /** Preserve the requested file number and FIFO insertion order in linear time. */
    fun enqueueAll(batch: List<Track>): PlayQueue {
        if (batch.isEmpty()) return this
        if (batch.size == 1) return enqueue(batch.first())
        val existing = HashMap<String, Int>(tracks.size)
        val first = HashMap<String, Int>(tracks.size)
        tracks.forEachIndexed { index, song ->
            existing.putIfAbsent(song.id, index)
            first.putIfAbsent(song.queueRecording, index)
        }
        val queued = priority.mapTo(hashSetOf()) { tracks[it].queueRecording }
        val additions = mutableListOf<Track>()
        val requested = mutableListOf<Int>()
        for (song in batch) {
            val key = song.queueRecording
            if (!queued.add(key)) continue
            val exact = existing[song.id]?.takeIf { tracks[it].queueRecording == key }
            requested += exact ?: first[key] ?: (tracks.size + additions.size).also { additions.add(song) }
        }
        if (requested.isEmpty()) return this
        val expanded = if (additions.isEmpty()) tracks else tracks + additions
        return copy(
            tracks = expanded, priority = priority + requested,
            remaining = if (mode == PlayMode.SHUFFLE && additions.isNotEmpty()) {
                remaining + (tracks.size until expanded.size)
            } else remaining
        )
    }

    /** An empty queue plays the first selection and queues the rest only after that source is ready. */
    fun initialBatch(batch: List<Track>): Choice? {
        if (tracks.isNotEmpty() || batch.isEmpty()) return null
        val base = enqueueAll(batch)
        return Choice(base.copy(priority = base.priority.drop(1)), 0)
    }

    /** A legacy queue can contain more than one pending occurrence of the same recording.
     * Withdraw only the indicated turn, preserving the remaining order.
     */
    fun cancelNext(track: Track): PlayQueue {
        val key = track.queueRecording
        val target = priority.firstOrNull { tracks[it] === track }
            ?: priority.firstOrNull { tracks[it].id == track.id && tracks[it].queueRecording == key }
            ?: priority.firstOrNull { tracks[it].queueRecording == key }
            ?: return this
        return copy(priority = priority - target)
    }

    /** Reserve the ordinary successor, skipping the contiguous run already in the FIFO.
     * It is only committed when an insertion actually starts, never on a failed preview.
     */
    fun afterPriority(): Int? {
        if (index !in tracks.indices || mode != PlayMode.LOOP) return null
        val start = resumeAt ?: ((index + 1) % tracks.size)
        if (start !in priority) return start
        val queued = priority.toHashSet()
        var row = start
        repeat(queued.size) {
            row = (row + 1) % tracks.size
            if (row !in queued) return row
        }
        return null
    }

    /** Move one occurrence, never all matching recordings. A priority move is independent
     * of the playlist. A playlist move preserves the decoder, shuffle cursor and FIFO order.
     */
    fun move(from: Int, to: Int, inPriority: Boolean): PlayQueue {
        val range = if (inPriority) priority.indices else tracks.indices
        if (from == to || from !in range || to !in range) return this
        if (inPriority) return copy(priority = priority.toMutableList().apply { add(to, removeAt(from)) })
        fun shift(i: Int): Int = when {
            i == from -> to
            from < to && i in (from + 1)..to -> i - 1
            from > to && i in to until from -> i + 1
            else -> i
        }
        return copy(
            tracks = tracks.toMutableList().apply { add(to, removeAt(from)) },
            index = shift(index), priority = priority.map(::shift), resumeAt = resumeAt?.let(::shift),
            remaining = remaining.mapTo(linkedSetOf(), ::shift), history = history.map(::shift)
        )
    }

    /** Propose a successor without changing the original order or spending a shuffle turn on failure. */
    fun replacement(votes: ShuffleVotes): Choice? {
        if (tracks.size <= 1 || current == null) return null
        val next = remove(index).copy(removingCurrent = true)
        if (mode == PlayMode.SHUFFLE) return next.navigate(1, votes = votes)
        val successor = index % next.tracks.size
        return Choice(next, successor, direction = 1,
            priorityCount = if (next.priority.firstOrNull() == successor) 1 else 0)
    }

    /** Remap every occurrence once, including any cursor that has walked backwards in history. */
    fun remove(row: Int): PlayQueue {
        if (row !in tracks.indices) return this
        fun shift(i: Int) = when {
            i == row -> -1
            i > row -> i - 1
            else -> i
        }
        fun remap(ids: Collection<Int>) = ids.filterNot { it == row }.map(::shift)
        return copy(
            tracks = tracks.toMutableList().apply { removeAt(row) },
            index = shift(index),
            resumeAt = when {
                row == index || tracks.size <= 1 -> null
                resumeAt == row -> row % (tracks.size - 1)
                else -> resumeAt?.let(::shift)
            },
            localOnly = localOnly && row != index,
            priority = remap(priority),
            remaining = remap(remaining).toSet(),
            history = remap(history),
            cursor = cursor - history.take(cursor + 1).count { it == row }
        )
    }

    /** Repeated skips move from the pending target. Only a natural end observes single repeat.
     * Rejected sources stay excluded everywhere. Only an explicit FIFO turn may repeat the
     * predecessor during recovery, never a wraparound, a history entry or a shuffle draw.
     */
    fun navigate(
        direction: Int,
        auto: Boolean = false,
        pending: Choice? = null,
        votes: ShuffleVotes = ShuffleVotes(),
        random: Random = Random.Default,
        excluded: Set<String> = emptySet(),
        predecessor: String? = null
    ): Choice? {
        if (tracks.isEmpty() || direction != 1 && direction != -1) return null
        fun eligible(row: Int, queued: Boolean = false): Boolean {
            if (excluded.isEmpty() && predecessor == null) return true
            val key = tracks[row].navigationKey
            return key !in excluded && (queued || key != predecessor)
        }
        if (auto && mode == PlayMode.SINGLE && current != null) return Choice(this, index).takeIf { eligible(index) }
        val from = pending?.index ?: index
        val continuing = pending?.takeIf { it.direction == direction }
        if (mode == PlayMode.SHUFFLE && pending?.direction == -direction && current != null && eligible(index)) {
            return Choice(this, index)
        }
        val skipped = when {
            mode != PlayMode.SHUFFLE -> emptySet()
            continuing != null -> {
                val visited = continuing.skipped + continuing.index
                // Fast manual taps can traverse the entire queue before any deck is ready.
                // Reopen earlier proposals, keeping the latest row out of the next draw. Do
                // not reset the priority cursor or relax a failed source's exclusion budget.
                if (!auto && excluded.isEmpty() && visited.size == tracks.size) setOf(continuing.index)
                else visited
            }
            pending?.direct == true && pending.index != index -> setOf(pending.index)
            else -> emptySet()
        }
        if (direction > 0) {
            // The prefix is speculative until confirmation. A second press from a regular row
            // must not restart the still-visible FIFO, even after earlier insertions were removed.
            for (pos in (continuing?.priorityCount ?: 0) until priority.size) {
                val row = priority[pos]
                if ((pending?.queuedSelection == true && pending.index == row) || !eligible(row, queued = true)) continue
                return Choice(this, row, priorityCount = pos + 1, direction = direction, skipped = skipped)
            }
        }
        val taken = if (direction > 0) priority.size else 0
        if (mode != PlayMode.SHUFFLE) {
            // Only a confirmed insertion interrupts the ordinary sequence. Consecutive
            // skips before READY continue from the displayed candidate, even beyond FIFO.
            val resume = resumeAt.takeIf { pending == null && direction > 0 && mode == PlayMode.LOOP }
            var row = resume?.minus(1) ?: from
            repeat(tracks.size) {
                row = if (row < 0 && direction < 0) tracks.lastIndex
                else (row + direction + tracks.size) % tracks.size
                if (eligible(row) && (resume == null || row != from || tracks.size == 1))
                    return Choice(this, row, priorityCount = taken, direction = direction)
            }
            return null
        }
        var h = (pending?.historyIndex ?: cursor) + direction
        while (h in history.indices) {
            if (history[h] !in skipped && eligible(history[h])) {
                return Choice(this, history[h], priorityCount = taken, historyIndex = h,
                    direction = direction, skipped = skipped)
            }
            h += direction
        }
        // A second press on the last pending draw must not choose that same pending row.
        // Propose a new round only. Confirmation keeps every skipped row available in that round.
        fun untried(row: Int) = row !in skipped && eligible(row)
        val available = remaining.filter(::untried)
        val newRound = available.isEmpty()
        val pool = if (newRound) tracks.indices.filter(::untried) else available
        if (pool.isEmpty()) return null
        // Playlist file IDs distinguish rows, not recordings. Defer siblings while alternatives remain.
        val recording = current?.recordingId
        val alternatives = pool.filterNot { tracks[it].recordingId == recording }.ifEmpty { pool }
        val choices = if (skipped.isEmpty()) alternatives else {
            val tried = skipped.mapTo(hashSetOf()) { tracks[it].recordingId }
            alternatives.filterNot { tracks[it].recordingId in tried }.ifEmpty { alternatives }
        }
        val row = votes.draw(choices, tracks, current, random)
        return Choice(this, row, priorityCount = taken, newRound = newRound, direction = direction,
            skipped = skipped)
    }
}

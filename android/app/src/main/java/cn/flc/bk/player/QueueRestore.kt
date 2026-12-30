package cn.flc.bk.player

import android.content.SharedPreferences

/** This device-wide preference changes the next account load, never a running player. */
internal enum class QueueRestore(val key: String, val label: String) {
    FULL("queueAndPosition", "队列和进度"),
    QUEUE("queue", "仅队列"),
    NONE("none", "不恢复");

    companion object {
        const val PREFERENCE = "queueRestore"

        fun fromKey(value: String?) = entries.find { it.key == value }
    }
}

internal fun SharedPreferences.queueRestore(): QueueRestore = try {
    QueueRestore.fromKey(getString(QueueRestore.PREFERENCE, null)) ?: QueueRestore.FULL
} catch (_: ClassCastException) {
    // A malformed preference must not prevent a valid queue from loading.
    QueueRestore.FULL
}

/** Owned by one account's serialized disk worker. The service reconnects to the visible
 * in-process snapshot, so stopping or reattaching cannot expose a suppressed queue or seek.
 */
internal class QueueRecovery(private val mode: QueueRestore) {
    private var hidden = mode == QueueRestore.NONE
    private var original: QueueSnapshot? = null
    private var edited = false

    /** Start queue-only playback as a new turn. Keep the queue's duplicate rows, shuffle
     * history and votes, but no elapsed time, coverage or history claim from the old turn.
     */
    fun open(snapshot: QueueSnapshot): QueueSnapshot = when (mode) {
        QueueRestore.FULL -> snapshot
        QueueRestore.NONE -> QueueSnapshot()
        QueueRestore.QUEUE -> {
            original = snapshot.takeIf { it.order.current != null }
            QueueSnapshot(order = snapshot.order, votes = snapshot.votes,
                lastPlayed = snapshot.lastPlayed?.withoutProgress())
        }
    }

    /** An idle teardown, failure or mode change must not save an empty projection over a
     * hidden queue. Preserve the old checkpoint across edits that keep the same occurrence.
     * A confirmed replacement, explicit clear or fresh progress retires that checkpoint.
     */
    fun forStorage(next: QueueSnapshot): QueueSnapshot? {
        if (hidden) {
            if (next.order.current == null) return null
            hidden = false
        }
        val previous = original ?: return next
        if (next.order.current !== previous.order.current || next.order.localOnly != previous.order.localOnly ||
            next.positionMs != 0L ||
            next.listenedMs != 0L || next.reported || next.covered.isNotEmpty()) {
            original = null
            return next
        }
        // Expired votes alone are not an edit. Once edited, reverting to the initial order
        // must also reach disk, including after an earlier failed write.
        if (!edited && next.order == previous.order) return null
        edited = true
        val remapped = previous.lastPlayed?.remap(previous.order, next.order)
        return previous.copy(order = next.order, votes = next.votes,
            lastPlayed = remapped?.takeIf { it.withoutProgress() == next.lastPlayed })
    }
}

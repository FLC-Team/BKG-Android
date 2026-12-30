package cn.flc.bk.player

import android.view.KeyEvent
import cn.flc.bk.SongArtist
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class QueueRowsTest {
    private val a = Track("a", "同名", "甲", "合辑", artists = listOf(SongArtist("甲"), SongArtist("乙")))
    private val b = Track("b", "同名", "丙", "另一张")
    private val copy = a.copy(album = "复刻")
    private val songs = listOf(a, b, a, copy)
    private val source = QueueRows(songs)

    @Test fun sameNameAndRepeatedIdsKeepOriginalIndexesKeysAndFifoNumbers() {
        val order = PlayQueue(songs, 2).enqueueAll(listOf(b, copy, a))
        val priority = source.priorities(order.priority.map { songs[it] })
        assertEquals(listOf(1, 0), priority.rows.map { it.index })
        assertEquals(listOf(2, 1, null, null), source.all.map(priority::number))
        assertEquals(4, source.all.distinctBy { it.key }.size)
        assertEquals(listOf(0, 2, 3), source.filter("乙").map { it.index })
        assertEquals(source.all[3].key, source.filter("复刻").single().key)
        assertEquals("取消第 1 首的插播", priority.actionLabel(source.all[2]))
        assertEquals("插播同曲的第 1 首", source.priorities(emptyList()).actionLabel(source.all[3]))
        assertEquals(listOf(1), order.cancelNext(copy).priority)
        assertEquals(2, order.at(source.filter("合辑")[1].index)?.index)
        assertEquals(listOf(a, b, a), order.remove(source.filter("复刻").single().index).tracks)
    }

    @Test fun restoredPriorityUsesTheActualLaterInstanceWithoutMarkingEveryDuplicate() {
        val queued = a.copy()
        val existing = QueueRows(listOf(a, queued, b))
        val priority = existing.priorities(listOf(queued, b))
        assertEquals(listOf(null, 1, 2), existing.all.map(priority::number))
        assertEquals("取消第 2 首的插播", priority.actionLabel(existing.all[0]))
        assertFalse(existing.priorities(listOf(Track("x", "同名"))).queued(existing.all[0]))
    }

    @Test fun locationUsesTheConfirmedOccurrenceAndOnlyAddsTheVisibleSection() {
        val prefix = source.priorities(listOf(b, a)).prefix
        assertEquals(4, prefix)
        assertEquals(6, source.all.queuePosition(2, prefix))
        assertEquals(1, source.filter("乙").queuePosition(2, 0))
        assertNull(source.filter("复刻").queuePosition(2, 0))
        assertNull(source.all.queuePosition(-1, prefix))
        assertNull(source.all.queuePosition(4, prefix))
        assertEquals(0, source.priorities(emptyList()).prefix)
        assertSame(source.all, source.filter("  "))
    }

    @Test fun staleMenuOrCancelledPriorityCannotTargetTheReplacementAtTheSamePosition() {
        val old = PlaybackState(songs, 1, upcoming = listOf(a))
        val row = source.all[2]
        assertTrue(old.acceptsQueueAction(old.copy(currentIndex = 0, positionMs = 1200), row, true))
        assertFalse(old.acceptsQueueAction(old.copy(queue = listOf(b, a, a)), row, false))
        assertFalse(old.acceptsQueueAction(old.copy(queue = songs + a), row, false))
        assertFalse(old.acceptsQueueAction(old, row.copy(index = 1), false))
        assertFalse(old.acceptsQueueAction(old.copy(upcoming = emptyList()), row, true))
        assertFalse(old.acceptsQueueAction(old.copy(queueRevision = 2), row, true))
        assertTrue(old.acceptsQueueAction(old.copy(upcoming = emptyList()), row, false))
    }

    @Test fun longListFilteringCanCancelAndNeverSearchesSourceKeys() {
        val queue = QueueRows(List(4097) { Track("fixture:$it", "样本 $it", if (it % 2 == 0) "甲" else "乙") })
        assertEquals(2048, queue.filter("甲").queuePosition(4096, 0))
        assertTrue(queue.filter("fixture").isEmpty())
        var calls = 0
        assertThrows(CancellationException::class.java) {
            queue.filter("样本") { if (++calls == 3) throw CancellationException() }
        }
        assertEquals(3, calls)
    }

    @Test fun pageMovementHasOneRowOfOverlapAndIgnoresSystemKeys() {
        fun jump(key: Int, first: Int = 500, visible: Int = 12) = queueJump(key, first, visible, 1024)
        assertEquals(0, jump(KeyEvent.KEYCODE_MOVE_HOME))
        assertEquals(1023, jump(KeyEvent.KEYCODE_MOVE_END))
        assertEquals(489, jump(KeyEvent.KEYCODE_PAGE_UP))
        assertEquals(511, jump(KeyEvent.KEYCODE_PAGE_DOWN))
        assertEquals(0, jump(KeyEvent.KEYCODE_PAGE_UP, 0))
        assertEquals(1023, jump(KeyEvent.KEYCODE_PAGE_DOWN, 1023))
        assertEquals(501, jump(KeyEvent.KEYCODE_PAGE_DOWN, visible = 1))
        assertNull(jump(KeyEvent.KEYCODE_HOME))
        assertNull(jump(KeyEvent.KEYCODE_MEDIA_NEXT))
        assertNull(queueJump(KeyEvent.KEYCODE_MOVE_END, 0, 0, 0))
    }
}

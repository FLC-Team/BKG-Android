package cn.flc.bk.player

import cn.flc.bk.asPlaylistRow
import org.junit.Assert.*
import org.junit.Test

/** Synthetic search metadata and occurrences of the same recording in different playlists. */
class QueueSelectionTest {
    private val hash = "ab".repeat(16)
    private val search = Track("kg:$hash:1:2", "曲库样本", hash = hash, audioId = "1", albumId = "2")
    private fun entry(id: String) = search.copy(fileId = id).asPlaylistRow()
    private val first = entry("10")
    private val second = entry("20")
    private val other = Track("other", "其他")
    private val rows = listOf(first, other, second, search)

    @Test fun externalSelectionFindsThePlayingOccurrenceButExactRowsStayIndependent() {
        val order = PlayQueue(rows, 2).withMode(PlayMode.SHUFFLE)
        val query = search.copy(id = "kg:${hash.uppercase()}:1:2", hash = hash.uppercase(), title = "另一种显示")
        for (alias in listOf(search, query, entry("75"), second.copy(title = "新标题"))) {
            val selection = order.select(alias)
            assertTrue(selection.reselects(order))
            assertSame(second, selection.track)
            assertSame(rows, selection.base.tracks)
            assertEquals(order, selection.confirm())
        }
        assertEquals(0, order.select(first).index)
        assertFalse(order.select(first).reselects(order))
        assertFalse(order.at(3)!!.reselects(order))
        assertFalse(order.copy().at(2)!!.reselects(order))
        assertFalse(Choice(order, 2, direction = 1).reselects(order))
        assertEquals(listOf(2, 0), order.at(0)!!.confirm().history)
        val duplicates = PlayQueue(listOf(search, other, search.copy()), 2)
        assertTrue(duplicates.select(search).reselects(duplicates))
        assertFalse(duplicates.at(0)!!.reselects(duplicates))
    }

    @Test fun anAliasUsesAnExistingRowAndOnlyFulfilsTheRequestedTurn() {
        val order = PlayQueue(rows.take(3), 1)
        val proposal = order.select(search)
        assertEquals(0, proposal.index)
        assertSame(order, proposal.base)
        val later = Track("later", "后来")
        val batch = listOf(second, first, search, later, entry("30"))
        val queued = order.enqueueAll(batch)
        assertEquals(batch.fold(order) { queue, song -> queue.enqueue(song) }, queued)
        assertEquals(listOf(2, 3), queued.priority)
        assertEquals(order.tracks + later, queued.tracks)
        assertSame(queued, queued.enqueue(search))
        assertSame(queued, queued.enqueueAll(batch))
        val selected = queued.select(search)
        assertEquals(2, selected.index)
        assertEquals(listOf(3), selected.confirm().priority)
        assertEquals(listOf(2, 3), queued.at(0)!!.confirm().priority)
        val cancelled = queued.cancelNext(search)
        val readded = cancelled.enqueue(second)
        assertEquals(listOf(3, 2), selected.afterEdit(cancelled).afterEdit(readded).confirm().priority)
        assertEquals(listOf(0), proposal.afterEdit(order.enqueue(first)).confirm().priority)
    }

    @Test fun removingAnInsertedAliasRetiresItsProvisionalSelectionButLeavesAnIndependentListAlone() {
        val original = PlayQueue(listOf(other, Track("later", "后来")), 0)
        val pending = original.select(search)
        val visible = original.enqueue(second)
        val updated = visible.remove(2)
        val staged = pending.afterEdit(pending.base.enqueue(second))
        assertEquals(listOf(1), staged.base.priority)
        assertNull(staged.afterRemoval(visible, 2, updated))
        val independent = PlayQueue(listOf(search, other)).at(0)!!
        assertSame(independent, independent.afterRemoval(visible, 2, updated))
        val siblings = PlayQueue(rows, 1)
        val exact = siblings.select(first)
        assertEquals(first, exact.afterRemoval(siblings, 2, siblings.remove(2))?.track)
    }

    @Test fun restoredAliasesShowAndWithdrawOnlyTheChosenPriorityRow() {
        val legacy = PlayQueue(rows, 1, priority = listOf(2, 0))
        val order = QueueSnapshot.decode(QueueSnapshot(legacy).encode()).order
        val source = QueueRows(order.tracks)
        val next = source.priorities(order.priority.map { order.tracks[it] })
        assertEquals(listOf(2, 0), next.rows.map { it.index })
        assertTrue(next.queued(source.all[3]))
        assertEquals("取消第 3 首的插播", next.actionLabel(source.all[3]))
        assertEquals("取消插播", next.actionLabel(source.all[0]))
        assertEquals(listOf(2), order.cancelNext(first).priority)
        assertEquals(listOf(0), order.cancelNext(search).priority)
        assertEquals(listOf(0), order.select(search).confirm().priority)
        assertEquals(listOf(2), order.select(first).confirm().priority)
        assertEquals(rows, order.tracks)
    }

    @Test fun sourcesAndCatalogueVersionsStayIndependentEvenWhenTheHashesCoincide() {
        val cloud = Track("cloud:owner1:1:$hash:8", "云端", hash = hash, cloudAudioId = "1")
        val cloud2 = cloud.copy(id = "cloud:owner2:1:$hash:8")
        val local = Track("local:1", "本机", uri = "content://media/item/1", hash = hash)
        val album = search.copy(id = "kg:$hash:1:3", albumId = "3")
        val audio = search.copy(id = "kg:$hash:4:2", audioId = "4")
        val separate = listOf(cloud, cloud2, local, album, audio)
        val order = PlayQueue(listOf(first, other), 0)
        for (song in separate) {
            val selection = order.select(song)
            assertEquals(1, selection.index)
            assertEquals(listOf(first, song, other), selection.base.tracks)
        }
        val batch = order.enqueueAll(listOf(search, second) + separate)
        assertEquals(listOf(0, 2, 3, 4, 5, 6), batch.priority)
        assertEquals(order.tracks + separate, batch.tracks)
        val files = PlayQueue(listOf(local, other), 0)
        val updated = files.select(local.copy(uri = "content://media/item/2"))
        assertFalse(updated.reselects(files))
        assertEquals("content://media/item/2", updated.track.uri)
        assertEquals("content://media/item/1", files.current?.uri)
    }
}

package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class QueueTitleSearchTest {
    private val playing = Track("kg:playing", "当前曲目")
    private val first = Track("kg:repeat", "普通条目", "甲")
    private val next = first.copy(title = "  插播标题  ", artist = "乙", album = "专辑二")
    private val queue = PlaybackState(listOf(playing, first, next), 0, positionMs = 8_000,
        upcoming = listOf(next), queueRevision = 19)
    private val source = QueueRows(queue.queue)
    private val fifo = source.priorities(queue.upcoming).rows.single()
    private val requests = mutableListOf<String>()
    private val find: (String) -> Boolean = { requests.add(it) }

    @Test fun searchesTheChosenOccurrenceWithoutFollowingTheCurrentOrPreparingTrack() {
        val before = queue.copy()
        assertEquals(2, fifo.index)
        assertSame(fifo, source.filter("专辑二").single())
        assertTrue(queue.findQueueTitle(fifo, queue, find))
        assertTrue(queue.findQueueTitle(source.all[1], queue.copy(positionMs = 8_050, pending = next), find))
        assertTrue(queue.findQueueTitle(fifo, queue.copy(currentIndex = 1, playbackTurn = 2), find))
        assertEquals(listOf("插播标题", "普通条目", "插播标题"), requests)
        assertEquals(before, queue)
        assertFalse(queue.findQueueTitle(fifo, queue) { false })
    }

    @Test fun rejectsMissingSessionOrChangedQueueEvenAfterAnIdenticalReinsert() {
        for (live in listOf(null, queue.copy(upcoming = emptyList()), queue.copy(upcoming = listOf(first)),
            queue.copy(queueRevision = queue.queueRevision + 2), queue.copy(queue = listOf(playing, next, first)),
            queue.copy(queue = queue.queue.dropLast(1)))) {
            assertFalse(queue.findQueueTitle(fifo, live, find))
        }
        assertFalse(queue.findQueueTitle(fifo.copy(index = 1), queue, find))
        assertTrue(requests.isEmpty())
    }

    @Test fun shareKeepsTheSelectedOccurrenceAndRejectsPrivateOrStaleRows() {
        val shared = mutableListOf<Track>()
        val share: (Track) -> Boolean = { shared.add(it) }
        val playingAnother = queue.copy(currentIndex = 1, playbackTurn = 17, positionMs = 300)
        assertTrue(queue.shareQueueSong(fifo, playingAnother, share))
        assertSame(next, shared.single())
        assertFalse(queue.shareQueueSong(fifo, null, share))
        assertFalse(queue.shareQueueSong(fifo.copy(index = 1), queue, share))
        assertFalse(queue.shareQueueSong(fifo, queue.copy(queueRevision = 22), share))
        assertFalse(queue.shareQueueSong(fifo, queue.copy(upcoming = emptyList()), share))
        assertFalse(queue.shareQueueSong(fifo, queue) { false })
        for (song in listOf(first.copy(id = "cloud:1"), first.copy(cloudName = "云文件"),
            first.copy(title = "content://media/external/audio/media/3"),
            first.copy(id = "local:3", title = "目录/样本", uri = "content://media/external/audio/media/3"))) {
            val panel = PlaybackState(listOf(song), 0)
            assertFalse(panel.shareQueueSong(QueueRows(panel.queue).all.single(), panel, share))
        }
        assertEquals(listOf(next), shared)
    }

    @Test fun onlyForwardAllowedTitlesEvenWhenAnActionBypassesTheMenu() {
        val uri = "content://media/external/audio/media/3"
        val local = Track("local:$uri", " 本地标题 ", artist = "甲", uri = uri)
        assertEquals("本地标题", local.queueSearchTitle())
        val panel = queue.copy(queue = listOf(local), upcoming = emptyList())
        assertTrue(panel.findQueueTitle(QueueRows(panel.queue).all.single(), panel, find))
        for (song in listOf(playing.copy(id = "cloud:1"), playing.copy(cloudName = "合成文件"),
            playing.copy(id = "restricted:1"), playing.copy(title = "密码：示例"), playing.copy(title = uri),
            playing.copy(title = "示".repeat(257)), playing.copy(title = " "), playing.copy(uri = uri),
            local.copy(title = "目录/文件"), local.copy(title = "示例.wav"), local.copy(uri = null))) {
            assertNull(song.queueSearchTitle())
            val state = PlaybackState(listOf(song), 0)
            assertFalse(state.findQueueTitle(QueueRows(state.queue).all.single(), state, find))
        }
        assertEquals(listOf("本地标题"), requests)
    }
}

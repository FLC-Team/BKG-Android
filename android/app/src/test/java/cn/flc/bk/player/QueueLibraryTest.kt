package cn.flc.bk.player

import cn.flc.bk.player.QueueLibraryAction.*
import cn.flc.bk.recordingId
import org.junit.Assert.*
import org.junit.Test

class QueueLibraryTest {
    private val hash = "ba".repeat(16)
    private val single = Track("kg:$hash:1:2", "同名", hash = hash, audioId = "1", albumId = "2")
    private val first = single.copy(id = "${single.id}:entry:11", fileId = "11")
    private val second = single.copy(id = "${single.id}:entry:12", fileId = "12", artist = "乙")
    private val playing = Track("fixture", "同名")
    private val queue = listOf(playing, first, second, second)
    private val rows = QueueRows(queue)
    private val shown = PlaybackState(queue, 0, upcoming = listOf(second))

    @Test fun incompleteResultsPermitOnlyExplicitRecoveryAndIndependentActions() {
        fun allowed(state: QueueMembership) = QueueLibraryAction.entries.filter(state::allows).toSet()
        assertTrue(allowed(QueueMembership()).isEmpty())
        assertEquals(setOf(LikeLocal), allowed(QueueMembership(local = false)))
        assertEquals(setOf(UnlikeLocal, ReviewCloud, AddToPlaylist),
            allowed(QueueMembership(true, null, allowAdd = true, reviewCloud = true)))
        assertEquals(setOf(ReloadLocal, LikeCloud),
            allowed(QueueMembership(cloud = false, localUnavailable = true)))
        assertEquals(setOf(LikeLocal, UnlikeCloud, AddToPlaylist),
            allowed(QueueMembership(false, true, allowAdd = true, reviewCloud = true, localUnavailable = true)))
        assertEquals(setOf(ReloadLocal, ReviewCloud),
            allowed(QueueMembership(reviewCloud = true, localUnavailable = true)))
    }

    @Test fun ineligibleSourcesCannotOfferCloudCommandsEvenWhenLookupIsStale() {
        val all = QueueMembership(true, false, allowAdd = true, reviewCloud = true)
        val library = QueueLibrary({ true }, { all }) { _, _ -> error("Ineligible track") }
        for (song in listOf(single.copy(id = "cloud:7"), single.copy(uri = "content://fixture/1"),
            single.copy(hash = "bad"), single.copy(id = "local:7"))) {
            val eligible = library.state(song)
            assertEquals(QueueMembership(local = true), eligible)
            val row = rows.all[0].copy(song = song)
            assertFalse(library.act(row, all, AddToPlaylist))
            assertFalse(library.act(row, eligible, LikeCloud))
        }
        assertEquals(QueueMembership(), library.state(single.copy(id = "restricted:1:7")))
        assertEquals(QueueMembership(), library.state(single.copy(id = "")))
    }

    @Test fun sharedFavoriteStillTargetsTheExactFilteredAndPriorityRowWithoutPlaying() {
        val favorites = mutableSetOf<String>()
        val received = mutableListOf<Pair<Int, Track>>()
        val library = QueueLibrary({ true }, { QueueMembership(it.recordingId in favorites, false, true) }) { row, action ->
            received += row.index to row.song
            if (action == LikeLocal) favorites += row.song.recordingId
            true
        }
        val filtered = rows.filter("乙").last()
        val priority = rows.priorities(shown.upcoming).rows.single()
        val before = library.state(first)
        assertTrue(library.act(filtered, before, LikeLocal))
        assertFalse(library.act(priority, before, LikeLocal))
        assertTrue(library.state(first).allows(UnlikeLocal))
        assertTrue(library.act(priority, library.state(second), AddToPlaylist))
        assertEquals(listOf(3 to second, 2 to second), received)
        assertEquals(setOf(single.id), favorites)
        assertSame(playing, shown.current)
        assertEquals(listOf(second), shown.upcoming)
    }

    @Test fun hiddenPanelWrongActionReplacedQueueAndConsumedPriorityCannotSubmit() {
        var current = true
        var live = shown
        var accepted = 0
        val membership = QueueMembership(local = false, cloud = true)
        val library = QueueLibrary({ current }, { membership }) { row, _ ->
            shown.acceptsQueueAction(live, row, true).also { if (it) accepted++ }
        }
        fun act(action: QueueLibraryAction) = library.act(rows.all[2], membership, action)
        assertFalse(act(LikeCloud))
        assertFalse(act(UnlikeLocal))
        assertFalse(act(AddToPlaylist))
        current = false
        assertFalse(act(LikeLocal))
        current = true
        live = shown.copy(queue = queue.dropLast(1))
        assertFalse(act(LikeLocal))
        live = shown.copy(upcoming = emptyList())
        assertFalse(act(UnlikeCloud))
        live = shown.copy(currentIndex = 1, positionMs = 100L)
        assertTrue(act(UnlikeCloud))
        assertEquals(1, accepted)
    }
}

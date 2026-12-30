package cn.flc.bk.player

import cn.flc.bk.SongArtist
import org.junit.Assert.*
import org.junit.Test

class PlayerArtistLinksTest {
    private val group = SongArtist("甲 & 乙", "7")
    private val a = SongArtist("圆", "20")
    private val b = SongArtist("圆", "21")
    private val track = Track("kg::18:22", "样本", audioId = "18", albumId = "22",
        artist = "缩写", artists = listOf(group, a, b, SongArtist("别名", "7")))

    @Test fun keepsDistinctCreditsAndDoesNotInventAnIdFromTheAlbumOrPlaylist() {
        assertEquals(listOf(group, a, b), track.playerArtists())
        val old = track.copy(id = "${track.id}:entry:43", fileId = "43", artist = "甲、乙", artists = emptyList())
        assertEquals(listOf(SongArtist("甲"), SongArtist("乙")), old.playerArtists())
        val noId = track.copy(artists = listOf(SongArtist("示例", "0"), SongArtist("圆", "-1")))
        assertEquals(listOf(SongArtist("示例"), SongArtist("圆")), noId.playerArtists())
        val hash = "ab".repeat(16)
        assertEquals(listOf(group, a, b), track.copy(id = "kg:$hash::22", audioId = "", hash = hash).playerArtists())
    }

    @Test fun filesPrivateRecordingsCorruptIdsAndUnsafeLabelsCannotCreateLinks() {
        val unsafe = listOf(track.copy(id = "local:1"), track.copy(id = "cloud:1"), track.copy(id = "restricted:1:7"),
            track.copy(uri = "content://fixture/1"), track.copy(cloudAudioId = "12"), track.copy(cloudName = "file"),
            track.copy(id = "kg::19:22"), track.copy(audioId = "0", id = "kg::0:22"),
            track.copy(hash = "bad"), track.copy(artist = "https://invalid.example/test?x=a&second", artists = emptyList()),
            track.copy(artists = listOf(SongArtist("a".repeat(257)), SongArtist("token=fixture", "2"))))
        for (song in unsafe) assertTrue(song.playerArtists().isEmpty())
        assertEquals(listOf(group), track.copy(artists = listOf(group, SongArtist("/storage/fixture", "15"))).playerArtists())
    }

    @Test fun filteredAndPriorityOccurrencesOnlyUseTheirOwnCredits() {
        val first = track.copy(id = "${track.id}:entry:8", fileId = "8", artists = listOf(a))
        val second = track.copy(id = "${track.id}:entry:9", fileId = "9", artists = listOf(group, b))
        val shown = PlaybackState(listOf(first, second), 0, upcoming = listOf(second))
        val rows = QueueRows(shown.queue)
        val result = rows.filter("乙").single()
        assertSame(result, rows.priorities(shown.upcoming).rows.single())
        assertEquals(1, result.index)
        assertTrue(b in result.song.playerArtists())
        assertFalse(a in result.song.playerArtists())
        assertTrue(shown.acceptsQueueAction(shown.copy(currentIndex = 1), result, true))
        assertFalse(shown.acceptsQueueAction(shown.copy(queue = listOf(first, second.copy(artists = listOf(a)))), result, true))
        assertFalse(shown.acceptsQueueAction(shown.copy(upcoming = emptyList()), result, true))
    }
}

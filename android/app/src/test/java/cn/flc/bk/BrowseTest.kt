package cn.flc.bk

import cn.flc.bk.player.Track
import cn.flc.bk.player.PlaybackState
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class BrowseTest {
    private fun tracks(ids: IntRange) = ids.map { Track(it.toString(), "song $it") }

    @Test fun progressIsLocalToThePlayerWhileTrackAndLayoutChangesReachTheBrowser() {
        val live = PlaybackState(tracks(1..3), currentIndex = 0)
        val view = live.browserPlayback()
        assertEquals(view, live.copy(positionMs = 2_000, durationMs = 8_000, playing = true).browserPlayback())
        for (update in listOf(
            live.copy(currentIndex = 2), live.copy(pending = live.queue[1]), live.copy(failed = live.queue[1]),
            live.copy(lowPower = true), live.copy(error = "测试"), live.copy(queue = emptyList())
        )) assertNotEquals(view, update.browserPlayback())
    }

    @Test fun exactMultipleWithoutTotalTerminates() {
        for (size in listOf(30, 50)) {
            val result = Results().plusPage(Results(tracks(1..size), total = size + 1, page = 1, estimated = true))
            assertTrue(result.more)
            val end = result.plusPage(Results(total = size, page = 2, estimated = true))
            assertFalse(end.more)
            assertEquals(tracks(1..size), end.tracks)
        }
    }

    @Test fun incorrectOrRepeatedPagesCannotFinishASnapshot() {
        val first = Results(tracks(1..50), total = 51, page = 1)
        for (bad in listOf(
            Results(total = 50, page = 2),
            Results(tracks(1..50), total = 51, page = 2),
            Results(tracks(51..51), total = 51, page = 3),
            Results(tracks(51..51), total = 50, page = 2)
        )) assertThrows(IllegalStateException::class.java) { first.plusPage(bad) }
        assertEquals(50, first.count)
        assertEquals(51, first.plusPage(Results(tracks(50..51), total = 51, page = 2)).count)
    }

    @Test fun partialResultsCannotBecomeCompleteByChangingTheAdvertisedTotalOrDroppingRows() {
        val first = Results(tracks(1..50), total = 51, page = 1)
        for (bad in listOf(
            Results(tracks(51..52), total = 51, page = 2),
            Results(tracks(51..52), total = 52, page = 2),
            Results(tracks(51..51), total = 51, page = 2, received = 2)
        )) assertThrows(IllegalStateException::class.java) { first.plusPage(bad) }
        val guessed = Results(tracks(1..50), total = 51, page = 1, estimated = true)
        assertEquals(52, guessed.plusPage(Results(tracks(51..52), total = 52, page = 2)).count)
    }

    @Test fun differentPlaylistRowsShareLikesAndLyricIdentity() {
        val song = Track("kg:demo:5:6", "demo")
        val rows = listOf("11", "12").map { song.copy(fileId = it).asPlaylistRow() }
        val playlist = Results().plusPage(Results(rows, total = 2, page = 1))
        assertEquals(2, playlist.count)
        assertFalse(playlist.more)
        assertEquals(setOf(song.id), rows.map { it.recordingId }.toSet())
        assertEquals(song, song.asPlaylistRow())
    }

    @Test fun dailyArchivesCannotFetchCurrentRecommendation() {
        val today = LocalDate.of(2026, 12, 27)
        assertTrue(isArchivedDay(Kind.DAILY, "2026-12-26", today))
        assertFalse(isArchivedDay(Kind.DAILY, "2026-12-27", today))
        assertFalse(isArchivedDay(Kind.PLAYLIST, "playlist", today))
    }
}

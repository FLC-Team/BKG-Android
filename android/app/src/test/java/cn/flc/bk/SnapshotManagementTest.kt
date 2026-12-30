package cn.flc.bk

import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Test

class SnapshotManagementTest {
    private fun row(key: String) = SnapshotSummary(key, "示例", 10L, 3, false)

    @Test fun recognizesOnlyOrdinarySnapshotsOwnedByThisAccount() {
        for (kind in listOf(Kind.ALBUM, Kind.ARTIST, Kind.PLAYLIST, Kind.USER, Kind.DAILY, Kind.RANK)) {
            val id = if (kind == Kind.RANK) "42@2026-06-15" else "42"
            assertEquals(kind, row("alpha:sheet:$kind:$id").kindFor("alpha"))
        }
        for (key in listOf(
            "local", "alpha:hearts", "alpha:liked", "alpha:recent", "beta:sheet:USER:7",
            "alphabet:sheet:USER:7", "alpha:sheet:UNKNOWN:4", "alpha:sheet:USER:",
            "alpha:sheet:USER:7:hearts", "alpha:sheet:FM:fm", "alpha:sheet:CLOUD:1"
        )) {
            val candidate = row(key)
            assertNull(candidate.kindFor("alpha"))
            assertFalse(canRemoveSnapshots("alpha", listOf(candidate), listOf(candidate)))
        }
    }

    @Test fun automaticPruningProtectsPlaybackAndOnlyCountsThisOwnersOrdinaryLists() {
        val ordinary = (1..12).map { "alpha:sheet:USER:$it" }
        val unknown = listOf("alpha:sheet:FUTURE:1", "beta:sheet:USER:1", "alpha:hearts", "local")
        val rows = unknown + ordinary
        // Even if a provider returns a surprising order, the just-published key remains protected.
        val published = ordinary.last()
        val playing = ordinary[10]
        assertEquals(listOf(ordinary[9], ordinary[8]), snapshotVictims("alpha", published, rows, setOf(playing)))
        assertEquals(listOf(ordinary[3]), snapshotVictims("alpha", published, rows, ordinary.toSet() - ordinary[3]))
        assertTrue(snapshotVictims("alpha", published, rows, ordinary.toSet()).isEmpty())
        assertTrue(snapshotVictims("alpha", "beta:sheet:USER:1", rows, emptySet()).isEmpty())
        assertTrue(snapshotVictims("alpha", published, unknown + ordinary.drop(2), emptySet()).isEmpty())
    }

    @Test fun newlyCreatedSnapshotsCannotJoinAnOlderConfirmation() {
        val empty = row("alpha:sheet:USER:1").copy(entries = 0)
        val one = row("alpha:sheet:USER:2")
        val other = row("alpha:sheet:ALBUM:7")
        val selected = listOf(one, empty)
        assertTrue(canRemoveSnapshots("alpha", selected, listOf(other, empty, one)))
        assertFalse(canRemoveSnapshots("alpha", selected, listOf(other, one)))
        assertFalse(canRemoveSnapshots("alpha", listOf(one, one), selected))
        assertFalse(canRemoveSnapshots("alpha", emptyList(), selected))
    }

    @Test fun oneStaleOrProtectedRowInvalidatesTheEntireBatch() {
        val a = row("alpha:sheet:USER:1")
        val b = row("alpha:sheet:USER:2")
        val preview = listOf(a, b)
        for (change in listOf(b.copy(title = "新名称"), b.copy(added = 11L),
            b.copy(entries = 5), b.copy(protectedByPlayer = true))) {
            assertFalse(canRemoveSnapshots("alpha", preview, listOf(a, change)))
        }
        val protectedRow = b.copy(protectedByPlayer = true)
        assertFalse(canRemoveSnapshots("alpha", listOf(protectedRow), listOf(protectedRow)))
    }

    @Test fun playbackProtectsConfirmedPendingNextAndFailedRecordingsWithoutProgressChanges() {
        fun song(n: Int) = Track("kg:test$n:8:4:entry:$n", "示例")
        val state = PlaybackState(queue = listOf(song(1), song(2)), currentIndex = 1,
            pending = song(3), upcoming = listOf(song(4), song(5)), failed = song(6))
        val ids = listOf("kg:test2:8:4", "kg:test3:8:4", "kg:test6:8:4", "kg:test4:8:4")
        assertEquals(ids, state.protectedRecordings())
        assertEquals(ids, state.copy(positionMs = 3_500, playing = true).protectedRecordings())
        assertEquals(listOf(ids.first()), state.copy(pending = song(2), upcoming = emptyList(),
            failed = song(2)).protectedRecordings())
        assertTrue(PlaybackState().protectedRecordings().isEmpty())
    }
}

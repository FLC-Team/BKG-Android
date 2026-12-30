package cn.flc.bk.player

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueRestoreTest {
    private val first = Track("one", "first", durationMs = 120_000)
    private val other = Track("two", "second", durationMs = 90_000)
    private val duplicate = first.copy()
    private val order = PlayQueue(
        listOf(first, other, duplicate), index = 2, mode = PlayMode.SHUFFLE,
        priority = listOf(1), remaining = setOf(1), history = listOf(0, 2), cursor = 1
    )
    private val stored = QueueSnapshot(
        order, positionMs = 48_000, listenedMs = 42_000, reported = true,
        covered = listOf(0L..42_000L), votes = VoteSnapshot(1234L, listOf(1 to 0.2))
    )

    @Test fun theDefaultKeepsMatchingCheckpointsAndAllThreeModesAreSilent() {
        val base = stored.copy(positionMs = 4_000).encode("revision")
        val latest = QueueSnapshot.decode(base, stored.encodeProgress("revision"))
        for (mode in QueueRestore.entries) {
            val visible = QueueRecovery(mode).open(latest)
            val paused = visible.asPaused()
            assertFalse(paused.playing)
            assertFalse(paused.playWhenReady)
            assertFalse(paused.sessionActive)
            assertNull(paused.pending)
            when (mode) {
                QueueRestore.FULL -> {
                    assertEquals(stored, visible)
                    assertEquals(48_000L, paused.positionMs)
                }
                QueueRestore.QUEUE -> {
                    assertEquals(QueueSnapshot(order = order, votes = stored.votes), visible)
                    assertEquals(2, paused.currentIndex)
                    assertEquals(listOf(other), paused.upcoming)
                    assertEquals(0L, paused.positionMs)
                    assertEquals(0L, visible.listenedMs)
                    assertFalse(visible.reported)
                }
                QueueRestore.NONE -> assertEquals(PlaybackState(), paused)
            }
        }
    }

    @Test fun oldSnapshotsCannotDonateLocalTimeOrReopenAPotentiallySentEvent() {
        fun legacy(reported: Boolean) = JSONObject(stored.encode("old")).apply {
            remove("syncElapsed")
            remove("syncReported")
            put("reported", reported)
        }.toString()

        val qualified = QueueSnapshot.decode(legacy(true))
        assertTrue(qualified.syncReported)
        assertEquals(0L, qualified.syncElapsedMs)
        val unqualified = QueueSnapshot.decode(legacy(false))
        assertFalse(unqualified.syncReported)
        assertEquals(0L, unqualified.syncElapsedMs)
        assertEquals(stored.listenedMs, unqualified.listenedMs)
        val partial = stored.copy(syncElapsedMs = 12_000L)
        val restored = QueueSnapshot.decode(stored.encode("k"), partial.encodeProgress("k"))
        assertEquals(partial, restored)
        assertEquals(12_000L, QueueRecovery(QueueRestore.FULL).open(restored).resumeListening().syncElapsedMs)
        assertEquals(0L, QueueRecovery(QueueRestore.QUEUE).open(restored).resumeListening().syncElapsedMs)
        assertEquals(0L, QueueRecovery(QueueRestore.NONE).open(restored).resumeListening().syncElapsedMs)
    }

    @Test fun aDamagedOrOlderProgressFileCannotUndoACommittedSyncClaim() {
        val claimed = stored.copy(syncReported = true, syncElapsedMs = 30_000L)
        val full = claimed.encode("turn")
        for (partial in listOf(null, "{", stored.encodeProgress("other"), stored.encodeProgress("turn"))) {
            assertTrue(QueueSnapshot.decode(full, partial).resumeListening().syncReported)
        }
        val invalid = JSONObject(stored.encode()).put("syncReported", "false").put("syncElapsed", 29_000)
        val blocked = QueueSnapshot.decode(invalid.toString())
        assertTrue(blocked.syncReported)
        assertEquals(0L, blocked.syncElapsedMs)
        for (elapsed in listOf(-1, 1.5, "200", 10_001L, Long.MAX_VALUE)) {
            val malformed = JSONObject(stored.copy(listenedMs = 10_000).encode()).put("syncElapsed", elapsed)
            assertEquals(0L, QueueSnapshot.decode(malformed.toString()).syncElapsedMs)
        }
    }

    @Test fun disabledRecoveryProtectsTheOldFileUntilAnActualSourceIsConfirmed() {
        val disk = QueueRecovery(QueueRestore.NONE)
        val empty = disk.open(stored)
        assertEquals(QueueSnapshot(), empty)
        assertNull(disk.forStorage(empty))
        val changedMode = empty.copy(order = PlayQueue(mode = PlayMode.SINGLE))
        assertNull(disk.forStorage(changedMode))
        assertNull(disk.forStorage(changedMode)) // An idle service reconnects then exits.
        val replacement = QueueSnapshot(PlayQueue(listOf(other), 0))
        assertSame(replacement, disk.forStorage(replacement))
        assertSame(empty, disk.forStorage(empty)) // A later explicit clear really clears.
    }

    @Test fun queueOnlyDoesNotResetTheDiskCheckpointOnDetachOrQueueEdits() {
        val disk = QueueRecovery(QueueRestore.QUEUE)
        val visible = disk.open(stored)
        assertNull(disk.forStorage(visible))
        assertNull(disk.forStorage(visible.copy(votes = null)))
        val edited = visible.copy(order = order.withMode(PlayMode.SINGLE))
        assertEquals(stored.copy(order = edited.order), disk.forStorage(edited))
        assertEquals(stored, disk.forStorage(visible))
        assertEquals(0L, visible.asPaused().positionMs)
        val moved = visible.copy(positionMs = 1_500L)
        assertSame(moved, disk.forStorage(moved))
        assertSame(visible, disk.forStorage(visible)) // Seek back to zero after real progress.
    }

    @Test fun queueOnlyDoesNotTransferProgressOrAHistoryClaimToAnotherOccurrence() {
        val disk = QueueRecovery(QueueRestore.QUEUE)
        val visible = disk.open(stored)
        val otherOccurrence = visible.copy(order = order.copy(index = 0, cursor = 0))
        assertEquals(visible.order.current, otherOccurrence.order.current)
        assertSame(otherOccurrence, disk.forStorage(otherOccurrence))
        assertSame(visible, disk.forStorage(visible))
        val newClaim = visible.copy(listenedMs = 30_000, reported = true)
        val reopened = QueueRecovery(QueueRestore.QUEUE)
        reopened.open(stored)
        assertSame(newClaim, reopened.forStorage(newClaim))
    }

    @Test fun eachOwnerStartsWithItsOwnPolicyAndAHiddenQueueCannotBypassVersionChecks() {
        val hidden = QueueRecovery(QueueRestore.NONE)
        hidden.open(stored)
        val another = QueueRecovery(QueueRestore.FULL)
        val visible = another.open(stored.copy(positionMs = 10_000))
        assertSame(visible, another.forStorage(visible))
        assertNull(hidden.forStorage(QueueSnapshot()))
        val foreign = JSONObject(stored.encode()).put("version", 2).toString()
        assertThrows(NewerQueueVersion::class.java) {
            QueueRecovery(QueueRestore.NONE).open(QueueSnapshot.decode(foreign))
        }
    }
}

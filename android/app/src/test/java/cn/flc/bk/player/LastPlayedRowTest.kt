package cn.flc.bk.player

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** A was heard before B became the silent, selected row. C is still in the FIFO. */
class LastPlayedRowTest {
    private fun song(digit: String) = Track(
        id = "kg:${digit.repeat(32)}:$digit:19", title = "样本$digit", durationMs = 90_000L,
        hash = digit.repeat(32), audioId = digit, albumId = "19"
    )

    private val a = song("1")
    private val b = song("2")
    private val c = song("3")
    private val order = PlayQueue(listOf(a, b, c), index = 1, mode = PlayMode.SHUFFLE,
        priority = listOf(2), remaining = setOf(2), history = listOf(0, 1), cursor = 1)
    private val heard = LastPlayedRow(index = 0, localOnly = true, positionMs = 38_000L,
        listenedMs = 32_000L, reported = true, covered = listOf(0L..22_000L, 27_000L..37_000L),
        localHistoryOnly = true)
    private val saved = QueueSnapshot(order, positionMs = 4_800L, listenedMs = 3_000L,
        covered = listOf(0L..3_000L), syncElapsedMs = 2_500L,
        votes = VoteSnapshot(700L, listOf(3 to 0.5)), lastPlayed = heard)

    @Test fun completeSnapshotKeepsSeparateClocksAndOlderQueuesStillDecode() {
        val json = JSONObject(saved.encode("pair"))
        val row = json.getJSONObject("lastPlayed")
        assertEquals(setOf("index", "localOnly", "position", "listened", "covered", "reported",
            "localHistoryOnly", "syncElapsed", "syncReported"), row.keys().asSequence().toSet())
        assertEquals(0, row.getInt("index"))
        assertTrue(row.getBoolean("localOnly"))
        assertEquals(38_000L, row.getLong("position"))
        assertEquals(32_000L, row.getLong("listened"))
        assertEquals(2, row.getJSONArray("covered").length())
        assertEquals(saved, QueueSnapshot.decode(json.toString()))
        val plain = saved.copy(lastPlayed = null)
        assertFalse(JSONObject(plain.encode()).has("lastPlayed"))
        json.remove("lastPlayed")
        assertEquals(plain, QueueSnapshot.decode(json.toString()))
        assertEquals(plain, QueueSnapshot.decode(plain.encode("pair"), saved.encodeProgress("pair")))
    }

    /** A broken optional target cannot erase B's checkpoint, shuffle or priority. */
    private fun assertDiscarded(reason: String, json: JSONObject) {
        val decoded = QueueSnapshot.decode(json.toString())
        assertNull(reason, decoded.lastPlayed)
        json.remove("lastPlayed")
        assertEquals(reason, QueueSnapshot.decode(json.toString()), decoded)
    }

    @Test fun invalidTargetsOrCoercedFieldsOnlyDiscardTheOptionalRow() {
        for ((name, value) in listOf(
            "index" to order.index, "index" to -1, "index" to order.tracks.size,
            "index" to 0.5, "index" to "0", "index" to 4_294_967_296L,
            "localOnly" to "false", "localOnly" to 1, "localOnly" to JSONObject.NULL,
            "position" to -1L, "position" to Long.MAX_VALUE, "position" to 42.5, "position" to "42"
        )) {
            val json = JSONObject(saved.encode())
            json.getJSONObject("lastPlayed").put(name, value)
            assertDiscarded("$name=$value", json)
        }
        val incomplete = JSONObject(saved.encode())
        incomplete.getJSONObject("lastPlayed").remove("localOnly")
        assertDiscarded("missing local-only policy", incomplete)
        assertDiscarded("wrong shape", JSONObject(saved.encode()).put("lastPlayed", JSONArray()))
    }

    @Test fun ambiguousIdsAndUnsupportedLocalOnlySourcesNeverBecomeResumeTargets() {
        for (duplicate in listOf(1, 2)) {
            val json = JSONObject(saved.encode())
            val rows = json.getJSONArray("tracks")
            rows.put(duplicate, JSONObject(rows.getJSONObject(0).toString()))
            assertDiscarded("duplicate at $duplicate", json)
        }
        val file = JSONObject(saved.encode())
        val uri = "content://media/external/audio/media/42"
        file.getJSONArray("tracks").getJSONObject(0).put("id", "local:$uri").put("uri", uri)
        assertDiscarded("local document cannot be a strict catalogue match", file)
        val missingHash = JSONObject(saved.encode())
        missingHash.getJSONArray("tracks").getJSONObject(0).remove("hash")
        assertDiscarded("missing match hash", missingHash)
    }

    @Test fun matchingProgressUpdatesOnlyTheSelectedRowAndCannotCreateOrReplaceTheOldOne() {
        val latest = saved.copy(positionMs = 8_000L, listenedMs = 5_000L, covered = listOf(0L..5_000L))
        val progress = JSONObject(latest.encodeProgress("pair"))
        assertFalse(progress.has("lastPlayed"))
        val replacement = JSONObject(saved.encode()).getJSONObject("lastPlayed")
            .put("index", 2).put("localOnly", false).put("position", 7L)
        val forged = progress.put("lastPlayed", replacement).toString()
        assertEquals(latest, QueueSnapshot.decode(saved.encode("pair"), forged))
        val legacy = saved.copy(lastPlayed = null)
        assertEquals(latest.copy(lastPlayed = null), QueueSnapshot.decode(legacy.encode("pair"), forged))
        for (bad in listOf("{", latest.encodeProgress("unrelated"), progress.put("position", -1L).toString())) {
            assertEquals(saved, QueueSnapshot.decode(saved.encode("pair"), bad))
        }
    }

    @Test fun allRestoreModesStaySilentAndQueueOnlyKeepsTheOccurrenceAndSourcePolicy() {
        val decoded = QueueSnapshot.decode(saved.encode())
        for (mode in QueueRestore.entries) {
            val visible = QueueRecovery(mode).open(decoded)
            val paused = visible.asPaused()
            assertFalse(paused.playWhenReady || paused.playing || paused.sessionActive)
            assertNull(paused.pending)
            when (mode) {
                QueueRestore.FULL -> assertEquals(saved, visible)
                QueueRestore.QUEUE -> assertEquals(
                    QueueSnapshot(order = order, votes = saved.votes, lastPlayed = LastPlayedRow(0, true)), visible
                )
                QueueRestore.NONE -> assertEquals(QueueSnapshot(), visible)
            }
            if (mode != QueueRestore.NONE) {
                assertEquals(b, paused.current)
                assertEquals(listOf(c), paused.upcoming)
                assertFalse(paused.localOnly)
            }
        }
    }

    @Test fun movingTheSameRowKeepsItsClockButReplacingOrDeletingItForgetsTheTarget() {
        val shifted = PlayQueue(listOf(c, a, b), index = 2)
        assertEquals(heard.copy(index = 1), heard.remap(order, shifted))
        assertNull(heard.remap(order, shifted.copy(index = 1)))
        assertNull(heard.remap(order, PlayQueue(listOf(c, b), index = 1)))
        assertNull(heard.remap(order, shifted.copy(tracks = listOf(c, a.copy(), b))))
        assertNull(heard.remap(order, shifted.copy(tracks = listOf(c, a, b, a.copy()))))
    }

    @Test fun replayUsesTheExistingShuffleCursorAndLeavesBothQueuedTurnsIntact() {
        val queued = order.copy(priority = listOf(2, 0))
        val restored = heard.selection(queued).confirm()
        assertEquals(queued.copy(index = 0, cursor = 0, localOnly = true), restored)
        val clock = heard.resumeListening()
        assertEquals(heard.listenedMs, clock.elapsedMs)
        assertEquals(heard.covered, clock.coverage())
        assertTrue(clock.reported && clock.localHistoryOnly)
        assertFalse(clock.syncReported)
        assertEquals(0L, clock.syncElapsedMs)
    }

    @Test fun aPriorReportCannotAuthorizeTheSelectedSongOrSuppressItsOwnIndependentClaim() {
        val sent = heard.copy(localOnly = false, localHistoryOnly = false, syncElapsedMs = 30_000L, syncReported = true)
        val pending = saved.copy(lastPlayed = sent)
        val decoded = QueueSnapshot.decode(pending.encode("pair"), pending.encodeProgress("pair"))
        assertEquals(sent, decoded.lastPlayed)
        assertFalse(decoded.canSync(a))
        assertFalse(decoded.canSync(b))
        assertFalse(decoded.resumeListening().syncReported)
        assertEquals(2_500L, decoded.resumeListening().syncElapsedMs)

        val other = saved.copy(positionMs = 35_000L, listenedMs = 30_000L, reported = true,
            covered = listOf(0L..30_000L), syncElapsedMs = 30_000L, syncReported = true)
        val eligible = QueueSnapshot.decode(other.encode())
        assertEquals(heard, eligible.lastPlayed)
        assertTrue(eligible.canSync(b))
        assertFalse(eligible.canSync(a))
        assertFalse(eligible.resumeListening().localHistoryOnly)
        assertFalse(QueueRecovery(QueueRestore.QUEUE).open(eligible).canSync(b))
    }
}

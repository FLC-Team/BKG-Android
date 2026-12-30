package cn.flc.bk

import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class SnapshotRecoveryTest {
    private val rows = listOf(Track("kg:x:1:2", "样例一"), Track("kg:y:2:2", "样例二"))
    private val result = Results(rows, total = 2, page = 1)
    private val errors = mutableListOf<String>()
    private val state = SnapshotRecovery { step, _ -> errors.add(step) }
    private val key = "guest:sheet:PLAYLIST:g_201"

    @Test fun onlyTheNamedPlaylistCanPublishItsConfirmedEmptyFirstPage() = runBlocking {
        val proof = Results(page = 1, emptyPlaylistId = "g_201")
        val invalid = listOf(
            proof.copy(page = 0), proof.copy(page = 2), proof.copy(estimated = true), proof.copy(loading = true),
            proof.copy(emptyPlaylistId = "other"), proof.copy(emptyPlaylistId = null),
            proof.copy(total = 1), proof.copy(received = 1), proof.copy(error = "离线"),
            result.copy(emptyPlaylistId = "g_201")
        )
        for (data in invalid) {
            assertFalse(state.save(data, false, { true }, { 1L }, initial(1)) { fail() })
        }
        for (kind in listOf("USER", "ARTIST", "ALBUM", "DAILY")) {
            assertFalse(state.save(proof, false, { true }, { 1L }, initial(1, "guest:sheet:$kind:g_201")) { fail() })
        }
        assertTrue(state.save(proof, false, { true }, { 1L }, initial(1)) { assertTrue(it.isEmpty()) })
    }

    @Test fun retryingAnEmptyListChecksIdentityAndNeverResurrectsAClearedHeader() = runBlocking {
        val proof = Results(page = 1, emptyPlaylistId = "g_201")
        assertFalse(state.save(proof, false, { true }, { 9L }, initial(9)) { throw IOException("full") })
        assertFalse(state.canRetry(proof.copy(emptyPlaylistId = null)))
        assertFalse(state.canRetry(proof.copy(emptyPlaylistId = "other")))
        assertTrue(state.canRetry(proof))
        assertFalse(state.save(proof, true, { true }, { null }) { fail() })
        assertFalse(state.canRetry(proof))
        assertFalse(state.save(proof, false, { true }, { null }, initial(null)) { throw IOException("full") })
        assertTrue(state.save(proof, true, { true }, { null }) { assertTrue(it.isEmpty()) })
    }

    private suspend fun initial(revision: Long?, shelf: String = key) =
        checkNotNull(SnapshotVersion.capture(shelf, { throw it }) { revision })

    private suspend fun failWrite(revision: Long?) {
        assertFalse(state.save(result, false, { true }, { revision }, initial(revision)) { throw IOException("full") })
        assertTrue(state.canRetry(result))
        assertFalse(state.saving)
    }

    @Test fun unreadableCopyDoesNotFailTheFreshListAndEmptyIsDistinct() = runBlocking {
        assertNull(state.restore { throw IOException("not available") })
        assertNotNull(state.message)
        assertFalse(state.canRetry(result))
        assertTrue(state.save(result, false, { true }, { null }, initial(null)) { assertSame(rows, it) })
        assertNull(state.message)
        assertEquals(emptyList<Track>(), state.restore { emptyList<Track>() })
        assertNull(state.message)
        assertEquals(listOf("read"), errors)
    }

    @Test fun retryReusesTheSameRowsAndCannotRestoreDeletedOrNewerCopies() = runBlocking {
        var writes = 0
        for ((old, changed) in listOf(4L to null, null to 8L, 4L to 5L)) {
            failWrite(old)
            assertFalse(state.save(result, true, { true }, { changed }) { writes++ })
            assertFalse(state.canRetry(result))
            assertNotNull(state.message)
        }
        assertEquals(0, writes)
        failWrite(null)
        assertFalse(state.canRetry(result.copy(tracks = rows.toList())))
        assertTrue(state.save(result, true, { true }, { null }) {
            assertSame(rows, it)
            writes++
        })
        assertEquals(1, writes)
        assertFalse(state.canRetry(result))
        assertNull(state.message)
    }

    @Test fun unknownRevisionCannotOverwriteAndTransientRetryReadFailureKeepsProof() = runBlocking {
        var writes = 0
        assertFalse(state.save(result, false, { true }, { throw IOException("busy") }, initial(12)) { writes++ })
        assertFalse(state.canRetry(result))
        assertNotNull(state.message)
        failWrite(12)
        assertFalse(state.save(result, true, { true }, { throw IOException("busy") }) { writes++ })
        assertTrue(state.canRetry(result))
        assertTrue(state.save(result, true, { true }, { 12 }) { writes++ })
        assertEquals(1, writes)
        assertEquals(listOf("revision", "save", "revision"), errors)
    }

    @Test fun delayedOrdinaryReadCannotOverwriteNewerRowsOrUndoCleanup() = runBlocking {
        for (start in listOf(null, 4L)) for (cleanup in listOf(false, true)) {
            val fast = SnapshotRecovery { _, e -> throw e }
            val fresh = result.copy(tracks = rows.reversed())
            var saved = start
            var stored = emptyList<Track>()
            val release = CompletableDeferred<Unit>()
            val slow = async(start = CoroutineStart.UNDISPATCHED) {
                val first = initial(saved)
                release.await()
                state.save(result, false, { true }, { saved }, first) { fail("Late publication") }
            }
            assertTrue(fast.save(fresh, false, { true }, { saved }, initial(saved)) {
                stored = it
                saved = (saved ?: 0L) + 1L
            })
            if (cleanup) PlaylistSync.withSnapshotLock {
                saved = null
                stored = emptyList()
            }
            release.complete(Unit)
            assertFalse(slow.await())
            assertEquals(if (cleanup) emptyList<Track>() else fresh.tracks, stored)
            assertFalse(state.canRetry(result))
            assertNotNull(state.message)
        }
    }

    @Test fun refreshingRevokesThePriorClearEvenIfANonEmptySecondPageFails() = runBlocking {
        val proof = Results(page = 1, emptyPlaylistId = "g_201")
        assertFalse(state.save(proof, false, { true }, { 9L }, initial(9)) { throw IOException("full") })
        assertTrue(state.canRetry(proof))
        assertFalse(state.canRetry(proof.copy(error = "刷新失败")))
        state.beginPublicRefresh()
        val outcome = runCatching {
            completePublicTracks({ assertEquals(2, it.count) }) { page, _ ->
                if (page == 1) result.copy(total = 3) else throw IOException("offline")
            }
        }
        assertTrue(outcome.exceptionOrNull() is IOException)
        assertFalse(state.canRetry(proof))
        assertFalse(state.save(proof, true, { true }, { 9L }) { fail() })
    }

    @Test fun completedJobCannotReinsertAfterANewerWindowPublishesAndCleansTheSameShelf() = runBlocking {
        val fresh = SnapshotRecovery { _, error -> throw error }
        for (candidate in listOf(result, Results(page = 1, emptyPlaylistId = "g_201"))) {
            var revision: Long? = null
            async {
                assertFalse(state.save(candidate, false, { true }, { revision }, initial(revision)) {
                    throw IOException("full")
                })
            }.await()
            assertTrue(state.canRetry(candidate))
            assertTrue(fresh.save(result, false, { true }, { revision }, initial(revision)) { revision = 1L })
            PlaylistSync.withSnapshotLock { revision = null }
            assertFalse(state.save(candidate, true, { true }, { revision }) { fail("Reinserted after cleanup") })
            assertFalse(state.canRetry(candidate))
        }
    }

    @Test fun automaticPublicationAlsoChecksChangesOutsideTheActiveReaderSet() = runBlocking {
        for ((old, current) in listOf(4L to null, null to 8L, 4L to 5L, 5L to 4L)) {
            val before = async { initial(old) }.await()
            assertFalse(state.save(result, false, { true }, { current }, before) { fail("Stale header") })
            assertFalse(state.canRetry(result))
            assertNotNull(state.message)
        }
    }

    @Test fun firstHeaderFailureDoesNotAuthorizeAnUncheckedWriteOrRetry() = runBlocking {
        val before = SnapshotVersion.capture(key, { errors.add(it.javaClass.simpleName) }) {
            throw IOException("unreadable")
        }
        assertNull(before)
        assertFalse(state.save(result, false, { true }, { error("No usable baseline") }, before) { fail() })
        assertNotNull(state.message)
        assertFalse(state.canRetry(result))
        assertTrue(state.save(result, false, { true }, { null }, initial(null)) { assertSame(rows, it) })
        assertNull(state.message)
        assertEquals(listOf("IOException"), errors)
        assertTrue(runCatching {
            SnapshotVersion.capture(key, { fail() }) { throw CancellationException() }
        }.exceptionOrNull() is CancellationException)
    }

    @Test fun publicationDoesNotInvalidateOtherAccountsOrCollections() = runBlocking {
        val b = initial(null, "other:sheet:PLAYLIST:g_201")
        val c = initial(null, "guest:sheet:PLAYLIST:g_202")
        for (version in listOf(initial(null), b, c)) {
            assertTrue(state.save(result, false, { true }, { null }, version) { assertSame(rows, it) })
        }
    }

    @Test fun reopeningAPublishedDailyPreviewDoesNotConflictOrWriteAgain() = runBlocking {
        val daily = "owner:sheet:DAILY:2010-01-01"
        for (retry in listOf(false, true)) {
            // The shared home read can have completed before a detail starts using its result.
            val shared = async { initial(null, daily) }.await()
            if (retry) assertFalse(state.save(result, false, { true }, { null }, shared) { throw IOException() })
            assertTrue(state.save(result, retry, { true }, { null }, shared) { assertSame(rows, it) })
            val reopened = SnapshotRecovery { _, e -> throw e }
            assertFalse(reopened.save(result, false, { true }, { error("Already saved") }, shared) { fail() })
            assertNull(reopened.message)
            assertFalse(reopened.canRetry(result))
        }
    }

    @Test fun onlyTheCurrentCompletePublicPageCanBeSaved() = runBlocking {
        assertTrue(Kind.DAILY.canSaveSnapshot(false))
        assertFalse(Kind.DAILY.canSaveSnapshot(true))
        for (kind in listOf(Kind.USER, Kind.ARCHIVE, Kind.CLOUD, Kind.CURATED, Kind.LISTEN, Kind.FM)) {
            assertFalse(kind.canSaveSnapshot(false))
        }
        for (kind in listOf(Kind.ARTIST, Kind.ALBUM, Kind.RANK, Kind.PLAYLIST)) assertTrue(kind.canSaveSnapshot(false))
        for (invalid in listOf(result.copy(total = 4), result.copy(received = 1), result.copy(error = "分页不完整"),
            result.copy(fromSnapshot = true), Results(), result.copy(loading = true),
            result.copy(tracks = listOf(rows[0], Track("restricted:7:2", "不可用"))))) {
            assertFalse(state.save(invalid, false, { true }, { error("not eligible") }) { fail() })
            assertFalse(state.canRetry(invalid))
        }
        assertTrue(errors.isEmpty())
        failWrite(7)
        var current = true
        assertFalse(state.save(result, true, { current }, { current = false; 7 }) { fail() })
        assertFalse(state.save(result, true, { current }, { error("stale") }) { fail() })
        assertEquals(listOf("save"), errors)
    }

    @Test fun retryIgnoresDuplicateTapsAndCancellationNeverBecomesAStorageError() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val inside = CompletableDeferred<Unit>()
        failWrite(5)
        val task = launch {
            state.save(result, true, { true }, { 5 }) {
                inside.complete(Unit)
                gate.await()
            }
        }
        inside.await()
        assertTrue(state.saving)
        assertFalse(state.save(result, true, { true }, { error("duplicate") }) { fail() })
        task.cancelAndJoin()
        assertTrue(state.canRetry(result))
        assertFalse(state.saving)
        assertTrue(runCatching { state.restore { throw CancellationException() } }.exceptionOrNull() is CancellationException)
        assertEquals(listOf("save"), errors)
        assertTrue(state.save(result, true, { true }, { 5 }) { assertSame(rows, it) })
    }
}

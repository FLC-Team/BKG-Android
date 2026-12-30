package cn.flc.bk

import cn.flc.bk.player.PlaybackScope
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Isolated policy and cache roots. No account, image service or media is consulted. */
class ArtworkStoragePolicyTest {
    @get:Rule val temp = TemporaryFolder()
    private val guest = "guest"
    private val other = "b".repeat(64)
    private val initial = ArtworkStoragePolicy()
    private val small = ArtworkStoragePolicy(limitMiB = 8)
    private val off = initial.copy(enabled = false)
    private val root get() = File(temp.root, "cache")
    private val settings get() = File(temp.root, "private")
    private val disk get() = ArtworkStore(root)
    private val now = 5_000L
    private val image = StoredArtwork(byteArrayOf(1, 2, 3), now + 100)

    private fun key(n: Int, owner: String = guest) =
        checkNotNull(artworkKey(owner, "https://example.kgimg.com/cover/$n.jpg"))

    /** Give the real store deterministic sizes and stamps without repeatedly syncing 9 MiB. */
    private fun row(n: Int, owner: String = guest): ArtworkKey {
        val key = key(n, owner)
        val file = File(File(root, owner).apply { mkdirs() }, key.id)
        RandomAccessFile(file, "rw").use { it.setLength(512L * 1024) }
        check(file.setLastModified(1_700_000_000_000L + n * 5000L))
        return key
    }

    @Test fun valuesRoundTripPerOwnerAndNeverAcceptUnboundedOrForeignKeys() {
        assertEquals(listOf(8, 16, 32, 64), ArtworkStoragePolicy.limits)
        assertEquals(32L * 1024 * 1024, initial.limitBytes)
        assertTrue(initial.enabled)
        for (size in listOf(-1, 0, 24, 128)) {
            assertThrows(IllegalArgumentException::class.java) { ArtworkStoragePolicy(limitMiB = size) }
        }
        assertThrows(IllegalArgumentException::class.java) { ArtworkStorage("../guest", settings) }
        val state = ArtworkStorage(guest, settings)
        for (size in ArtworkStoragePolicy.limits) {
            for (enabled in listOf(true, false)) {
                val next = ArtworkStoragePolicy(enabled, size)
                assertTrue(state.update(state.policy, next) { true })
                assertEquals(next, ArtworkStorage(guest, settings).policy)
                assertEquals(initial, ArtworkStorage(other, settings).policy)
            }
        }
        assertFalse(root.exists())
    }

    @Test fun competingEditsAndLostSessionAtRenameDoNotReplacePolicyOrPermit() {
        val state = ArtworkStorage(guest, settings)
        val stale = ArtworkStorage(guest, settings)
        assertTrue(state.update(initial, small) { true })
        assertFalse(state.update(initial, off) { true })
        assertFalse(stale.update(initial, off) { true })
        val permit = state.permit
        var checks = 0
        assertFalse(state.update(small, off) { ++checks == 1 })
        assertEquals(2, checks)
        assertEquals(small, state.policy)
        assertTrue(state.accepts(permit))
        assertEquals(small, ArtworkStorage(guest, settings).policy)
        assertFalse(settings.walk().any { it.name.endsWith(".next") })
    }

    @Test fun unavailableStagingPreservesSavedChoiceAndLiveWritePermit() {
        val state = ArtworkStorage(guest, settings)
        assertTrue(state.update(initial, small) { true })
        val original = settings.walk().single { it.isFile }
        val permit = state.permit
        val blocker = File(original.parentFile, original.name + ".next")
        assertTrue(blocker.mkdir())
        assertThrows(IOException::class.java) { state.update(small, off) { true } }
        assertEquals(small, ArtworkStorage(guest, settings).policy)
        assertEquals(small, state.policy)
        assertTrue(state.accepts(permit))
        assertTrue(blocker.isDirectory)
    }

    @Test fun pausedWritesKeepOldOfflineCopyButCannotRestartLateReadersOrIgnoreNoStore() {
        val state = ArtworkStorage(guest, settings)
        val first = key(1)
        val ticket = state.permit
        assertTrue(disk.put(first, image, now) { state.accepts(ticket) })
        assertTrue(state.update(initial, off) { true })
        val paused = state.permit
        assertNull(paused)
        assertArrayEquals(image.data, disk.get(first, now, offline = true)?.data)
        assertEquals(ArtworkDisposition.MEMORY_ONLY, image.disposition(now, state, ticket))
        assertEquals(ArtworkDisposition.MEMORY_ONLY, image.disposition(now, state, paused))
        assertEquals(ArtworkDisposition.INVALIDATE, image.copy(expires = 0).disposition(now, state, paused))
        assertTrue(state.update(off, initial) { true })
        for (late in listOf(ticket, paused, ArtworkStorage(other, settings).permit)) {
            assertEquals(ArtworkDisposition.MEMORY_ONLY, image.disposition(now, state, late))
            assertFalse(disk.put(key(2), image, now) { state.accepts(late) })
        }
        assertNull(disk.get(key(2), now))
        assertEquals(ArtworkDisposition.STORE, image.disposition(now, state, state.permit))
        assertTrue(disk.put(key(2), image, now) { state.accepts(state.permit) })
        assertEquals(2, disk.list(guest).size)
    }

    @Test fun malformedSettingsDoNotAuthorizeStorageOrPruningUntilExplicitRepair() {
        val file = ArtworkStorage(guest, settings)
        assertTrue(file.update(initial, small) { true })
        val path = settings.walk().single { it.isFile }
        path.writeText("true/12")
        val state = ArtworkStorage(guest, settings)
        assertTrue(state.policy.damaged)
        assertFalse(state.policy.enabled)
        assertNull(state.permit)
        state.trim(disk, emptySet(), { fail("unexpected trim"); false }) { fail("unexpected removal") }
        assertNull(state.estimatedBytes)
        assertFalse(state.update(initial, off) { true })
        assertFalse(state.update(state.policy, state.policy) { true })
        assertEquals("true/12", path.readText())
        assertTrue(state.update(state.policy, small) { true })
        assertEquals(small, ArtworkStorage(guest, settings).policy)
        assertNotNull(state.permit)
    }

    @Test fun loweringLimitKeepsImagesAtOrBelowItAndChecksEstimateAgainstActualSize() {
        val state = ArtworkStorage(guest, settings)
        val keys = (1..16).map { row(it) }
        assertTrue(state.update(initial, small) { true })
        state.trim(disk, emptySet(), { true }) { fail("at limit") }
        assertEquals(small.limitBytes, state.estimatedBytes)
        assertTrue(state.added(keys.last(), 1000))
        state.trim(disk, emptySet(), { true }) { fail("overestimated replacement") }
        assertFalse(state.pending)
        assertEquals(keys.toSet(), disk.list(guest).map { it.key }.toSet())
    }

    @Test fun protectedExcessFinishesAfterLastLeaseAndPlaybackReleaseWithoutCrossingOwners() {
        val state = ArtworkStorage(guest, settings)
        val keys = (1..18).map { row(it) }
        val foreign = row(1, other)
        val leases = ArtworkLeases()
        keys.take(15).forEach { leases.acquire(it) }
        leases.acquire(keys.first())
        val playing = keys[15]
        val keep = leases.protectedKeys() + playing
        val removed = mutableListOf<ArtworkKey>()
        assertTrue(state.update(initial, small) { true })
        state.trim(disk, keep, { true }) { removed += it }
        assertEquals(keys.takeLast(2), removed)
        assertTrue(state.pending)
        assertFalse(state.released(keep))
        assertFalse(leases.release(keys.first()))
        assertFalse(state.released(leases.protectedKeys() + playing))
        val newKey = row(19)
        leases.acquire(newKey)
        assertFalse(state.added(newKey, 512 * 1024))
        assertTrue(state.awaiting(newKey))
        assertFalse(state.released(leases.protectedKeys() + playing))
        assertTrue(leases.release(keys.first()))
        assertTrue(leases.release(newKey))
        assertTrue(state.released(leases.protectedKeys() + playing))
        state.trim(disk, leases.protectedKeys() + playing, { true }) { removed += it }
        assertEquals(15, disk.list(guest).size)
        assertTrue(state.pending)
        assertTrue(state.released(leases.protectedKeys()))
        state.trim(disk, leases.protectedKeys(), { true }) { removed += it }
        assertFalse(state.pending)
        assertEquals(7L * 1024 * 1024, state.estimatedBytes)
        assertEquals(leases.protectedKeys(), disk.list(guest).map { it.key }.toSet())
        assertEquals(foreign, disk.list(other).single().key)
    }

    @Test fun aPlayerChangeInterruptsDeletionAndTheNextPassUsesNewProtection() {
        val state = ArtworkStorage(guest, settings)
        val keys = (1..17).map { row(it) }
        assertTrue(state.update(initial, small) { true })
        val removed = mutableListOf<ArtworkKey>()
        state.trim(disk, emptySet(), { removed.isEmpty() }) { removed += it }
        assertEquals(keys.take(1), removed)
        assertTrue(state.pending)
        assertTrue(state.released(setOf(keys[1])))
        state.trim(disk, setOf(keys[1]), { true }) { removed += it }
        assertEquals(listOf(keys[0], keys[2], keys[3]), removed)
        assertFalse(state.pending)
        assertEquals(14, disk.list(guest).size)
    }

    @Test fun doNotOfferCleanupUntilTheExactQueueIsRestoredEvenOnTheSameAccount() {
        val login = Any()
        val ready = PlaybackScope(other, login)
        val waiting: PlaybackScope? = null
        val playing = row(1, other)
        val free = row(2, other)
        val visible = row(3, other)
        val leases = ArtworkLeases().apply { acquire(visible) }
        val rows = disk.list(other)
        val restored = PlaybackState(listOf(Track("id", "演示", artwork = "https://example.kgimg.com/cover/1.jpg")), 0)
        for (mismatch in listOf(waiting, PlaybackScope(other, Any()), PlaybackScope(guest, null))) {
            val denied = mismatch.artworkProtection(other, login) { error("queue not ready") }
            assertNull(denied)
            assertTrue(denied.removable(rows, leases).isEmpty())
        }
        val snapshot = checkNotNull(ready.artworkProtection(other, login) { restored })
        assertEquals(setOf(playing, visible), snapshot.retained(leases))
        assertEquals(free, snapshot.removable(rows, leases).single().key)
        assertEquals(snapshot, ready.artworkProtection(other, login) { restored.copy(positionMs = 9000) })
        assertNotEquals(snapshot, PlaybackScope(other, login).artworkProtection(other, login) { restored })
        val empty = ready.artworkProtection(other, login) { PlaybackState() }
        assertEquals(listOf(playing, free), empty.removable(rows, leases).map { it.key })
    }

    @Test fun removalFailureHasBoundedRetriesAndManualRecoveryUsesLiveProtection() {
        val state = ArtworkStorage(guest, settings)
        val permit = state.permit
        val keys = (1..17).map { row(it) }
        assertTrue(state.update(initial, small) { true })
        for (expected in listOf(1000L, 4000L, null)) {
            assertThrows(IOException::class.java) {
                state.trim(disk, emptySet(), { true }, remove = { _, _ -> throw IOException("unavailable") }) {
                    fail("failed unlink should not evict memory")
                }
            }
            assertTrue(state.pending)
            assertTrue(state.trimFailed)
            assertFalse(state.released(emptySet()))
            assertEquals(expected, state.retryDelayMs)
            assertEquals(ArtworkDisposition.MEMORY_ONLY, image.disposition(now, state, permit))
        }
        assertEquals(17, disk.list(guest).size)
        state.beginRetry()
        state.trim(disk, setOf(keys.first()), { true }) {}
        assertNull(state.retryDelayMs)
        assertFalse(state.pending)
        assertFalse(state.trimFailed)
        assertEquals(ArtworkDisposition.STORE, image.disposition(now, state, permit))
        assertEquals(setOf(keys.first()) + keys.drop(4), disk.list(guest).map { it.key }.toSet())
    }

    @Test fun changedEntryStopsThePassAndRetryRebuildsTheOrderInsteadOfDeletingItsReplacement() {
        val state = ArtworkStorage(guest, settings)
        val keys = (1..17).map { row(it) }
        assertTrue(state.update(initial, small) { true })
        val removed = mutableListOf<ArtworkKey>()
        var attempts = 0
        state.trim(disk, emptySet(), { true }, remove = { owner, candidate ->
            if (++attempts == 2) {
                val file = File(File(root, owner), candidate.key.id)
                assertTrue(file.setLastModified(candidate.stamp + 5_000_000L))
            }
            disk.remove(owner, candidate)
        }) { removed += it }
        assertEquals(2, attempts)
        assertEquals(keys.take(1), removed)
        assertEquals(1000L, state.retryDelayMs)
        assertEquals(small.limitBytes, state.estimatedBytes)
        state.trim(disk, setOf(keys[2]), { true }) { removed += it }
        assertEquals(listOf(keys[0], keys[3], keys[4]), removed)
        assertFalse(state.trimFailed)
        assertFalse(state.pending)
        assertNull(state.retryDelayMs)
    }
}

package cn.flc.bk

import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SongVersionsTest {
    private fun song(n: Int) = Track("kg:version:$n", "同名", audioId = n.toString(),
        albumId = n.toString(), hash = "a".repeat(32))
    private fun page(n: Int, total: Int, vararg rows: Int) =
        Results(rows.map(::song), total = total, page = n)

    @Test fun directIdsWinAndPrivateTracksNeverTriggerHashRequests() = runBlocking {
        var calls = 0
        val resolve: suspend (String) -> Track = { calls++; song(1) }
        val source = song(1)
        assertEquals("1", source.catalogueAudioId(resolve))
        for (bad in listOf(source.copy(id = "cloud:2:1"), source.copy(uri = "content://sample"),
            source.copy(id = "local:1"), source.copy(audioId = "", hash = null, fileId = "3"))) {
            assertFalse(bad.canOpenCatalogue())
            assertTrue(runCatching { bad.catalogueAudioId(resolve) }.isFailure)
        }
        assertEquals(0, calls)
        val missing = source.copy(audioId = "0")
        assertEquals("1", missing.catalogueAudioId(resolve))
        assertEquals(1, calls)
        assertTrue(runCatching { missing.catalogueAudioId { source.copy(hash = "b".repeat(32)) } }.isFailure)
        assertTrue(runCatching { missing.catalogueAudioId { source.copy(audioId = "0") } }.isFailure)
    }

    @Test fun exactRecordingCannotBorrowAnIdFromAnotherKnownAlbum() = runBlocking {
        val missing = song(1).copy(audioId = "")
        assertTrue(runCatching { missing.catalogueAudioId { song(2) } }.isFailure)
        for (unknown in listOf("", "0")) {
            assertEquals("2", missing.catalogueAudioId { song(2).copy(albumId = unknown) })
            assertEquals("2", missing.copy(albumId = unknown).catalogueAudioId { song(2) })
        }
    }

    @Test fun excludesOriginalAndDeduplicatesOverlapsWithoutCollapsingDifferentAlbums() {
        val first = VersionWindow().append(song(1), "1", page(1, 5, 1, 2, 3))
        assertTrue(first.more)
        val last = first.append(song(1), "1", page(2, 5, 3, 4))
        assertEquals(listOf("2", "3", "4"), last.items.map { it.audioId })
        assertFalse(last.more)
        for (invalid in listOf(page(2, 5), page(2, 5, 2, 3), page(3, 5, 4), page(2, 4, 4))) {
            assertTrue(runCatching { first.append(song(1), "1", invalid) }.isFailure)
        }
        val partial = first.copy(estimated = true)
        assertFalse(partial.append(song(1), "1", page(2, 3)).more)
    }

    @Test fun missingCountsCannotOverrideKnownTotalsOnFullOrShortPages() {
        val first = VersionWindow().append(song(1), "1", page(1, 7, 1, 2))
        val full = first.append(song(1), "1", page(2, 5, 3, 4).copy(estimated = true))
        assertEquals(7, full.total)
        assertFalse(full.estimated)
        assertTrue(full.more)
        val short = full.append(song(1), "1", page(3, 5, 5).copy(estimated = true))
        assertTrue(short.more)
        val last = short.append(song(1), "1", page(4, 8, 6, 7).copy(estimated = true))
        assertFalse(last.more)
        assertEquals(7, last.total)
    }

    @Test fun retryKeepsThePageAndReusesTheVerifiedIdUntilDismissal() = runBlocking {
        val calls = mutableListOf<Int>()
        var resolutions = 0
        val versions = SongVersions(this, { resolutions++; song(1) }) { id, n ->
            calls += n
            assertEquals("1", id)
            if (calls.size == 2) error("断网")
            if (n == 1) page(1, 2, 2) else page(2, 2, 3)
        }
        versions.open(song(1).copy(audioId = ""))
        versions.load()
        yield()
        versions.load(true)
        yield()
        assertEquals("断网", versions.error)
        assertEquals(listOf(song(2)), versions.result.items)
        versions.retry()
        yield()
        assertEquals(listOf(song(2), song(3)), versions.result.items)
        assertEquals(listOf(1, 2, 2), calls)
        assertEquals(1, resolutions)
        assertNull(versions.error)
        versions.close()
        assertNull(versions.source)
        assertTrue(versions.result.items.isEmpty())
    }

    @Test fun replacementAndCloseIgnoreLateResultsAndFailures() = runBlocking {
        val versions = SongVersions(this, { error("unexpected") }) { id, _ ->
            if (id == "1") {
                try { awaitCancellation() } catch (_: CancellationException) {
                    withContext(NonCancellable) { yield() }
                    error("过期")
                }
            }
            page(1, 1, 4)
        }
        versions.open(song(1))
        yield()
        versions.open(song(3))
        repeat(4) { yield() }
        assertEquals(listOf(song(4)), versions.result.items)
        assertNull(versions.error)
        versions.open(song(1))
        yield()
        versions.close()
        repeat(4) { yield() }
        assertNull(versions.error)
        assertFalse(versions.loading)
        assertNull(versions.source)
    }
}

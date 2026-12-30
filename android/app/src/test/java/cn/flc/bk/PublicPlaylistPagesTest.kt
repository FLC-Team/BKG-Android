package cn.flc.bk

import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.Track as ApiTrack

class PublicPlaylistPagesTest {
    private val normal = ApiTrack("a".repeat(32), "3", "6", "示例", "", "", "", 100L, 1)
    private fun row(file: Int, recording: String = "6") =
        normal.copy(fileId = file.toString(), albumAudioId = recording).publicRow("g_1")

    private fun shield(file: Int) =
        ApiTrack("", "", "", "", "", "", "", 0L, -1, file.toString(), unavailable = true).publicRow("g_1")

    /** Mirror api::page_start and normalize::total, including a full page's extra probe. */
    private fun batch(page: Int, size: Int, tracks: List<Track>, total: Int? = null): Results {
        val estimate = (page - 1) * size + tracks.size + if (tracks.size >= size) 1 else 0
        return Results(tracks, total = total ?: estimate, page = page, estimated = total == null)
    }

    @Test fun smallerFirstPageChangesTheOffsetEvenWithNoTotal() = runBlocking {
        val songs = (1..67).map { row(it) }
        val sizes = mutableListOf<Int>()
        val previews = mutableListOf<Results>()
        val buffer = mutableListOf<Track>()
        val result = completePublicTracks({ previews.add(it) }) { page, size ->
            sizes.add(size)
            val offset = (page - 1) * size
            buffer.clear()
            buffer.addAll(songs.drop(offset).take(minOf(size, 30)))
            batch(page, size, buffer)
        }
        buffer.clear()
        assertEquals(listOf(50, 30, 30), sizes)
        assertEquals(listOf(30, 60), previews.map { it.received })
        assertEquals(listOf(31, 61), previews.map { it.total })
        assertTrue(previews.all { it.more && it.estimated && !it.loading })
        assertEquals(songs.take(30), previews.first().tracks)
        assertThrows(IndexOutOfBoundsException::class.java) { previews.first().tracks[30] }
        assertEquals(songs.take(60), previews.last().tracks)
        assertEquals(songs, result.tracks)
        assertEquals(67, result.total)
        assertFalse(result.more)
    }

    @Test fun anExactMultipleNeedsAnEmptyProbeOnlyWhenNoTotalWasGiven() = runBlocking {
        for (count in listOf(0, 7, 50, 100)) {
            for (declared in listOf(false, true)) {
                val songs = (1..count).map { row(it) }
                val sizes = mutableListOf<Int>()
                val result = completePublicTracks({ assertTrue(it.more) }) { page, size ->
                    sizes.add(size)
                    batch(page, size, songs.drop((page - 1) * size).take(size), count.takeIf { declared })
                }
                val pages = if (count == 0) 1 else (count + 49) / 50 + if (declared) 0 else 1
                assertEquals(pages, sizes.size)
                assertEquals(50, sizes.first())
                if (count == 7 && !declared) assertEquals(7, sizes.last())
                assertEquals(songs, result.tracks)
                assertFalse(result.more)
                assertEquals(count, result.total)
            }
        }
    }

    @Test fun aConfirmedTotalSurvivesMissingTotalsBeforeAndAfterItsPage() = runBlocking {
        val tracks = (1..9).map { row(it) }
        val previews = mutableListOf<Results>()
        val result = completePublicTracks({ previews.add(it) }) { page, size ->
            assertEquals(if (page == 1) 50 else 3, size)
            assertTrue(page <= 3)
            batch(page, size, tracks.drop((page - 1) * size).take(3), if (page == 2) 9 else null)
        }
        assertEquals(listOf(4, 9), previews.map { it.total })
        assertEquals(listOf(true, false), previews.map { it.estimated })
        assertEquals(tracks, result.tracks)
        assertFalse(result.more)
        assertFalse(result.estimated)
    }

    @Test fun aThousandOccurrencesKeepTheirOrderAndTheShieldedPosition() = runBlocking {
        val tracks = (1..1001).map { if (it == 177) shield(it) else row(it) }
        var previews = 0
        val result = completePublicTracks({
            assertTrue(it.more)
            assertEquals(++previews * 30, it.count)
            assertEquals(1001, it.total)
        }) { page, size ->
            assertEquals(if (page == 1) 50 else 30, size)
            val offset = (page - 1) * size
            batch(page, size, tracks.subList(offset, minOf(offset + 30, tracks.size)), tracks.size)
        }
        assertEquals(33, previews)
        assertEquals(34, result.page)
        assertEquals(tracks, result.tracks)
        assertTrue(result.tracks[176].unavailable)
        val playable = result.tracks.playableRows()
        assertEquals(1000, playable.size)
        assertEquals("178", playable[176].fileId)
        assertEquals(1, playable.map { it.recordingId }.distinct().size)
    }

    @Test fun onlyAnExplicitEmptyFirstPageCanCarryThePublicationProof() = runBlocking {
        val empty = Results(page = 1, emptyPlaylistId = "g_201")
        for (batch in listOf(empty, empty.copy(estimated = true), empty.copy(emptyPlaylistId = null))) {
            val output = completePublicTracks({ fail() }) { _, _ -> batch }
            assertEquals(if (batch == empty) "g_201" else null, output.emptyPlaylistId)
        }
        val one = completePublicTracks({ assertEquals(1, it.count) }) { page, _ ->
            if (page == 1) Results(listOf(row(1)), total = 1, page = page, estimated = true)
            else empty.copy(page = page, total = 1)
        }
        assertEquals(1, one.count)
        assertNull(one.emptyPlaylistId)
    }

    @Test fun anOverlapCannotHideBehindADifferentRecordingOrShieldMarker() {
        val first = listOf(row(1), row(2), shield(3))
        for (next in listOf(
            first, listOf(row(2), row(4), row(5)), listOf(row(1, "7"), row(4), row(5)),
            listOf(row(3), row(4), row(5)), listOf(shield(2), row(4), row(5)),
            listOf(row(4), row(4), row(5))
        )) {
            val previews = mutableListOf<Results>()
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    completePublicTracks({ previews.add(it) }) { page, size ->
                        batch(page, size, if (page == 1) first else next, 6)
                    }
                }
            }
            assertEquals(first, previews.single().tracks)
            assertTrue(previews.single().more)
        }
    }

    @Test fun truncatedContradictoryOrMalformedPagesCannotReturnACompleteList() {
        val first = batch(1, 50, listOf(row(1), row(2)), 4)
        val tail = batch(2, 2, listOf(row(3), row(4)), 4)
        for (invalid in listOf(
            tail.copy(total = 3), tail.copy(total = 5), tail.copy(page = 3),
            tail.copy(received = 3), tail.copy(total = -1, estimated = true),
            tail.copy(error = "失败"), tail.copy(loading = true), tail.copy(fromSnapshot = true),
            batch(2, 2, emptyList()), batch(2, 2, listOf(row(3))),
            batch(2, 2, listOf(row(3), row(4), row(5)))
        )) {
            assertThrows(IllegalStateException::class.java) {
                runBlocking { completePublicTracks({ assertEquals(1, it.page) }) { page, _ ->
                    if (page == 1) first else invalid
                } }
            }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { completePublicTracks({ fail() }) { _, _ -> first.copy(total = 1) } }
        }
    }

    @Test fun cancellationWhileReceivingAPagePreventsPublicationAndContinuation() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val job = launch {
            completePublicTracks({ fail("cancelled page exposed") }) { page, size ->
                calls++
                withContext(NonCancellable) { gate.await() }
                batch(page, size, listOf(row(1)), 2)
            }
        }
        yield()
        job.cancel()
        gate.complete(Unit)
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, calls)
    }
}

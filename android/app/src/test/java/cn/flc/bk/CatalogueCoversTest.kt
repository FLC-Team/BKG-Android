package cn.flc.bk

import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CatalogueCoversTest {
    @get:Rule val temp = TemporaryFolder()
    private val hash = "ab".repeat(16)
    private fun song(id: Int, album: Int = 29) = Track(
        "kg:$hash:$id:$album", "私人显示名", artist = "署名", fileId = "801",
        hash = hash, audioId = id.toString(), albumId = album.toString()
    )
    private fun image(id: Int) = "https://sample.kgimg.com/cover/$id.jpg"
    private val key = checkNotNull(artworkKey("guest", image(1)))
    private val fresh = StoredArtwork(byteArrayOf(1, 2, 3), Long.MAX_VALUE)

    @Test fun aScrollingRowCanLeaveAnInFlightDownloadToTheRemainingScreens() = runBlocking {
        val calls = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        CatalogueCovers({ true }) { error("unexpected lookup") }.use { source ->
            val readers = List(6) {
                async(start = CoroutineStart.UNDISPATCHED) {
                    source.picture(key, false) {
                        calls.incrementAndGet()
                        started.complete(Unit)
                        finish.await()
                        ArtworkRead(fresh, reused = false)
                    }
                }
            }
            withTimeout(3000) { started.await() }
            readers.first().cancelAndJoin()
            finish.complete(Unit)
            for (reader in readers.drop(1)) {
                val result = checkNotNull(reader.await())
                assertSame(fresh, result.record)
                assertTrue(result.reused)
            }
            assertEquals(1, calls.get())
        }
    }

    @Test fun lastDismissalAndSessionClosureCancelImageTransport() = runBlocking {
        for (logout in listOf(false, true)) {
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            CatalogueCovers({ true }) { error("unexpected lookup") }.use { source ->
                val readers = List(2) {
                    async(start = CoroutineStart.UNDISPATCHED) {
                        source.picture(key, false) {
                            started.complete(Unit)
                            try { awaitCancellation() } finally { cancelled.complete(Unit) }
                        }
                    }
                }
                withTimeout(3000) { started.await() }
                readers.first().cancelAndJoin()
                assertFalse(cancelled.isCompleted)
                if (logout) source.close() else readers.last().cancel()
                withTimeout(3000) { cancelled.await(); readers.last().join() }
                assertTrue(readers.last().isCancelled)
            }
        }
    }

    @Test fun overlappingMissesDoNotTriggerSerialRetriesOrBlockAFutureAttempt() = runBlocking {
        val calls = AtomicInteger()
        val finish = CompletableDeferred<Unit>()
        CatalogueCovers({ true }) { error("unexpected lookup") }.use { source ->
            val readers = List(8) {
                async(start = CoroutineStart.UNDISPATCHED) {
                    source.picture(key, false) {
                        calls.incrementAndGet()
                        finish.await()
                        null
                    }
                }
            }
            finish.complete(Unit)
            assertTrue(readers.awaitAll().all { it == null })
            assertEquals(1, calls.get())
            val retry = source.picture(key, false) { ArtworkRead(fresh, reused = false) }
            assertSame(fresh, retry?.record)
        }
    }

    @Test fun transientResponsesAndExpiredDownloadsCannotBeSharedAsFreshPictures() = runBlocking {
        CatalogueCovers({ true }) { error("unexpected lookup") }.use { source ->
            val signed = checkNotNull(artworkKey("guest", image(1) + "?token=example"))
            assertNull(source.picture(signed, false) { error("temporary URL reached shared loading") })
            for (record in listOf(fresh.copy(expires = 0L), fresh.copy(expires = 1L, offlineSince = 1L))) {
                val finish = CompletableDeferred<Unit>()
                val first = async(start = CoroutineStart.UNDISPATCHED) {
                    source.picture(key, false) { finish.await(); ArtworkRead(record, reused = false) }
                }
                val second = async(start = CoroutineStart.UNDISPATCHED) {
                    source.picture(key, false) { ArtworkRead(fresh, reused = false) }
                }
                finish.complete(Unit)
                assertSame(record, first.await()?.record)
                assertSame(fresh, second.await()?.record)
            }
        }
    }

    @Test fun imageFlightsAreSeparateAcrossOwnersSessionsBudgetsAndReconnects() = runBlocking {
        val finish = CompletableDeferred<Unit>()
        CatalogueCovers({ true }) { error("unexpected lookup") }.use { source ->
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                source.picture(key, false) { finish.await(); null }
            }
            suspend fun independent(
                covers: CatalogueCovers = source, target: ArtworkKey = key, background: Boolean = false
            ) {
                val answer = withTimeout(3000) {
                    covers.picture(target, background) { ArtworkRead(fresh, reused = false) }
                }
                assertSame(fresh, answer?.record)
            }
            independent(target = key.copy(owner = "a".repeat(64)))
            independent(background = true)
            CatalogueCovers({ true }) { error("unexpected lookup") }.use { independent(it) }
            source.reconnected()
            independent()
            finish.complete(Unit)
            assertNull(first.await())
        }
    }

    @Test fun localCloudAndMismatchedRecordingsNeverReachTheApi() = runBlocking {
        val valid = song(7)
        val requests = mutableListOf<Track>()
        CatalogueCovers({ true }, collect = {}) { rows ->
            requests += rows
            rows.map { image(7) }
        }.use { source ->
            for (track in listOf(
                valid.copy(id = "cloud:1:1"), valid.copy(cloudName = "private"),
                valid.copy(uri = "content://sample/item"), valid.copy(id = "restricted:21:1"),
                valid.copy(hash = "cd".repeat(16)), valid.copy(audioId = "5"),
                valid.copy(albumId = "11"), Track("artist-card", "卡片")
            )) {
                assertNull(track.remoteCover())
                assertNull(source.resolve(track))
            }
            assertEquals(CoverSource.Address(image(7)), valid.copy(artwork = image(7)).remoteCover())
            assertEquals(image(7), source.resolve(valid.asPlaylistRow()))
            assertEquals(listOf(valid.catalogueRequest()), requests)
            assertEquals("", requests.single().fileId)
            assertEquals("", requests.single().title)
        }
    }

    @Test fun coalescesVisibleRowsAndDropsThoseThatScrollOutBeforeDispatch() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val calls = mutableListOf<List<Track>>()
        CatalogueCovers({ true }, collect = { gate.await() }) { rows ->
            calls += rows
            rows.map { image(it.audioId.toInt()) }
        }.use { source ->
            val visible = (1..51).map { id -> async(start = CoroutineStart.UNDISPATCHED) { source.resolve(song(id)) } }
            val extra = async(start = CoroutineStart.UNDISPATCHED) { source.resolve(song(3).asPlaylistRow()) }
            visible[0].cancelAndJoin()
            gate.complete(Unit)
            assertEquals(image(3), extra.await())
            assertEquals((2..51).map(::image), visible.drop(1).awaitAll())
            assertEquals(listOf(1, 49), calls.map { it.size }.sorted())
            assertEquals((2..51).toList(), calls.flatten().map { it.audioId.toInt() }.sorted())
        }
    }

    @Test fun lastDismissalCancelsTransportButOneReaderDoesNot() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        CatalogueCovers({ true }, collect = {}) {
            started.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }.use { source ->
            val first = async(start = CoroutineStart.UNDISPATCHED) { source.resolve(song(3)) }
            val second = async(start = CoroutineStart.UNDISPATCHED) { source.resolve(song(3).asPlaylistRow()) }
            withTimeout(3000) { started.await() }
            first.cancelAndJoin()
            assertFalse(cancelled.isCompleted)
            second.cancelAndJoin()
            withTimeout(3000) { cancelled.await() }
        }
    }

    @Test fun dismissingTheOnlyVisibleRowBeforeCollectionNeverIssuesARequest() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val left = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        CatalogueCovers({ true }, collect = {
            entered.complete(Unit)
            try { awaitCancellation() } finally { left.complete(Unit) }
        }) {
            calls.incrementAndGet()
            listOf(image(1))
        }.use { source ->
            val row = async { source.resolve(song(1)) }
            withTimeout(3000) { entered.await() }
            row.cancelAndJoin()
            withTimeout(3000) { left.await() }
            assertEquals(0, calls.get())
        }
    }

    @Test fun closingLoginRejectsEvenAnUncooperativeTransport() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val response = CompletableDeferred<Unit>()
        val source = CatalogueCovers({ true }, collect = {}) {
            entered.complete(Unit)
            withContext(NonCancellable) { response.await() }
            listOf(image(4))
        }
        try {
            val row = async { source.resolve(song(4)) }
            withTimeout(3000) { entered.await() }
            source.close()
            response.complete(Unit)
            withTimeout(3000) { row.join() }
            assertTrue(row.isCancelled)
            assertNull(source.resolve(song(4)))
        } finally {
            response.complete(Unit)
            source.close()
        }
    }

    @Test fun lateOrOutOfScopeAnswersCannotWarmAnotherLogin() = runBlocking {
        var active = true
        val running = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val source = CatalogueCovers({ active }, collect = {}) {
            running.complete(Unit)
            finish.await()
            listOf(image(1))
        }
        try {
            val result = async { source.resolve(song(1)) }
            withTimeout(3000) { running.await() }
            active = false
            finish.complete(Unit)
            assertNull(result.await())
            active = true
            source.close()
            assertNull(source.resolve(song(1)))
        } finally { source.close() }
    }

    @Test fun reconnectRetainsConfirmedCoversAndRetriesPartialMisses() = runBlocking {
        val calls = mutableListOf<List<String>>()
        val release = CompletableDeferred<Unit>()
        CatalogueCovers({ true }, collect = { release.await() }) { rows ->
            calls += rows.map { it.audioId }
            if (calls.size == 1) listOf(image(1), "") else listOf(image(2))
        }.use { source ->
            val batch = (1..2).map { id -> async(start = CoroutineStart.UNDISPATCHED) { source.resolve(song(id)) } }
            release.complete(Unit)
            assertEquals(listOf(image(1), null), batch.awaitAll())
            assertNull(source.resolve(song(2)))
            source.reconnected()
            assertEquals(image(1), source.resolve(song(1)))
            assertEquals(image(2), source.resolve(song(2)))
            assertEquals(listOf(listOf("1", "2"), listOf("2")), calls)
        }
    }

    @Test fun oldMissThatFinishesAfterReconnectCannotSuppressAnotherReader() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        CatalogueCovers({ true }, collect = {}) {
            if (calls.incrementAndGet() == 1) {
                started.complete(Unit)
                finish.await()
                listOf("")
            } else listOf(image(2))
        }.use { source ->
            val prior = async { source.resolve(song(2)) }
            withTimeout(3000) { started.await() }
            source.reconnected()
            val retry = async(start = CoroutineStart.UNDISPATCHED) { source.resolve(song(2)) }
            finish.complete(Unit)
            assertNull(prior.await())
            assertEquals(image(2), retry.await())
            assertEquals(image(2), source.resolve(song(2)))
            assertEquals(2, calls.get())
        }
    }

    @Test fun stableUrlAndMissesExpireWhileBadBatchesCanBeRetried() = runBlocking {
        var time = 10L
        val calls = AtomicInteger()
        CatalogueCovers({ true }, { time }, collect = {}) {
            when (calls.incrementAndGet()) {
                1 -> emptyList()
                2 -> listOf(image(7))
                3 -> listOf(image(7) + "?token=demo")
                else -> listOf("content://local/private")
            }
        }.use { source ->
            val track = song(7)
            try { source.resolve(track); fail("accepted truncated batch") }
            catch (e: IllegalStateException) { assertEquals("Incomplete catalogue cover batch", e.message) }
            assertEquals(image(7), source.resolve(track))
            time += 59_999
            assertEquals(image(7), source.resolve(track))
            time++
            assertNull(source.resolve(track))
            assertNull(source.resolve(track))
            assertEquals(3, calls.get())
            time += 60_000
            assertNull(source.resolve(track))
            assertEquals(4, calls.get())
        }
    }

    @Test fun coverlessSnapshotCanFindAnAllowedImageOfflineWithoutSavingItsUrl() {
        val directory = ArtworkStore(temp.root)
        val original = song(1)
        val owner = "guest"
        fun key(track: Track, scope: String = owner) = checkNotNull(artworkKey(scope, checkNotNull(track.remoteCover())))
        val lookupKey = key(original)
        val stored = StoredArtwork(byteArrayOf(5, 2, 1), 1020L, 1000L)
        assertTrue(directory.put(lookupKey, stored, 1000L) { true })
        val restarted = ArtworkStore(temp.root)
        val otherOccurrence = original.asPlaylistRow()
        assertEquals(lookupKey, key(otherOccurrence))
        assertEquals(original.coverKey(), otherOccurrence.coverKey())
        assertArrayEquals(stored.data, restarted.get(key(otherOccurrence), 1050L, true)?.data)
        assertNull(restarted.get(key(original, "a".repeat(64)), 1050L, true))
        assertNull(restarted.get(key(song(2)), 1050L, true))
        assertNull(restarted.get(key(song(1, 30)), 1050L, true))
        val playing = PlaybackState(queue = listOf(original), currentIndex = 0)
        assertEquals(lookupKey, artworkKey(owner, playing.activeArtwork().single()))
        assertNull(restarted.get(lookupKey, 1050L, false))
    }
}

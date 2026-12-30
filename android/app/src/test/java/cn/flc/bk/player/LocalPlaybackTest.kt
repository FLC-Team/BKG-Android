package cn.flc.bk.player

import cn.flc.bk.HistoryConsent
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalPlaybackTest {
    private val hash = "ab".repeat(16)
    private val song = Track("kg:$hash:8:9:entry:10", "目录甲", hash = hash, audioId = "8", albumId = "9",
        fileId = "10", durationMs = 40_000)
    private val file = Track("local:content://media/external/audio/media/1", "本机文件名甲",
        uri = "content://media/external/audio/media/2", durationMs = 40_000)
    private val remote = PlaybackSource("https://example.invalid/grant", "320")
    private val offline = PreloadConditions()
    private val cellular = PreloadConditions(Network.METERED)
    private val wifi = PreloadConditions(Network.UNMETERED)
    private val policy = PreloadPolicy()

    @Test fun confirmedStreamRepairCanCheckAnIndexedCopyWithoutChangingTheQueueOrSpendingAGrant() = runBlocking {
        val queue = PlayQueue(listOf(song, song.copy(title = "下一行")), 0, priority = listOf(1))
        val original = PlaybackService.Request(checkNotNull(queue.at(0)), resume = true)
        val intent = PlaybackIntent().apply { request(true) }
        val matches = LocalMatches()
        val repair = checkNotNull(original.planRecovery(true, false, true, intent) { matches.canTry(it) })
        assertSame(original.choice, repair.choice)
        assertTrue(repair.resume && repair.recovered && !repair.onlineOnly && !repair.localOnly)
        assertEquals(listOf(1), repair.choice.base.priority)
        val selected = checkNotNull(catalogueSource(song, "flac", matches.canTry(song, repair.onlineOnly),
            { file }, { error("a verified file cannot claim the online retry") },
            { _, _ -> error("unexpected online grant") }))
        assertEquals(file.uri, selected.url)
        assertTrue(selected.localMatch && selected.quality.isEmpty())
        assertTrue(matches.reject(song))
        assertTrue(checkNotNull(original.planRecovery(true, false, true, intent) { matches.canTry(it) }).onlineOnly)
        assertNull(repair.planRecovery(true, false, true, intent) { error("cannot repeat the repair") })
    }

    @Test fun anAdoptedSuccessorCanRecheckTheFileWithoutAdvancingOrRenewingTheGrant() = runBlocking {
        val queue = PlayQueue(listOf(file, song, file.copy(title = "稍后")), 0, priority = listOf(1, 2))
        val row = checkNotNull(queue.navigate(1, auto = true))
        val attempts = NavigationAttempts()
        val intent = PlaybackIntent().apply { request(true) }
        val preload = PlaybackService.Request(row, automatic = true)
        val noLookup: (Track) -> Boolean = { error("ineligible lookup") }
        assertNull(preload.planRecovery(false, false, true, intent, noLookup))
        val incoming = preload.copy(navigation = attempts)
        val repair = checkNotNull(incoming.planRecovery(false, false, true, intent) {
            assertSame(song, it)
            true
        })
        assertSame(row, repair.choice)
        assertSame(attempts, repair.confirmedNavigation)
        assertEquals(TrackChange.AUTO, repair.change)
        assertTrue(repair.recovered && !repair.resume && !repair.onlineOnly)
        val match = catalogueSource(song, "320", !repair.onlineOnly, { file },
            { error("file hit must not wait for a route") }, { _, _ -> error("no second grant") })
        assertTrue(checkNotNull(match).localMatch)
        assertTrue(attempts.canRecover)
        assertEquals(listOf(1, 2), queue.priority)
        assertEquals(listOf(2), repair.choice.confirm().priority)
        assertNull(repair.planRecovery(false, false, true, intent, noLookup))
        assertNull(incoming.copy(automatic = false).planRecovery(false, false, true, intent, noLookup))
        assertNull(incoming.planRecovery(false, false, false, intent, noLookup))
        assertTrue(checkNotNull(incoming.copy(onlineOnly = true).planRecovery(false, false, true, intent, noLookup)).onlineOnly)
        intent.request(false)
        assertNull(incoming.planRecovery(false, false, true, intent, noLookup))
    }

    @Test fun aStaleSuccessorMatchKeepsTheSameNetworkLimit() = runBlocking {
        val queue = PlayQueue(listOf(file, song), 0)
        val attempts = NavigationAttempts()
        val incoming = PlaybackService.Request(checkNotNull(queue.navigate(1, auto = true)),
            automatic = true, navigation = attempts)
        val intent = PlaybackIntent().apply { request(true) }
        val repair = checkNotNull(incoming.planRecovery(false, false, true, intent) { true })
        val route = PreloadRoute<Int>(reportsBlocked = true)
        var grants = 0
        suspend fun tryGrant() = catalogueSource(song, "320", !repair.onlineOnly, { null }, {
            CandidateLoad(repair, preview = false).awaitContinuation(route, intent, true, 0L, {}) { true }
        }, { _, _ -> grants++; remote })
        assertNull(tryGrant())
        assertTrue(attempts.canRecover)
        route.available(1)
        route.capabilities(1, true, true, false, false)
        route.access(1, denied = false)
        assertSame(remote, tryGrant())
        assertFalse(attempts.canRecover)
        assertNull(tryGrant())
        assertNull(incoming.planRecovery(false, false, true, intent) { error("no more attempts") })
        assertEquals(1, grants)
    }

    @Test fun aRepairHintCannotOverrideExplicitSourceSelectionOrAnInterruptionVeto() {
        val queue = PlayQueue(listOf(song), 0)
        val row = checkNotNull(queue.at(0))
        val original = PlaybackService.Request(row, resume = true)
        val intent = PlaybackIntent().apply { request(true) }
        val noLookup: (Track) -> Boolean = { error("unexpected index access") }
        assertTrue(checkNotNull(original.copy(onlineOnly = true)
            .planRecovery(true, false, true, intent, noLookup)).onlineOnly)
        assertNull(original.copy(choice = row.copy(localOnly = true))
            .planRecovery(true, false, true, intent, noLookup))
        assertNull(original.planRecovery(true, false, false, intent, noLookup))
        assertNull(original.planRecovery(true, true, true, intent, noLookup))
        val repeat = checkNotNull(queue.replayRequest(automatic = true))
        assertTrue(checkNotNull(repeat.planRecovery(false, false, true, intent, noLookup)).onlineOnly)
        intent.press(2)
        assertNull(original.planRecovery(true, false, true, intent, noLookup))
        intent.request(false)
        assertNull(original.planRecovery(true, false, true, intent, noLookup))
    }

    @Test fun aRevokedFileDoesNotBypassNetworkGatingOrConsumeTheActiveOccurrence() = runBlocking {
        val queue = PlayQueue(listOf(song), 0)
        val original = PlaybackService.Request(checkNotNull(queue.at(0)), resume = true)
        val intent = PlaybackIntent().apply { request(true) }
        val repair = checkNotNull(original.planRecovery(true, false, true, intent) { true })
        val route = PreloadRoute<Int>(reportsBlocked = true)
        var requests = 0
        suspend fun attempt(): PlaybackSource? {
            val candidate = CandidateLoad(repair, preview = false)
            return catalogueSource(song, "320", !repair.onlineOnly, { null }, {
                candidate.awaitContinuation(route, intent, true, 0L, {}) { true }
            }, { track, quality ->
                assertEquals("320", quality)
                assertSame(song, track)
                requests++
                remote
            })
        }
        assertNull(attempt())
        route.available(1)
        route.capabilities(1, true, true, false, false)
        assertNull(attempt())
        assertEquals(0, requests)
        route.access(1, denied = false)
        assertSame(remote, attempt())
        assertEquals(1, requests)
        assertSame(queue, repair.choice.base)
    }

    @Test fun switchingAtTwentyNineSecondsOnlyCompletesTheLocalListenOnce() {
        val token = HistoryConsent()
        val listen = Listening(elapsed = 29_000, syncElapsed = 29_000)
        listen.resetAnchor()
        listen.begin(35_000, 29_000, audible = true)
        assertNull(listen.finish(36_000, 30_000, audible = true, localMatch = true))
        assertTrue(listen.claim(120_000))
        assertTrue(listen.localHistoryOnly)
        assertEquals(0L, listen.syncElapsedMs)
        val continued = QueueSnapshot.decode(listen.saved().encode()).resumeListening()
        continued.begin(42_000, 30_000, audible = true, consent = token)
        assertNull(continued.finish(43_000, 31_000, audible = true, consent = token))
        assertFalse(continued.claim(120_000))
        assertFalse(continued.saved().canSync(song))
    }

    @Test fun anExactMatchNeverEntersThePublicIdentityOrCheckpoint() = runBlocking {
        val source = checkNotNull(catalogueSource(song, "320", true,
            lookup = { assertSame(song, it); file },
            allowNetwork = { error("Local hit must not use the network") },
            resolve = { _, _ -> error("Unexpected catalogue grant") }))
        assertTrue(source.localMatch)
        assertEquals(file.uri, source.url)
        assertEquals("", source.quality)
        assertFalse(source.toString().contains("content:"))
        val queue = PlayQueue(listOf(song), 0)
        // Even an accidental call to the explicit-local reauthorization path must be harmless.
        assertSame(queue, queue.withLocalGrant(source.url))
        val snapshot = QueueSnapshot(queue, positionMs = 12_345, reported = true)
        val encoded = snapshot.encode()
        assertFalse(encoded.contains("content://"))
        assertFalse(encoded.contains(file.title))
        assertFalse(encoded.contains("localMatch"))
        val recovered = QueueSnapshot.decode(encoded)
        assertTrue(recovered.reported)
        val state = recovered.asPaused()
        assertEquals(song, state.current)
        assertEquals(12_345L, state.positionMs)
        assertFalse(state.localMatch)
        assertFalse(state.playWhenReady)
        val confirmed = state.copy(localMatch = true, actualFormat = "FLAC")
        assertEquals("本机文件 · FLAC", confirmed.qualityStatus(song))
        assertFalse(confirmed.qualityStatus(song.copy(id = "other")).contains("本机文件"))
    }

    @Test fun revokedMissingAndRemoteDocumentsCannotEscalateAnOfflineHint() = runBlocking {
        val stale = listOf(null, file.copy(uri = null), file.copy(uri = "content://example.drive/document/1"),
            file.copy(uri = "content://media/external/images/media/1"), file.copy(uri = "file:///example"),
            file.copy(uri = file.uri + "?private=example"), file.copy(hash = hash), song)
        for (value in stale) {
            for (conditions in listOf(offline, cellular, wifi.copy(lowPower = true))) {
                val denied = catalogueSource(song, "320", true, { value }, { policy.allowsNetwork(conditions) },
                    { _, _ -> error("A stale index is not a network grant") })
                assertNull(denied)
            }
            val fallback = catalogueSource(song, "320", true, { value }, { policy.allowsNetwork(wifi) },
                { track, quality ->
                    assertSame(song, track)
                    assertEquals("320", quality)
                    remote
                })
            assertSame(remote, fallback)
        }
    }

    @Test fun scopeCancellationAndNetworkLossDuringVerificationCannotStartARequest() = runBlocking {
        var grants = 0
        var conditions = wifi
        val result = catalogueSource(song, "128", true,
            lookup = { conditions = cellular; null },
            allowNetwork = { policy.allowsNetwork(conditions) },
            resolve = { _, _ -> grants++; remote })
        assertNull(result)
        for (value in listOf(file, null)) {
            val job = launch {
                catalogueSource(song, "128", true,
                    lookup = { cancel(); value },
                    allowNetwork = { true },
                    resolve = { _, _ -> grants++; remote })
                fail("Cancelled lookups cannot select either source")
            }
            job.join()
            assertTrue(job.isCancelled)
        }
        assertEquals(0, grants)
    }

    @Test fun aBadMatchIsRejectedForEveryOccurrenceButOnlyUntilIndexOrLoginReplacement() = runBlocking {
        val matches = LocalMatches()
        val duplicate = song.copy(id = "kg:${hash.uppercase()}:8:9:entry:11", hash = hash.uppercase(), fileId = "11")
        assertTrue(matches.canTry(song))
        assertTrue(matches.canTry(duplicate))
        assertTrue(matches.reject(song))
        assertFalse(matches.reject(duplicate))
        assertFalse(matches.canTry(duplicate))
        val distinct = "cd".repeat(16)
        assertTrue(matches.canTry(song.copy(id = "kg:$distinct:8:9", hash = distinct)))
        suspend fun choose(onlineOnly: Boolean) = catalogueSource(duplicate, "320", matches.canTry(duplicate, onlineOnly),
            lookup = { error("Do not select a rejected file or override an explicit quality choice") },
            allowNetwork = { true }, resolve = { track, quality ->
                assertSame(duplicate, track)
                assertEquals("320", quality)
                remote
            })
        assertSame(remote, choose(false))
        matches.reset()
        assertTrue(matches.canTry(duplicate))
        assertSame(remote, choose(true))
        assertTrue(matches.canTry(duplicate))
    }

    @Test fun onlyAnOrdinaryCanonicalRecordingCanUseTheIndex() {
        val matches = LocalMatches()
        for (other in listOf(file, song.copy(uri = file.uri), song.copy(id = "cloud:guest:8"),
            song.copy(cloudAudioId = "8"), song.copy(albumId = "12"), song.copy(hash = "short"),
            song.copy(id = "kg::8:9", hash = null), song.copy(id = "restricted:list:10"))) {
            assertFalse(matches.canTry(other))
            assertFalse(matches.reject(other))
        }
        assertTrue(matches.canTry(song))
    }

    @Test fun aLocalHintCanReopenAfterLowPowerButARejectedLookupWaitsForNetwork() {
        val turn = PreloadTurn()
        val votes = ShuffleVotes()
        val queue = PlayQueue(listOf(file, song), 0).withMode(PlayMode.SHUFFLE).enqueue(song)
        val reserved = votes.reserve(queue)
        assertEquals(song, reserved?.track)
        fun attempt(conditions: PreloadConditions, hint: Boolean = true, options: PreloadPolicy = policy): Choice? {
            turn.reconsider(options, conditions)
            return turn.select(queue, votes, options, conditions) { hint && it === song }
        }
        assertNull(attempt(offline.copy(lowPower = true)))
        assertNull(attempt(cellular, options = policy.copy(enabled = false)))
        assertSame(reserved, attempt(offline))
        turn.defer(song, match = true)
        assertNull(attempt(cellular.copy(lowPower = true)))
        assertSame(reserved, attempt(cellular))
        // A failed verification may leave a stale badge. Do not reread the same file on each event.
        turn.defer(song)
        repeat(3) { assertNull(attempt(offline)); assertNull(attempt(cellular)) }
        assertSame(reserved, attempt(wifi))
        turn.reset()
        assertNull(attempt(offline, hint = false))
        assertSame(reserved, attempt(wifi, hint = false))
        assertEquals(file, queue.current)
        assertEquals(listOf(1), queue.priority)
    }

    @Test fun onlineReplaysCannotReuseTheOldDecoderOrAnIdenticalPreload() {
        val cloud = Track("cloud:fixture:8", "云盘", cloudAudioId = "8")
        for (track in listOf(song, cloud)) {
            val queue = PlayQueue(listOf(track), 0)
            val preload = PlaybackService.Request(Choice(queue, 0), automatic = true)
            for (at in listOf(0L, 12_345L)) {
                val request = checkNotNull(queue.replayRequest(automatic = at == 0L, at = at))
                assertEquals(at, request.replayAt)
                assertEquals(at == 0L, request.automatic)
                assertFalse(request.resume)
                assertFalse(request.acceptsPreload(preload, sameQuality = true))
                assertEquals(queue, request.choice.confirm())
            }
        }
        assertNull(PlayQueue(listOf(file), 0).replayRequest(automatic = true))
    }

    @Test fun theNextTurnChecksTheFileAgainWithoutConsumingAnInsertionOrMovingShuffleHistory() {
        val duplicate = song.copy()
        val shuffled = PlayQueue(listOf(song, file, duplicate), index = 2, mode = PlayMode.SHUFFLE,
            priority = listOf(2, 1), history = listOf(0, 2, 1), cursor = 1, remaining = setOf(1))
        val single = shuffled.withMode(PlayMode.SINGLE)
        for (queue in listOf(shuffled, single, PlayQueue(listOf(song), 0))) {
            val request = checkNotNull(queue.replayRequest(automatic = true))
            val choice = request.choice
            assertEquals(0L, request.replayAt)
            assertNull(request.navigation)
            assertSame(queue.current, choice.track)
            assertFalse(choice.direct)
            assertEquals(queue, choice.confirm())
            assertNull(NavigationAttempts().next(choice, ShuffleVotes(), trackFailure = true,
                wantsPlay = true, interrupted = false, automatic = true))
        }
        assertNull(PlayQueue().replayRequest())
    }

    private fun Listening.saved() = QueueSnapshot(PlayQueue(listOf(song), 0), elapsedMs, elapsedMs, reported,
        coverage(), localHistoryOnly = localHistoryOnly, syncElapsedMs = syncElapsedMs, syncReported = syncReported)

    @Test fun localTimeCannotEarnAnOnlineHistoryTicketAfterAHandoffOrColdStart() {
        val first = Listening()
        first.begin(0, 0, audible = true)
        for (at in 1_000L..28_000L step 1_000L) first.sample(at, at, playing = true, localMatch = true)
        first.finish(29_000, 29_000, audible = true, localMatch = true)
        assertFalse(first.claim(120_000))
        assertTrue(first.localHistoryOnly)
        val saved = first.saved()
        val cold = QueueSnapshot.decode(saved.encode("key"), saved.encodeProgress("key"))
        for (listen in listOf(first, cold.resumeListening())) {
            listen.resetAnchor()
            listen.begin(40_000, 29_000, audible = true)
            listen.finish(41_000, 30_000, audible = true)
            assertEquals(30_000L, listen.elapsedMs)
            assertTrue(listen.claim(120_000))
            assertFalse(listen.saved().canSync(song))
            assertFalse(listen.claim(120_000))
        }
        // Queue-only recovery starts a fresh listen; a full recovery preserves the privacy bit.
        assertFalse(QueueRecovery(QueueRestore.QUEUE).open(saved).resumeListening().localHistoryOnly)
        assertTrue(QueueRecovery(QueueRestore.FULL).open(saved).resumeListening().localHistoryOnly)
        val consent = HistoryConsent()
        val fresh = Listening(elapsed = 29_000, syncElapsed = 29_000)
        fresh.begin(0, 29_000, audible = true, consent = consent)
        assertSame(consent, fresh.finish(1_000, 30_000, audible = true, consent = consent))
        assertTrue(fresh.claim(120_000))
        assertTrue(fresh.saved().canSync(song))
        assertFalse(fresh.saved().canSync(file))
    }

    @Test fun localMatchErasesPartialOptedInTimeEvenDuringAQualifiedLocalTurn() {
        val token = HistoryConsent()
        val listen = Listening(elapsed = 48_000, reported = true, syncElapsed = 29_900)
        listen.begin(1_000, 48_000, true, token)
        assertNull(listen.finish(1_100, 48_100, true, localMatch = true, consent = token))
        assertTrue(listen.localHistoryOnly)
        assertEquals(0L, listen.syncElapsedMs)
        val cold = QueueSnapshot.decode(listen.saved().encode()).resumeListening()
        cold.begin(2_000, 48_100, true, token)
        for (at in 1_000L..31_000L step 1_000L) {
            assertNull(cold.sample(2_000 + at, 48_100 + at, true, consent = token))
        }
        assertEquals(0L, cold.syncElapsedMs)
        assertFalse(cold.syncReported)
        assertFalse(cold.saved().canSync(song))
    }

    @Test fun onlyCreditedLocalTimeMakesTheWholeTurnPrivate() {
        val listen = Listening(elapsed = 29_500)
        listen.begin(1_000, 1_000, audible = true)
        listen.finish(1_100, 1_100, audible = false, localMatch = true)
        listen.begin(1_200, 1_200, audible = true)
        listen.finish(1_300, 90_000, audible = true, localMatch = true)
        assertFalse(listen.localHistoryOnly)
        listen.begin(1_400, 1_400, audible = true)
        listen.finish(1_900, 1_900, audible = true, localMatch = true)
        assertTrue(listen.claim(120_000))
        assertFalse(listen.saved().canSync(song))
    }

    @Test fun aStaleDamagedOrOlderCheckpointCannotWeakenPrivateListening() {
        val snapshot = Listening(elapsed = 29_000, localHistoryOnly = true).saved()
        val full = snapshot.encode("private")
        val plain = snapshot.copy(localHistoryOnly = false)
        val checkpoints = listOf(
            null, "{", plain.encodeProgress("private"), plain.encodeProgress("other"),
            JSONObject(plain.encodeProgress("private")).apply { remove("localHistoryOnly") }.toString()
        )
        for (checkpoint in checkpoints) assertTrue(QueueSnapshot.decode(full, checkpoint).localHistoryOnly)
        val older = JSONObject(plain.encode("new")).apply { remove("localHistoryOnly") }.toString()
        assertFalse(QueueSnapshot.decode(older).localHistoryOnly)
        assertTrue(QueueSnapshot.decode(older, snapshot.encodeProgress("new")).localHistoryOnly)
        assertFalse(QueueSnapshot.decode(older, snapshot.encodeProgress("private")).localHistoryOnly)
        val malformed = JSONObject(older).put("localHistoryOnly", "no").toString()
        assertTrue(QueueSnapshot.decode(malformed).localHistoryOnly)
    }
}

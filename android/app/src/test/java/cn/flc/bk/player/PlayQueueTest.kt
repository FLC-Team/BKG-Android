package cn.flc.bk.player

import kotlin.random.Random
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlayQueueTest {
    private fun row(i: Int) = Track("track-$i", "曲目 #$i", "歌手 ${i % 4}",
        albumId = (i % 6 + 1).toString(), hash = i.toString())
    private val tracks = List(12, ::row)
    private val order = PlayQueue(tracks, 2)

    @Test fun selectionDoesNotMutateConfirmedSongsUntilReady() {
        val insertion = order.select(row(99))
        assertEquals(2, order.index)
        assertEquals(12, order.tracks.size)
        val confirmed = insertion.confirm()
        assertEquals(3, confirmed.index)
        assertEquals(row(99), confirmed.current)
        assertEquals(13, confirmed.tracks.size)
        assertEquals(9, order.select(row(9)).confirm().index)
        assertEquals(12, order.select(row(9)).confirm().tracks.size)
    }

    @Test fun priorityIsFifoWhileSingleRepeatOnlyAppliesAtNaturalEnd() {
        val single = order.withMode(PlayMode.SINGLE).enqueue(row(8)).enqueue(row(77)).enqueue(row(8))
        assertEquals(listOf(8, 12), single.priority)
        assertEquals(single, single.navigate(1, auto = true)!!.confirm())
        assertEquals(1, single.navigate(-1)!!.confirm().index)
        val first = single.navigate(1)!!
        assertEquals(8, first.index)
        assertEquals(listOf(8, 12), single.priority)
        val second = single.navigate(1, pending = first)!!.confirm()
        assertTrue(second.priority.isEmpty())
        assertEquals(row(77), second.current)
        assertEquals(0, second.navigate(1)!!.index)
        val cancelled = single.cancelNext(row(77))
        assertEquals(listOf(8), cancelled.priority)
        assertEquals(row(77), cancelled.tracks.last())
    }

    @Test fun priorityInsertionAndDeletionRemapAllRows() {
        val queued = order.enqueue(row(6)).select(row(25)).confirm()
        assertEquals(listOf(7), queued.priority)
        val edited = queued.remove(1)
        assertEquals(row(25), edited.current)
        assertEquals(listOf(6), edited.priority)
        assertEquals(row(6), edited.navigate(1)!!.track)
        assertTrue(edited.remove(6).priority.isEmpty())
    }

    @Test fun batchInsertionKeepsFifoEvenWhenAnAlbumContainsDuplicates() {
        val initial = PlayQueue(tracks + row(3), 1).withMode(PlayMode.SHUFFLE).enqueue(row(9))
        val batch = listOf(row(3), row(8), row(14), row(9), row(14), row(15), row(3))
        val result = initial.enqueueAll(batch)
        assertEquals(batch.fold(initial) { order, song -> order.enqueue(song) }, result)
        assertEquals(listOf(9, 3, 8, 13, 14), result.priority)
        assertSame(result, result.enqueueAll(batch))
        assertSame(result, result.enqueueAll(emptyList()))
        assertEquals(listOf(9), initial.priority)
        assertEquals(initial.current, result.current)
        assertEquals(initial.history, result.history)
    }

    @Test fun emptyQueueProposesTheFirstSelectionWithTheWholeBatchBehindIt() {
        val empty = PlayQueue(mode = PlayMode.SHUFFLE)
        val songs = List(1024, ::row)
        val proposal = empty.initialBatch(songs + songs.first())!!
        assertNull(empty.current)
        assertTrue(empty.tracks.isEmpty())
        assertEquals(row(0), proposal.track)
        assertEquals(row(1), proposal.base.navigate(1, pending = proposal)!!.track)
        val result = proposal.confirm()
        assertEquals(songs, result.tracks)
        assertEquals((1..1023).toList(), result.priority)
        assertEquals((1..1023).toSet(), result.remaining)
        assertEquals(listOf(0), result.history)
        assertEquals(result, QueueSnapshot.decode(QueueSnapshot(result).encode()).order)
        assertNull(result.initialBatch(songs))
        assertNull(empty.initialBatch(emptyList()))
    }

    @Test fun largePriorityBatchDoesNotSpendAPendingSelectionOrChangeTheOriginalOrder() {
        val initial = PlayQueue(List(1024, ::row), 78).enqueue(row(18))
        val batch = List(1024) { row(it + 512) }
        val pending = initial.navigate(1)!!
        val result = pending.copy(base = pending.base.enqueueAll(batch)).confirm()
        assertEquals((512..1535).toList(), result.priority)
        assertEquals(List(1536, ::row), result.tracks)
        assertEquals(18, result.index)
        assertEquals(78, initial.index)
        assertEquals(listOf(18), initial.priority)
    }

    @Test fun repeatedNavigationDoesNotCommitIntermediateSongs() {
        val a = order.navigate(1)!!
        val b = order.navigate(1, pending = a)!!
        val c = order.navigate(1, pending = b)!!
        assertEquals(2, order.index)
        assertEquals(row(5), c.confirm().current)
        assertEquals(row(4), order.navigate(-1, pending = c)!!.track)
    }

    @Test fun shuffleCoversEveryOccurrenceBeforeDrawingTheNextRound() {
        val songs = tracks + tracks.first()
        var queue = PlayQueue(songs, 0).withMode(PlayMode.SHUFFLE)
        val random = Random(9021)
        repeat(4) {
            val first = queue.current
            val played = mutableSetOf(queue.index)
            repeat(songs.size - 1) {
                val choice = queue.navigate(1, random = random)!!
                assertTrue(choice.index in queue.remaining)
                assertTrue(played.add(choice.index))
                queue = choice.confirm()
            }
            assertEquals(songs.indices.toSet(), played)
            assertTrue(queue.remaining.isEmpty())
            val next = queue.navigate(1, random = random)!!
            assertNotEquals(queue.current?.id, next.track.id)
            assertNotNull(first)
            queue = next.confirm()
        }
    }

    @Test fun historyDoesNotConsumeAnExtraTurnAndEditsPreserveHeardRows() {
        val initial = order.withMode(PlayMode.SHUFFLE)
        val one = initial.navigate(1, random = Random(13))!!.confirm()
        val two = one.navigate(1, random = Random(15))!!.confirm()
        val back = two.navigate(-1)!!.confirm()
        assertEquals(two.remaining, back.remaining)
        assertEquals(one.current, back.current)
        assertEquals(two, back.navigate(1)!!.confirm())
        val edited = two.remove(one.index).enqueue(row(59))
        assertEquals(two.current, edited.current)
        assertFalse(edited.history.any { it in edited.remaining })
        assertEquals(2, edited.history.size)
        assertEquals(row(59), edited.navigate(1)!!.track)
    }

    @Test fun snapshotRoundTripValidatesShuffleIndexesAndKeepsLargeQueues() {
        val many = PlayQueue(List(1024, ::row), 511).withMode(PlayMode.SHUFFLE).enqueue(row(99))
        val snapshot = QueueSnapshot(many, 3210L)
        val json = snapshot.encode()
        assertEquals(snapshot, QueueSnapshot.decode(json))
        assertTrue(runCatching { QueueSnapshot.decode(JSONObject(json).put("index", 4000).toString()) }.isFailure)
        assertTrue(runCatching { QueueSnapshot.decode(JSONObject(json).put("cursor", 35).toString()) }.isFailure)
        assertTrue(runCatching { QueueSnapshot.decode(json.take(100)) }.isFailure)
        assertTrue(runCatching { QueueSnapshot.decode(JSONObject(json).put("version", 200).toString()) }.isFailure)
    }

    @Test fun snapshotRejectsShortLivedUrlsAndPreservesLocalGrants() {
        val local = row(1).copy(uri = "content://local/audio/1", hash = null)
        val snapshot = QueueSnapshot(PlayQueue(listOf(local), 0), 450L)
        assertEquals(snapshot, QueueSnapshot.decode(snapshot.encode()))
        val remote = local.copy(uri = "https://example.invalid/test")
        assertTrue(runCatching { QueueSnapshot(PlayQueue(listOf(remote), 0)).encode() }.isFailure)
        val privateCover = row(3).copy(artwork = "https://example.invalid/image?secret=example")
        assertFalse(QueueSnapshot(PlayQueue(listOf(privateCover), 0)).encode().contains("secret"))
    }

    @Test fun queueRestoresOnlyDurableArtworkEvenInLegacySnapshots() {
        val publicUrl = "https://img.kgimg.com/album/sample.webp"
        val source = row(1).copy(artwork = publicUrl)
        val encoded = QueueSnapshot(PlayQueue(listOf(source), 0)).encode()
        assertEquals(publicUrl, QueueSnapshot.decode(encoded).order.current?.artwork)
        for (invalid in listOf("https://guest@img.kgimg.com/a.jpg", "$publicUrl?key=one", "https://other.invalid/a.jpg")) {
            val changed = source.copy(artwork = invalid)
            assertFalse(QueueSnapshot(PlayQueue(listOf(changed), 0)).encode().contains(invalid))
            val legacy = JSONObject(encoded)
            legacy.getJSONArray("tracks").getJSONObject(0).put("artwork", invalid)
            assertEquals("", QueueSnapshot.decode(legacy.toString()).order.current?.artwork)
        }
    }

    @Test fun listeningExcludesPausesJumpsAndRepeatedSections() {
        val heard = Listening()
        heard.sample(0, 0, true)
        heard.sample(500, 500, true)
        heard.sample(600, 8_000, true)
        heard.sample(1000, 8_000, false)
        heard.sample(1300, 8_000, true)
        heard.sample(1800, 8_500, true)
        assertEquals(1000L, heard.elapsedMs)
        assertEquals(0.0, heard.signal(10_000, auto = true), 0.0)
        assertEquals(-1.0, heard.signal(10_000, auto = false), 0.0)
        repeat(20) {
            heard.resetAnchor()
            heard.sample(2000, 0, true)
            heard.sample(2500, 500, true)
        }
        assertEquals(-0.65, heard.signal(10_000, auto = false), 0.0)
        heard.resetAnchor()
        for (time in 0L..10_000 step 200) heard.sample(time, time, true)
        assertEquals(0.8, heard.signal(10_000, auto = true), 0.0)
    }

    @Test fun randomVotesAreBoundedAndExpireWhenStale() {
        var time = 0L
        val votes = ShuffleVotes { time }
        val pair = tracks.take(2)
        val pool = listOf(0, 1)
        repeat(20) { votes.record(pair[0], -1.0) }
        fun hits(): Int {
            val random = Random(101)
            return (1..2000).count { votes.draw(pool, pair, null, random) == 0 }
        }
        assertTrue(hits() in 200..820)
        time = 14_400_001
        assertTrue(hits() in 900..1100)
    }

    @Test fun listeningHistoryIsClaimedOnceEvenAfterPauseAndResume() {
        val heard = Listening()
        for (time in 0L..29_000 step 1000) heard.sample(time, time, true)
        assertFalse(heard.claim(120_000L))
        heard.sample(30_000, 30_000, true)
        assertTrue(heard.claim(120_000L))
        assertFalse(heard.claim(120_000L))
        val restored = Listening(heard.elapsedMs, heard.reported)
        assertFalse(restored.claim(120_000L))
        assertFalse(Listening(4999).claim(10_000))
        assertTrue(Listening(5000).claim(10_000))
        assertFalse(Listening(15_000).claim(0))
    }

    @Test fun staleProgressDoesNotOverwriteAnotherQueueOrCorruptPlaybackHistory() {
        val baseline = QueueSnapshot(order, 500)
        val valid = baseline.copy(positionMs = 10_000, listenedMs = 9000, reported = true)
        val json = baseline.encode("next")
        assertEquals(valid, QueueSnapshot.decode(json, valid.encodeProgress("next")))
        assertEquals(baseline, QueueSnapshot.decode(json, valid.encodeProgress("old")))
        assertEquals(baseline, QueueSnapshot.decode(json, "not-json"))
        assertEquals(baseline, QueueSnapshot.decode(json, valid.copy(positionMs = -1).encodeProgress("next")))
    }

    @Test fun removingCurrentIsProvisionalUntilTheReplacementCanPlay() {
        for (mode in PlayMode.entries) {
            val original = order.withMode(mode)
            val snapshot = QueueSnapshot(original, 4_000)
            val attempt = original.replacement(ShuffleVotes())!!
            // On failure no confirmation occurs, so neither the queue nor the playback clock changes.
            assertEquals(snapshot, QueueSnapshot.decode(snapshot.encode()))
            assertEquals(row(2), original.current)
            val accepted = attempt.confirm()
            assertEquals(attempt.track, accepted.current)
            assertFalse(original.current in accepted.tracks)
            assertEquals(accepted, QueueSnapshot.decode(QueueSnapshot(accepted).encode()).order)
        }
        assertNull(PlayQueue(listOf(row(1)), 0).replacement(ShuffleVotes()))
    }

    @Test fun interruptedShuffleResumesRemainingRowsAndBackForwardCursor() {
        val random = Random(271)
        var live = order.withMode(PlayMode.SHUFFLE)
        repeat(6) { live = live.navigate(1, random = random)!!.confirm() }
        val back = live.navigate(-1)!!.confirm()
        val recovered = QueueSnapshot.decode(QueueSnapshot(back, 600).encode()).order
        assertEquals(live, recovered.navigate(1)!!.confirm())
        val left = live.remaining.toMutableSet()
        var next = recovered.navigate(1)!!.confirm()
        while (left.isNotEmpty()) {
            next = next.navigate(1, random = random)!!.confirm()
            assertTrue(left.remove(next.index))
        }
        assertTrue(next.remaining.isEmpty())
    }

    @Test fun scopedVoteSnapshotsAreCompactAndNeverCarryNamesOrUris() {
        var time = 1_000L
        val live = ShuffleVotes { time }
        val privateTrack = Track("local:content://music/item", "仅供测试", "本地歌手", "专辑")
        live.record(privateTrack, 0.8)
        val a = QueueSnapshot(votes = live.snapshot())
        val encoded = a.encode()
        assertFalse(encoded.contains("music/item"))
        assertFalse(encoded.contains("本地歌手"))
        val restored = ShuffleVotes { time }
        restored.restore(QueueSnapshot.decode(encoded).votes)
        assertEquals(a.votes, restored.snapshot())
        restored.restore(QueueSnapshot.decode(QueueSnapshot().encode()).votes)
        assertNull(restored.snapshot())
        repeat(400) { live.record(row(it), -1.0) }
        assertEquals(256, live.snapshot()!!.scores.size)
        time += 14_400_000L
        restored.restore(a.votes)
        assertNull(restored.snapshot())
    }

    @Test fun invalidVotesAreDiscardedIndependentlyOfTheConfirmedQueue() {
        val live = ShuffleVotes { 1_000 }
        live.record(row(1), 1.0)
        val value = QueueSnapshot(order, votes = live.snapshot())
        val invalid = JSONObject(value.encode()).put("preferences", JSONObject().put("at", "bogus"))
        assertEquals(QueueSnapshot(order), QueueSnapshot.decode(invalid.toString()))
        for (bad in listOf(
            VoteSnapshot(1000, listOf(1 to 1.0, 1 to 2.0)),
            VoteSnapshot(1001, listOf(2 to 0.5)),
            VoteSnapshot(999, listOf(1 to Double.NaN))
        )) {
            live.restore(bad)
            assertNull(live.snapshot())
        }
    }

    @Test fun coverageSurvivesRestartWithoutCreditingTheStoppedClock() {
        val listen = Listening()
        for (time in 0L..6_000 step 1000) listen.sample(time, time, true)
        val start = QueueSnapshot(order, 0)
        val update = start.copy(positionMs = 6_000, listenedMs = listen.elapsedMs, covered = listen.coverage())
        val saved = QueueSnapshot.decode(start.encode("a"), update.encodeProgress("a"))
        val recovered = Listening(saved.listenedMs, saved.reported, saved.covered, saved.positionMs)
        for (time in 6_000L..9_000 step 1000) recovered.sample(50_000 + time, time, true)
        assertEquals(9_000L, recovered.elapsedMs)
        assertEquals(0.8, recovered.signal(10_000L, true), 0.0)
        val invalid = saved.copy(covered = listOf(2L..8_000L))
        assertTrue(QueueSnapshot.decode(invalid.encode()).covered.isEmpty())
    }

    @Test fun oldQueueSchemaAndCloudRowsRemainCompatible() {
        val plain = QueueSnapshot(PlayQueue(listOf(row(1)), 0))
        val old = JSONObject(plain.encode())
        old.remove("covered")
        old.remove("reported")
        old.remove("listened")
        val first = old.getJSONArray("tracks").getJSONObject(0)
        first.remove("cloudName")
        first.remove("cloudAudioId")
        assertEquals(plain, QueueSnapshot.decode(old.toString()))
        val song = row(2).copy(cloudAudioId = "00051", cloudName = "样例.wav")
        val cloud = QueueSnapshot(PlayQueue(listOf(song), 0))
        assertEquals(cloud, QueueSnapshot.decode(cloud.encode()))
        assertFalse(cloud.encode().contains("ownerId"))
        assertThrows(NewerQueueVersion::class.java) {
            QueueSnapshot.decode(old.put("version", 2).toString())
        }
    }

    @Test fun regrantUpdatesTheSourceOnlyAfterSuccessfulSelection() {
        val media = "content://media/external/audio/media/9"
        val original = Track("local:$media", "示例", uri = media)
        val renewed = original.copy(uri = "content://com.android.providers.media.documents/document/audio%3A9")
        val before = PlayQueue(listOf(original, row(2)), 0).withMode(PlayMode.SHUFFLE)
        val request = before.select(renewed)
        assertEquals(original, before.current)
        val after = request.confirm()
        assertEquals(renewed, after.current)
        assertEquals(before.remaining, after.remaining)
        assertEquals(after, QueueSnapshot.decode(QueueSnapshot(after).encode()).order)
        val invalid = PlayQueue(listOf(original.copy(id = "https://example.invalid/source")), 0)
        assertThrows(IllegalArgumentException::class.java) { QueueSnapshot(invalid).encode() }
        val bad = JSONObject(QueueSnapshot(after).encode())
        bad.getJSONArray("tracks").getJSONObject(0).put("id", invalid.current!!.id)
        assertThrows(IllegalArgumentException::class.java) { QueueSnapshot.decode(bad.toString()) }
    }
}

package cn.flc.bk.player

import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalOnlyPlaybackTest {
    private val hash = "ab".repeat(16)
    private val song = Track("kg:$hash:8:9:entry:10", "甲", hash = hash, audioId = "8", albumId = "9", fileId = "10")
    private val other = song.copy(id = "kg:$hash:22:9", title = "乙", audioId = "22", fileId = "")
    private val file = Track("local:content://media/external/audio/media/1", "文件名",
        uri = "content://media/external/audio/media/2")
    private val initial = PlayQueue(listOf(other), 0)
    private val attempt = initial.select(song, localOnly = true)
    private val confirmed = attempt.confirm()

    /** Even a healthy network must not turn a miss or a failed retry into a grant. */
    private suspend fun local(track: Track = song, lookup: suspend (Track) -> Track?) =
        catalogueSource(track, "320", checkLocal = false, lookup = lookup,
            allowNetwork = { error("Unexpected network budget check") },
            resolve = { _, _ -> error("Unexpected catalogue grant") }, localOnly = true)

    @Test fun aStrictTapAndItsRetryAlwaysCheckTheIndexAndNeverFallback() = runBlocking {
        val matches = LocalMatches()
        matches.reject(song)
        assertFalse(matches.canTry(song))
        var attempts = 0
        for (missing in listOf(null, file.copy(uri = null), file.copy(uri = "content://example.invalid/item"),
            file.copy(uri = "content://media/external/images/media/2"), song)) {
            assertNull(local { attempts++; missing })
        }
        assertEquals(5, attempts)
        val result = checkNotNull(local { assertSame(song, it); file })
        assertTrue(result.localMatch)
        assertEquals(file.uri, result.url)
        assertFalse(result.toString().contains("content://"))
        assertNull(local(file) { error("A local document is not an indexed catalogue selection") })
        assertNull(local(song.copy(id = "cloud:fixture:8")) { error("Cloud documents cannot use this route") })
        // This ordinary request remains independent, even with the same file hash.
        val grant = PlaybackSource("https://example.invalid")
        assertSame(grant, catalogueSource(other, "320", true, { null }, { true }, { _, _ -> grant }))
    }

    @Test fun cancellationAndPermissionLossCannotReachAnOnlineResolver() = runBlocking {
        for (result in listOf(null, file)) {
            val job = launch {
                local { cancel(); result }
                fail("A retired lookup prepared a decoder")
            }
            job.join()
            assertTrue(job.isCancelled)
        }
        val denied = runCatching { local { throw SecurityException() } }
        assertTrue(denied.exceptionOrNull() is SecurityException)
    }

    @Test fun decodeFailureRetryAndQualityChangesCannotEscapeTheLocalRequest() {
        val strict = PlaybackService.Request(attempt)
        val regular = PlaybackService.Request(initial.select(song))
        val standby = regular.copy(automatic = true)
        assertTrue(regular.acceptsPreload(standby, sameQuality = true))
        assertFalse(regular.acceptsPreload(standby, sameQuality = false))
        assertTrue(regular.canRetryOnline(matched = true))
        assertTrue(regular.allowsQuality)
        val resumed = PlaybackService.Request(confirmed.at(confirmed.index)!!, resume = true)
        for (request in listOf(strict, strict.copy(navigation = null), resumed)) {
            assertTrue(request.localOnly)
            assertFalse(request.allowsQuality)
            assertFalse(request.acceptsPreload(standby, sameQuality = true))
            assertFalse(request.canRetryOnline(matched = true))
            assertFalse(request.canRetryOnline(matched = false))
        }
        assertEquals(listOf(other), initial.tracks)
        assertFalse(initial.localOnly)
        assertEquals(listOf(other, song), confirmed.tracks)
        assertSame(song, confirmed.current)
        assertNull(confirmed.current?.uri)
    }

    @Test fun onlyTheConfirmedOccurrenceRetainsTheRuleThroughTransportAndEdits() {
        val single = confirmed.withMode(PlayMode.SINGLE)
        assertTrue(single.localOnly)
        assertTrue(single.navigate(1, auto = true)!!.confirm().localOnly)
        assertTrue(single.replayRequest(automatic = true)!!.choice.confirm().localOnly)
        val shifted = single.remove(0)
        assertSame(song, shifted.current)
        assertTrue(shifted.navigate(-1)!!.confirm().localOnly)
        assertTrue(shifted.navigate(1)!!.confirm().localOnly)
        assertFalse(confirmed.replacement(ShuffleVotes())!!.confirm().localOnly)
        assertFalse(confirmed.navigate(1, auto = true)!!.confirm().localOnly)
        assertFalse(confirmed.select(song).confirm().localOnly) // Explicit ordinary library playback.
        assertTrue(confirmed.at(1)!!.confirm().localOnly) // Resume from the queue.
        val duplicate = confirmed.copy(tracks = confirmed.tracks + song.copy())
        val sibling = duplicate.at(2)!!.confirm()
        assertEquals(song, sibling.current)
        assertFalse(sibling.localOnly)
        assertFalse(sibling.at(1)!!.confirm().localOnly)
        val edited = attempt.afterEdit(attempt.base.enqueue(other))
        assertTrue(edited.localOnly)
        assertTrue(edited.confirm().cancelNext(other).localOnly)
    }

    @Test fun transportCannotReopenTheSamePendingRowAsAnOrdinaryRequest() {
        for (base in listOf(PlayQueue(), PlayQueue(listOf(song), 0))) {
            val choice = base.select(song, localOnly = true)
            val request = PlaybackService.Request(choice)
            for (direction in listOf(-1, 1)) {
                val wrapped = choice.base.navigate(direction, pending = choice)!!
                assertTrue(request.alreadyChecking(wrapped))
                assertFalse(request.copy(choice = choice.copy(localOnly = false)).alreadyChecking(wrapped))
                assertFalse(request.alreadyChecking(wrapped.copy(base = wrapped.base.copy())))
            }
        }
        val elsewhere = attempt.base.navigate(1, pending = attempt)!!
        assertFalse(PlaybackService.Request(attempt).alreadyChecking(elsewhere))
    }

    @Test fun fullAndQueueOnlyRestoreReverifyWithoutPersistingAFileOrARetry() {
        val saved = QueueSnapshot(confirmed, positionMs = 8_000)
        val text = saved.encode("version")
        assertFalse(text.contains(file.title) || text.contains("content://"))
        val progress = JSONObject(saved.encodeProgress("version")).put("localOnly", false).toString()
        val restored = QueueSnapshot.decode(text, progress)
        for (mode in listOf(QueueRestore.FULL, QueueRestore.QUEUE)) {
            val visible = QueueRecovery(mode).open(restored)
            val paused = visible.asPaused()
            assertTrue(paused.localOnly)
            assertFalse(paused.localMatch || paused.pendingLocalOnly || paused.playing || paused.playWhenReady)
            assertNull(paused.pending)
            assertNull(paused.failed)
            assertEquals(if (mode == QueueRestore.FULL) 8_000L else 0L, paused.positionMs)
            assertTrue(visible.order.at(paused.currentIndex)!!.localOnly)
        }
        assertFalse(QueueRecovery(QueueRestore.NONE).open(restored).asPaused().localOnly)
        val old = JSONObject(text).apply { remove("localOnly") }.toString()
        assertFalse(QueueSnapshot.decode(old).order.localOnly)
        val claim = saved.copy(reported = true, syncReported = true, listenedMs = 30_000, syncElapsedMs = 30_000)
        assertFalse(claim.canSync(song))
        assertTrue(claim.copy(order = confirmed.copy(localOnly = false)).canSync(song))
    }

    @Test fun aPolicyChangeOnTheSameQueueOnlyRowRetiresThePreviousCheckpoint() {
        for (locked in listOf(false, true)) {
            val disk = QueueRecovery(QueueRestore.QUEUE)
            val hidden = QueueSnapshot(confirmed.copy(localOnly = locked), positionMs = 8_000)
            val visible = disk.open(hidden)
            assertNull(disk.forStorage(visible))
            val next = visible.copy(order = visible.order.copy(localOnly = !locked))
            assertSame(next, disk.forStorage(next))
            assertEquals(!locked, QueueSnapshot.decode(next.encode()).order.localOnly)
        }
    }
}

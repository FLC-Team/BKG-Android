package cn.flc.bk.player

import androidx.media3.common.PlaybackException
import cn.flc.bk.toPlaybackSource
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.Playback as ApiPlayback

/** Exercise the same proposal path as playback without decoding or requesting any media. */
class NavigationAttemptsTest {
    private fun song(i: Int) = Track("kg::$i:", "示例 $i", audioId = i.toString())
    private val votes = ShuffleVotes()

    private fun NavigationAttempts.skip(failed: Choice, auto: Boolean = true) =
        next(failed, votes, trackFailure = true, wantsPlay = true, interrupted = false, automatic = auto)

    @Test fun onlyExplicitPerTrackDenialsPermitNavigation() {
        val restricted = ApiPlayback(url = "", quality = "", access = "restricted")
        val preview = restricted.copy(access = "preview", quality = "128")
        val full = ApiPlayback(url = "https://audio.example.test/item", quality = "320", access = "full")
        assertThrows(RestrictedTrackSource::class.java) { restricted.toPlaybackSource(cloud = false) }
        for (cloud in listOf(true, false)) {
            assertThrows(PreviewOnlySource::class.java) { preview.toPlaybackSource(cloud) }
            val playable = full.toPlaybackSource(cloud)
            assertEquals(full.url, playable.url)
            assertEquals(full.quality, playable.quality)
            val invalid = listOf(restricted.copy(access = "denied"), restricted.copy(url = full.url),
                restricted.copy(quality = "320"), preview.copy(url = full.url), full.copy(url = ""))
            for (grant in if (cloud) invalid + restricted else invalid) {
                val failure = assertThrows(IllegalStateException::class.java) { grant.toPlaybackSource(cloud) }
                assertFalse(failure is TrackRestriction)
                assertFalse(grantInterrupted(failure))
            }
        }
    }

    @Test fun budgetIncludesFirstAttemptAndIsIndependentOfTheNextCommand() {
        val queue = PlayQueue((0..8).map(::song), 0)
        val chain = NavigationAttempts()
        val first = queue.navigate(1, auto = true)!!
        var row = first
        for (i in 1..4) {
            assertEquals(i, row.index)
            row = chain.skip(row)!!
        }
        assertEquals(5, row.index)
        assertNull(chain.skip(row))
        assertEquals(0, queue.index)
        assertEquals(2, NavigationAttempts().skip(first)!!.index)
    }

    @Test fun sameSourceIsTriedOnceButCloudAccountsAndLocalFilesRemainSeparate() {
        val hash = "a".repeat(32)
        val catalog = song(1).copy(hash = hash)
        val sibling = song(2).copy(hash = hash.uppercase())
        val cloud = catalog.copy(id = "cloud:owner:1:$hash:1")
        val local = catalog.copy(id = "local:1", uri = "content://media/audio/1")
        assertEquals(song(1).navigationKey, song(1).copy(id = "kg::1::entry:111").navigationKey)
        assertNotEquals(cloud.navigationKey, cloud.copy(id = "cloud:other:1:$hash:1").navigationKey)
        assertEquals(local.navigationKey, local.copy(uri = "content://media/audio/2").navigationKey)
        val queue = PlayQueue(listOf(song(0), catalog, sibling, cloud, local), 0)
        val chain = NavigationAttempts()
        val afterCatalogue = chain.skip(queue.navigate(1)!!)!!
        assertEquals(cloud, afterCatalogue.track)
        val afterCloud = chain.skip(afterCatalogue)!!
        assertEquals(local, afterCloud.track)
        assertNull(chain.skip(afterCloud))
    }

    @Test fun priorityRowsStaySpeculativeAndKeepFifoAfterFailedSiblings() {
        val items = listOf(song(0), song(1), song(2), song(1).copy(id = "kg::1::entry:4"), song(4))
        val queue = PlayQueue(items, 0, priority = listOf(1, 3, 4, 2)).withMode(PlayMode.SHUFFLE)
        val candidate = NavigationAttempts().skip(queue.navigate(1)!!)!!
        assertEquals(4, candidate.index)
        assertEquals(listOf(1, 3, 4, 2), queue.priority)
        assertEquals(setOf(1, 2, 3, 4), queue.remaining)
        assertNull(votes.snapshot())
        val confirmed = candidate.confirm()
        assertEquals(listOf(2), confirmed.priority)
        assertEquals(listOf(0, 4), confirmed.history)
        assertEquals(setOf(1, 2, 3), confirmed.remaining)
    }

    @Test fun shuffleHistoryWalksPastBadOccurrencesInBothDirectionsWithoutTakingAnotherTurn() {
        val tracks = listOf(song(0), song(1), song(1).copy(id = "kg::1::entry:7"), song(3), song(4))
        val queue = PlayQueue(tracks, 0, PlayMode.SHUFFLE, remaining = setOf(4),
            history = listOf(0, 1, 2, 3), cursor = 0)
        val ahead = NavigationAttempts().skip(queue.navigate(1)!!)!!.confirm()
        assertEquals(3, ahead.cursor)
        assertEquals(3, ahead.index)
        assertEquals(queue.history, ahead.history)
        assertEquals(queue.remaining, ahead.remaining)
        val back = NavigationAttempts().skip(ahead.navigate(-1)!!, auto = false)!!.confirm()
        assertEquals(queue, back)
    }

    @Test fun rejectedLastShuffleRowCanProposeANewRoundButCannotOpenIt() {
        val queue = PlayQueue((0..2).map(::song), 0, PlayMode.SHUFFLE, remaining = setOf(1),
            history = listOf(2, 0), cursor = 1)
        val chain = NavigationAttempts()
        val next = chain.skip(queue.navigate(1)!!)!!
        assertEquals(2, next.index)
        assertTrue(next.newRound)
        assertEquals(setOf(1), queue.remaining)
        assertNull(chain.skip(next))
        assertEquals(listOf(2, 0), queue.history)
        assertEquals(setOf(0, 1), next.confirm().remaining)
    }

    @Test fun reverseNavigationKeepsDirectionAndSkipsTheSameFailedRecording() {
        val queue = PlayQueue(listOf(song(0), song(1), song(2), song(2)), 0)
        val next = NavigationAttempts().skip(queue.navigate(-1)!!, auto = false)!!
        assertEquals(-1, next.direction)
        assertEquals(1, next.index)
    }

    @Test fun deletingAnotherRowKeepsTheBufferedOccurrenceAndTheFiveSourceLimit() {
        val queue = PlayQueue((0..8).map(::song), 1)
        val chain = NavigationAttempts()
        var candidate = queue.navigate(1, auto = true)!!
        repeat(3) { candidate = chain.skip(candidate)!! }
        assertEquals(song(5), candidate.track)
        val updated = queue.remove(0)
        val shifted = candidate.afterRemoval(queue, 0, updated)!!
        assertSame(candidate.track, shifted.track)
        assertSame(updated, shifted.base)
        assertEquals(4, shifted.index)
        val fifth = chain.skip(shifted)!!
        assertEquals(song(6), fifth.track)
        assertNull(chain.skip(fifth))
        assertNull(shifted.afterRemoval(updated, shifted.index, updated.remove(shifted.index)))
    }

    @Test fun deletingAPriorityOrHistoryEntryRebasesOnlyTheAffectedOccurrence() {
        val tracks = listOf(song(0), song(1), song(1), song(3), song(4))
        val queue = PlayQueue(tracks, 0, PlayMode.SHUFFLE, priority = listOf(1, 2, 4),
            remaining = setOf(4), history = listOf(1, 0, 1, 3, 2), cursor = 1)
        val priority = queue.navigate(1, pending = queue.navigate(1)!!)!!
        val shifted = priority.afterRemoval(queue, 1, queue.remove(1))!!
        assertSame(tracks[2], shifted.track)
        assertEquals(1, shifted.priorityCount)
        assertTrue(shifted.skipped.isEmpty())
        assertEquals(listOf(3), shifted.confirm().priority)
        val history = queue.copy(priority = emptyList())
        val pending = history.navigate(1, pending = history.navigate(1)!!)!!
        val result = pending.afterRemoval(history, 1, history.remove(1))!!.confirm()
        assertEquals(song(3), result.current)
        assertEquals(listOf(0, 2, 1), result.history)
        assertEquals(1, result.cursor)
        assertEquals(setOf(3), result.remaining)
    }

    @Test fun anIndependentPlaylistDoesNotInheritOldRowNumbersEvenForTheSameSongs() {
        val queue = PlayQueue((0..3).map(::song), 0)
        val pending = PlayQueue(queue.tracks.toList()).at(2)!!
        assertSame(pending, pending.afterRemoval(queue, 2, queue.remove(2)))
        val following = pending.base.navigate(1, pending = pending)!!
        assertSame(following, following.afterRemoval(queue, 3, queue.remove(3)))
        // A transactional replacement also starts without a cursor, but belongs to the old list.
        val replacement = queue.replacement(votes)!!
        val committed = replacement.afterRemoval(queue, 2, queue.remove(2))!!.confirm()
        assertEquals(listOf(song(1), song(3)), committed.tracks)
        assertEquals(song(1), committed.current)
        assertFalse(committed.removingCurrent)
    }

    @Test fun insertionAndRemovalOfCurrentKeepDuplicateOrdinalsWhenOtherRowsAreDeleted() {
        val rows = listOf(song(0), song(1), song(1), song(2), song(1))
        val queue = PlayQueue(rows, 1)
        val added = queue.select(song(9))
        val inserted = added.afterRemoval(queue, 2, queue.remove(2))!!.confirm()
        assertEquals(listOf(song(0), song(1), song(9), song(2), song(1)), inserted.tracks)
        assertSame(rows[4], inserted.tracks.last())
        val replacing = queue.replacement(votes)!!
        assertSame(rows[2], replacing.track)
        assertNull(replacing.afterRemoval(queue, 2, queue.remove(2)))
        val committed = replacing.afterRemoval(queue, 4, queue.remove(4))!!.confirm()
        assertSame(rows[2], committed.current)
        assertEquals(listOf(song(0), song(1), song(2)), committed.tracks)
    }

    @Test fun selectionPauseInterruptionSingleRepeatAndGeneralErrorsEndTheSearch() {
        val queue = PlayQueue((0..3).map(::song), 0)
        val first = queue.navigate(1)!!
        val attempts = NavigationAttempts()
        assertNull(attempts.skip(queue.at(1)!!))
        assertNull(attempts.next(first, votes, false, true, false, true))
        assertNull(attempts.next(first, votes, true, false, false, true))
        assertNull(attempts.next(first, votes, true, true, true, true))
        val single = queue.withMode(PlayMode.SINGLE)
        assertNull(attempts.skip(single.navigate(1, auto = true)!!))
        assertEquals(2, attempts.skip(single.navigate(1)!!, auto = false)!!.index)
    }

    @Test fun onlySpecificFormatAndLocalFileErrorsPermitAnotherAttempt() {
        val local = Track("local:1", "文件", uri = "content://media/audio/1")
        val remote = song(0)
        assertTrue(trackPlaybackFailure(remote, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
        assertTrue(trackPlaybackFailure(local, PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED))
        assertTrue(trackPlaybackFailure(local, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        assertFalse(trackPlaybackFailure(remote, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        assertFalse(trackPlaybackFailure(local.copy(uri = "content://external/item"),
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        for (error in listOf(PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, PlaybackException.ERROR_CODE_TIMEOUT,
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)) {
            assertFalse(trackPlaybackFailure(remote, error))
            assertFalse(trackPlaybackFailure(local, error))
        }
    }
}

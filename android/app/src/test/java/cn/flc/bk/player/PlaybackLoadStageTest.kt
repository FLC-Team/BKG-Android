package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class PlaybackLoadStageTest {
    private val a = Track("kg:a", "A", durationMs = 30_000L, audioId = "17")
    private val b = Track("b", "B")
    private val queue = PlayQueue(listOf(a, b, a), index = 0)

    @Test fun interruptedHandoffDoesNotAnnounceAnActiveLookup() {
        val waiting = PlaybackState(queue = queue.tracks, currentIndex = 0, pending = b,
            interrupted = true, playWhenReady = true, loadStage = PlaybackLoadStage.WAITING_FOR_FOCUS)
        assertEquals("等待音频焦点恢复…", waiting.loadingNotice())
        assertEquals("等待音频焦点恢复 · B", waiting.loadingNotice(withTitle = true))
        assertNull(waiting.copy(pending = null, interrupted = false, playWhenReady = false).loadingNotice())
    }

    @Test fun lateLookupsAfterABAAndSameRecordingReselectionCannotStartPreparation() {
        val first = CandidateLoad(a, preview = false)
        val other = CandidateLoad(b, preview = false)
        val latest = CandidateLoad(a, preview = false)
        assertFalse(first.sourceReady(other))
        assertFalse(other.sourceReady(latest))
        assertFalse(first.sourceReady(latest))
        assertSame(a, latest.pending)
        assertEquals(PlaybackLoadStage.RESOLVING, latest.loadStage)
        assertTrue(latest.sourceReady(latest))
        assertFalse(latest.sourceReady(latest))
        assertEquals(PlaybackLoadStage.BUFFERING, latest.loadStage)
    }

    @Test fun preloadRemainsInvisibleThroughResolutionAndPromotesTheChosenOccurrence() {
        val playingB = queue.copy(index = 1)
        val preload = CandidateLoad(playingB.at(2)!!, preview = true)
        assertNull(preload.pending)
        assertNull(preload.loadStage)
        assertTrue(preload.sourceReady(preload))
        assertNull(preload.pending)
        assertNull(preload.loadStage)
        // Explicitly picking a different occurrence may reuse the prepared bytes.
        val selected = playingB.at(0)!!
        preload.promote(selected)
        assertSame(selected, preload.pending)
        assertEquals(PlaybackLoadStage.BUFFERING, preload.loadStage)
        preload.request = selected.afterEdit(playingB.withMode(PlayMode.SINGLE))
        assertEquals(PlayMode.SINGLE, preload.pending?.base?.mode)
        assertEquals(PlaybackLoadStage.BUFFERING, preload.loadStage)
    }

    @Test fun earlyPromotionAndTimelineBoundaryExposeOnlyTheirActualPhase() {
        val early = CandidateLoad(b, preview = true)
        early.promote(b)
        assertSame(b, early.pending)
        assertEquals(PlaybackLoadStage.RESOLVING, early.loadStage)
        assertTrue(early.sourceReady(early))
        assertEquals(PlaybackLoadStage.BUFFERING, early.loadStage)

        val joined = CandidateLoad(b, preview = true)
        assertTrue(joined.sourceReady(joined))
        assertNull(joined.loadStage)
        joined.promote()
        assertSame(b, joined.pending)
        assertEquals(PlaybackLoadStage.BUFFERING, joined.loadStage)
    }

    @Test fun cancelledLookupAndFailedDecoderCannotAffectSilentRestoreOrRetry() {
        val cancelled = CandidateLoad(b, preview = false)
        assertFalse(cancelled.sourceReady(null))
        val attempt = CandidateLoad(b, preview = false)
        assertTrue(attempt.sourceReady(attempt))
        val snapshot = QueueSnapshot(queue, positionMs = 5_000L)
        val full = snapshot.encode("turn")
        val progress = snapshot.encodeProgress("turn")
        assertFalse(full.contains("loadStage") || progress.contains("loadStage"))
        val restored = QueueSnapshot.decode(full, progress).asPaused().copy(failed = b, error = "模拟失败")
        assertEquals(a, restored.current)
        assertFalse(restored.playWhenReady)
        assertEquals(5_000L, restored.positionMs)
        assertNull(restored.pending)
        assertNull(restored.loadStage)
        val retry = CandidateLoad(restored.failed!!, preview = false)
        assertFalse(cancelled.sourceReady(retry))
        assertEquals(PlaybackLoadStage.RESOLVING, retry.loadStage)
        assertNull(PlaybackState().loadStage)
    }

    @Test fun switchingQualityKeepsTheResumeRequestAndResolvesAgainForEachChoice() {
        assertTrue(a.supportsQuality)
        val request = PlaybackService.Request(queue.at(0)!!, resume = true, onlineOnly = true)
        val change = CandidateLoad(request, preview = false)
        assertEquals(PlaybackLoadStage.RESOLVING, change.loadStage)
        assertTrue(change.sourceReady(change))
        assertSame(request, change.pending)
        assertTrue(change.pending!!.resume && change.pending!!.onlineOnly)
        assertSame(queue.current, change.pending!!.choice.track)
        val replacement = CandidateLoad(request, preview = false)
        assertEquals(PlaybackLoadStage.RESOLVING, replacement.loadStage)
        assertEquals(PlaybackLoadStage.BUFFERING, change.loadStage)
    }
}

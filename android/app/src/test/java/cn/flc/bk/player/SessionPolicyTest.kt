package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class SessionPolicyTest {
    private val oldUri = "content://test.documents/document/1"
    private val newUri = "content://test.documents/document/2"
    private val song = Track("local:$oldUri", "Test 1", "Synthetic", uri = oldUri, durationMs = 90_000)
    private val next = Track("local:content://test.documents/document/3", "Test 2", uri = "content://test.documents/document/3")

    @Test fun exitBeforeCreationAndOldNotificationCannotStartARestoredQueue() {
        val lifetime = SessionLifetime()
        assertFalse(lifetime.open(waitingForCommand = false))
        assertFalse(lifetime.canFallback(targetedButton = false))
        assertFalse(lifetime.close())
        assertTrue(lifetime.open(waitingForCommand = true))
        assertTrue(lifetime.canFallback(targetedButton = false))
        assertFalse(lifetime.canFallback(targetedButton = true))
        assertFalse(lifetime.open(waitingForCommand = true))
    }

    @Test fun teardownIsIdempotentAndNewSessionRejectsAnOldPlayerEvenWhenBound() {
        val lifetime = SessionLifetime()
        val old = Any()
        val replacement = Any()
        lifetime.open(true)
        assertTrue(lifetime.accepts(old, old))
        assertFalse(lifetime.accepts(old, replacement))
        assertTrue(lifetime.close())
        assertFalse(lifetime.accepts(old, old))
        assertFalse(lifetime.close())
        assertTrue(lifetime.open(true))
        assertFalse(lifetime.accepts(old, replacement))
        assertTrue(lifetime.accepts(replacement, replacement))
    }

    @Test fun onlyTheLatestFocusLeaseCanResumeOrInterrupt() {
        data class Listener(val type: Int)
        val lease = AudioLease<Listener>()
        val old = Listener(1)
        val current = Listener(1)
        assertTrue(lease.acquire { old })
        assertTrue(lease.acquire { error("a second deck cannot request its own focus") })
        assertTrue(lease.owns(old))
        assertSame(old, lease.release())
        assertNull(lease.release())
        assertFalse(lease.acquire { null })
        assertFalse(lease.owns(old))
        assertTrue(lease.acquire { current })
        assertFalse(lease.owns(old))
        assertTrue(lease.owns(current))
    }

    @Test fun aCallCanResumeOnceOnlyIfTheUserDidNotPause() {
        val intent = PlaybackIntent()
        intent.request(true)
        assertTrue(intent.interrupt())
        assertTrue(intent.interrupted)
        assertTrue(intent.regain())
        assertFalse(intent.regain())
        intent.interrupt()
        intent.request(false)
        assertFalse(intent.regain())
        assertFalse(intent.requested)
        assertFalse(intent.interrupted)
    }

    @Test fun interruptionDuringAPauseFadeMustReleaseFocus() {
        val intent = PlaybackIntent()
        intent.request(true)
        intent.request(false)
        assertFalse(intent.interrupt())
        assertFalse(intent.regain())
        assertFalse(intent.requested)
    }

    @Test fun seekingOutOfAnEndedHandoffRecoversOnlyTheStillRequestedSilentDeck() {
        val intent = PlaybackIntent()
        fun resume() = intent.resumeOnTailSeek(ended = true, hasPending = false, decoderRequested = false)
        assertFalse(resume())
        intent.request(true)
        assertTrue(resume())
        assertFalse(intent.resumeOnTailSeek(ended = false, hasPending = false, decoderRequested = false))
        assertFalse(intent.resumeOnTailSeek(ended = true, hasPending = true, decoderRequested = false))
        assertFalse(intent.resumeOnTailSeek(ended = true, hasPending = false, decoderRequested = true))
        assertTrue(intent.interrupt())
        assertFalse(resume())
        assertTrue(intent.regain())
        assertTrue(resume())
        intent.press(9)
        assertFalse(resume())
        intent.request(false)
        assertFalse(resume())
        intent.request(true)
        assertTrue(intent.interrupt())
        intent.request(false)
        assertFalse(intent.regain())
        assertFalse(resume())
    }

    @Test fun delayedHeadsetTapCannotReverseANewerIntentOrSurviveANewGesture() {
        val intent = PlaybackIntent()
        intent.request(true)
        val pause = checkNotNull(intent.press(1))
        assertTrue(intent.pendingPause)
        assertFalse(pause.play)
        intent.request(false)
        assertFalse(intent.pendingPause)
        assertFalse(intent.consume(pause))
        val play = checkNotNull(intent.press(1))
        assertTrue(play.play)
        intent.request(false) // A second explicit pause matters even though the boolean did not change.
        assertFalse(intent.consume(play))
        val stale = checkNotNull(intent.press(1))
        intent.cancelTap()
        val latest = checkNotNull(intent.press(1))
        assertFalse(intent.consume(stale))
        assertTrue(intent.consume(latest))
        assertFalse(intent.consume(latest))
    }

    @Test fun doubleTapNeedsOneDeviceAndFocusLossRetiresTheOldPress() {
        val intent = PlaybackIntent()
        val old = checkNotNull(intent.press(1))
        val other = checkNotNull(intent.press(2))
        assertFalse(intent.consume(old))
        assertNull(intent.press(2))
        assertFalse(intent.consume(other))
        val pending = checkNotNull(intent.press(1))
        assertFalse(intent.interrupt())
        assertFalse(intent.consume(pending))
    }

    @Test fun staleSeekRejectsRepeatOccurrencesReplaysAndSessionsWithoutRetainingTheQueue() {
        val target = SeekTarget(10L, 1)
        assertTrue(target.matches(10L, 1))
        assertFalse(target.matches(10L, 0)) // A preceding row was removed.
        assertFalse(target.matches(11L, 1)) // Same title and index, new playback.
        assertFalse(target.matches(12L, 2))
        assertFalse(SeekTarget(0L, 1).matches(0L, 1))
        assertFalse(SeekTarget(10L, -1).matches(10L, -1))
    }

    @Test fun unplugOrExitDuringPreparationVetoesLatePlayback() {
        val intent = PlaybackIntent()
        intent.request(true)
        intent.interrupt()
        intent.request(true)
        assertTrue(intent.interrupted)
        intent.request(false)
        assertFalse(intent.interrupted)
        assertFalse(intent.requested)
        assertFalse(intent.regain())
        intent.request(true)
        assertTrue(intent.requested)
    }

    @Test fun exitAndRestoreRetainTheLastConfirmedPositionAndShuffleRoundOnly() {
        val queue = PlayQueue(listOf(song, next), index = 0).withMode(PlayMode.SHUFFLE).enqueue(next)
        val snapshot = QueueSnapshot(queue, positionMs = 42_000, listenedMs = 31_000, reported = true)
        val candidate = queue.navigate(1)!!
        assertEquals(next, candidate.track)
        val paused = snapshot.asPaused()
        assertEquals(song, paused.current)
        assertEquals(42_000L, paused.positionMs)
        assertEquals(PlayMode.SHUFFLE, paused.mode)
        assertEquals(listOf(next), paused.upcoming)
        assertFalse(paused.playing)
        assertFalse(paused.playWhenReady)
        assertFalse(paused.sessionActive)
        assertNull(paused.pending)
        assertEquals(setOf(1), snapshot.order.remaining)
    }

    @Test fun relinkKeepsDuplicatesAndShuffleStateWithoutMutatingTheSavedOrder() {
        val queue = PlayQueue(listOf(song.copy(artwork = oldUri), next, song), index = 2)
            .withMode(PlayMode.SHUFFLE).enqueue(next)
        val updated = queue.withLocalGrant(newUri)
        assertEquals(2, updated.index)
        assertEquals(queue.remaining, updated.remaining)
        assertEquals(queue.history, updated.history)
        assertEquals(queue.priority, updated.priority)
        assertEquals(listOf(newUri, next.uri, newUri), updated.tracks.map { it.uri })
        assertEquals(listOf(oldUri, next.uri, oldUri), queue.tracks.map { it.uri })
        assertEquals("", updated.tracks.first().artwork)
        assertEquals(song.id, updated.current!!.id)
    }

    @Test fun relinkRejectsUnsafeUrisOrUnrelatedRows() {
        val conflicting = song.copy(title = "Different")
        val cloud = song.copy(cloudAudioId = "1")
        val queue = PlayQueue(listOf(song, conflicting, cloud), index = 0)
        for (bad in listOf(null, oldUri, "file:///private", "https://invalid.example/test", "content://",
            "content://provider/document/2?signature=placeholder", "content://other@provider/2")) {
            assertSame(queue, queue.withLocalGrant(bad))
        }
        assertEquals(listOf(newUri, oldUri, oldUri), queue.withLocalGrant(newUri).tracks.map { it.uri })
        val wrong = queue.copy(index = 2)
        assertSame(wrong, wrong.withLocalGrant(newUri))
    }
}

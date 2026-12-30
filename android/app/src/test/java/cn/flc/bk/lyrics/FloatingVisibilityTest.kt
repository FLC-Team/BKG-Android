package cn.flc.bk.lyrics

import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

/** All selections, positions and visibility changes are synthetic. No system overlay permission. */
class FloatingVisibilityTest {
    @Test fun pauseAndAppLyricsCanHideWithoutRevivingIdleTracks() {
        val song = Track("fixture", "模拟曲目")
        val session = PlaybackState(listOf(song), 0, sessionActive = true)
        val options = FloatingOptions(hidePaused = true, hideInside = true)
        assertEquals(song, session.eligibleFloatingTrack(FloatingOptions(), true))
        assertNull(session.eligibleFloatingTrack(options, false))
        assertNull(session.copy(playing = true).eligibleFloatingTrack(options, false))
        val buffering = session.copy(playWhenReady = true)
        assertEquals(song, buffering.eligibleFloatingTrack(options, false))
        assertNull(buffering.eligibleFloatingTrack(options, true))
        assertNull(session.copy(interrupted = true).eligibleFloatingTrack(options, false))
        assertEquals(song, session.copy(interrupted = true).eligibleFloatingTrack(FloatingOptions(), false))
        assertNull(buffering.copy(sessionActive = false).eligibleFloatingTrack(options, false))
        assertNull(session.copy(sessionActive = false).eligibleFloatingTrack(FloatingOptions(), false))
    }

    @Test fun rotatingPanesRetireIndependentlyEvenWhenTheOlderOneIsDisposedTwice() {
        val registry = LyricPanePresence()
        assertFalse(registry.visible.value)
        val old = registry.enter()
        val next = registry.enter()
        old.close()
        old.close()
        assertTrue(registry.visible.value)
        next.close()
        assertFalse(registry.visible.value)
    }

    @Test fun replacementAfterStopKeepsThePaneVisibleAcrossConsecutiveRotations() {
        val registry = LyricPanePresence()
        val expirations = mutableListOf<() -> Unit>()
        registry.handoff(registry.enter()) { expirations.add(it) }
        assertTrue(registry.visible.value)
        val next = registry.enter()
        registry.handoff(next) { expirations.add(it) }
        expirations.first()()
        assertTrue(registry.visible.value)
        val last = registry.enter()
        expirations.last()()
        assertTrue(registry.visible.value)
        last.close()
        assertFalse(registry.visible.value)
    }

    @Test fun abandonedRotationExpiresAndAnOrdinaryExitReleasesImmediately() {
        val registry = LyricPanePresence()
        registry.handoff(registry.enter()) { expire ->
            assertTrue(registry.visible.value)
            expire()
        }
        assertFalse(registry.visible.value)
        registry.handoff(registry.enter()) { registry.enter().close() }
        assertFalse(registry.visible.value)
    }

    @Test fun stylingKeepsTheSameVisibleSourceSelection() {
        val defaults = FloatingOptions()
        val styled = defaults.copy(size = 18, second = "auto", alignment = "end", palette = "mint")
        val song = Track("test", "样本")
        val playing = PlaybackState(listOf(song), 0, playWhenReady = true, sessionActive = true)
        assertSame(song, playing.eligibleFloatingTrack(defaults, false))
        assertSame(song, playing.eligibleFloatingTrack(styled, false))
        assertNull(playing.eligibleFloatingTrack(styled.copy(hideInside = true), true))
    }

    private suspend fun await(condition: () -> Boolean) = withTimeout(5000) {
        while (!condition()) yield()
    }

    private val advancing = PlaybackState(
        positionMs = 100, playing = true, playWhenReady = true, playbackTurn = 4, sessionActive = true
    )
    private val rows = LoadedLyrics(LyricTimeline(List(5) { LyricLine(it * 400L, "格$it") }),
        "fixture", LyricSettings())

    @Test fun consecutiveWholeLinesPromoteButAnInterruptedOrReplacedClockStopsEvenOnTheSameLine() = runBlocking {
        val crossing = advancing.copy(positionMs = 400)
        for (change in listOf(crossing.copy(playing = false), crossing.copy(playWhenReady = false),
            crossing.copy(interrupted = true), crossing.copy(sessionActive = false),
            crossing.copy(seekRevision = 1), crossing.copy(playbackTurn = 5),
            crossing.copy(lowPower = true), crossing.copy(positionMs = 360))) {
            val playback = MutableStateFlow(advancing)
            val rendered = mutableListOf<Pair<Int, Boolean>>()
            var stops = 0
            val job = launch {
                rows.followFloating(MutableStateFlow(true), playback, { true }, { AutoCloseable {} },
                    options = FloatingOptions(karaoke = "line", transitionBlur = false),
                    nextFrame = { error("whole-line mode has no frame reader") },
                    stopTransition = { stops++ }
                ) { frame, transition -> rendered += frame.index to transition }
            }
            try {
                await { rendered.size == 1 }
                playback.value = crossing
                await { rendered.size == 2 }
                assertEquals(listOf(0 to false, 1 to true), rendered)
                assertEquals(0, stops)
                playback.value = change
                await { stops == 1 }
                playback.value = change.copy(positionMs = 800, playing = true, playWhenReady = true,
                    interrupted = false, sessionActive = true, lowPower = false)
                await { rendered.last().first == 2 }
                // Resuming cannot animate immediately. Seeking or replaying first paints
                // the exact requested row and may subsequently resume a natural advance.
                if (!change.playing || !change.playWhenReady || change.interrupted ||
                    !change.sessionActive || change.lowPower) assertFalse(rendered.last().second)
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test fun aSeekReplaySkippedRowLargeGapOrCoveredWindowCannotPromoteTheNextRow() = runBlocking {
        val next = advancing.copy(positionMs = 400)
        for ((change, moving, shown) in listOf(
            Triple(next.copy(seekRevision = 1), true, true),
            Triple(next.copy(playbackTurn = 6), true, true),
            Triple(next.copy(positionMs = 800), true, true),
            Triple(next.copy(positionMs = 601), true, true),
            Triple(next, false, true), Triple(next, true, false)
        )) {
            // Skipping a short line must be detected even within the 500 ms bound.
            val playback = MutableStateFlow(if (change.positionMs == 800L) advancing.copy(positionMs = 360) else advancing)
            val rendered = mutableListOf<Boolean>()
            var motion = true
            var displayed = true
            val job = launch {
                rows.followFloating(MutableStateFlow(true), playback, { true }, { AutoCloseable {} },
                    motion = { motion }, transitionReady = { displayed }, nextFrame = { error("plain row") }
                ) { _, transition -> rendered += transition }
            }
            try {
                await { rendered.size == 1 }
                motion = moving
                displayed = shown
                playback.value = change
                await { rendered.size == 2 }
                assertEquals(listOf(false, false), rendered)
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test fun lossOfVisibilityAndDocumentCancellationDropAnyActiveMotion() = runBlocking {
        val visible = MutableStateFlow(true)
        val playback = MutableStateFlow(advancing)
        val rendered = mutableListOf<Boolean>()
        var stops = 0
        val job = launch {
            rows.followFloating(visible, playback, { true }, { AutoCloseable {} },
                stopTransition = { stops++ }) { _, transition -> rendered += transition }
        }
        try {
            await { rendered.size == 1 }
            playback.value = advancing.copy(positionMs = 400)
            await { rendered.size == 2 }
            visible.value = false
            await { stops == 1 && playback.subscriptionCount.value == 0 }
            playback.value = advancing.copy(positionMs = 800)
            visible.value = true
            await { rendered.size == 3 }
            playback.value = advancing.copy(positionMs = 1200)
            await { rendered.size == 4 }
            assertEquals(listOf(false, true, false, true), rendered)
        } finally {
            job.cancelAndJoin()
        }
        assertEquals(2, stops)
    }

    @Test fun disabledOrSleepingDoesNotSubscribeAndWakeOnlyOpensLatestSelection() = runBlocking {
        val enabled = MutableStateFlow(false)
        val screen = MutableStateFlow(true)
        val a = Track("a", "样本 A")
        val b = Track("b", "样本 B")
        val selections = MutableStateFlow<Pair<Track, Int>?>(a to 0)
        val opened = mutableListOf<Pair<Track, Int>>()
        var window: Track? = null
        val session = FloatingLyricSession(this) { window = null }
        val observer = launch {
            session.observeSelections(enabled, screen, selections) { track, revision, current ->
                assertTrue(current())
                window = track
                opened += track to revision
            }
        }
        try {
            await { enabled.subscriptionCount.value == 1 }
            assertEquals(0, screen.subscriptionCount.value)
            assertEquals(0, selections.subscriptionCount.value)
            enabled.value = true
            await { window == a }
            screen.value = false
            await { window == null && selections.subscriptionCount.value == 0 }
            selections.value = b to 1
            selections.value = b to 2
            assertEquals(listOf(a to 0), opened)
            screen.value = true
            await { window == b }
            assertEquals(listOf(a to 0, b to 2), opened)
            enabled.value = false
            await { window == null && screen.subscriptionCount.value == 0 }
            assertEquals(0, selections.subscriptionCount.value)
            enabled.value = true
            await { window == b }
            selections.value = null
            await { window == null }
            selections.value = a to 3
            await { window == a }
        } finally {
            observer.cancelAndJoin()
        }
        assertNull(window)
        assertEquals(0, screen.subscriptionCount.value)
        assertEquals(0, selections.subscriptionCount.value)
    }

    @Test fun visibleProgressLeaseIsPairedAcrossPauseSeekHiddenAndCancellation() = runBlocking {
        val timeline = LyricTimeline(listOf(
            LyricLine(1000, "甲乙", words = listOf(LyricWord(0, 1, 1000, 1250), LyricWord(1, 2, 1250, 1550)), krc = true),
            LyricLine(2200, "方块")
        ))
        val loaded = LoadedLyrics(timeline, "fixture", LyricSettings(offset = 100))
        val visible = MutableStateFlow(false)
        val playback = MutableStateFlow(PlaybackState(positionMs = 900, playing = true))
        var acquired = 0
        var released = 0
        val rendered = mutableListOf<FloatingFrame>()
        val job = launch {
            loaded.followFloating(visible, playback, { true }, {
                assertEquals(released, acquired)
                acquired++
                AutoCloseable { assertEquals(acquired, ++released) }
            }) { frame, _ -> rendered.add(frame) }
        }
        try {
            await { visible.subscriptionCount.value == 1 }
            assertEquals(0, playback.subscriptionCount.value)
            visible.value = true
            await { acquired == 1 && rendered.size == 1 }
            assertEquals(FloatingFrame(0), rendered.single())
            playback.value = playback.value.copy(positionMs = 1050)
            yield()
            playback.value = playback.value.copy(positionMs = 1150)
            await { rendered.last() == FloatingFrame(0, 1) }
            assertEquals(2, rendered.size)
            playback.value = playback.value.copy(playing = false)
            await { released == 1 }
            playback.value = playback.value.copy(positionMs = 2100)
            await { rendered.last() == FloatingFrame(1) }
            assertEquals(1, acquired)
            playback.value = playback.value.copy(playing = true)
            await { acquired == 2 }
            visible.value = false
            await { released == 2 && playback.subscriptionCount.value == 0 }
            playback.value = playback.value.copy(positionMs = 100)
            assertEquals(FloatingFrame(1), rendered.last())
            visible.value = true
            await { acquired == 3 && rendered.last() == FloatingFrame(-1) }
        } finally {
            job.cancelAndJoin()
        }
        assertEquals(3, released)
        assertEquals(0, playback.subscriptionCount.value)
    }

    @Test fun blankTimelineNeverSubscribesToFastProgress() = runBlocking {
        val empty = LoadedLyrics(LyricTimeline(listOf(LyricLine(0, ""))), "blank", LyricSettings())
        val playback = MutableStateFlow(PlaybackState(playing = true))
        empty.followFloating(MutableStateFlow(true), playback, { true }, { error("no timeline") }) { _, _ -> fail() }
        assertEquals(0, playback.subscriptionCount.value)
    }

    @Test fun staticScreenUsesExactRowAndRemainingSecondsWithoutChangingTheWordClock() {
        val timeline = LyricTimeline(listOf(
            LyricLine(25000, "甲乙", 26000, listOf(LyricWord(0, 1, 25000, 25520), LyricWord(1, 2, 25520, 26000)), krc = true),
            LyricLine(50220, "圆点")
        ))
        fun at(time: Long, moving: Boolean = false) = timeline.screenFrame(time, 170, moving)
        assertEquals(at(0), at(829))
        assertNull(at(0).interval?.progress)
        assertEquals(25L, at(829).interval?.seconds)
        assertEquals(24L, at(830).interval?.seconds)
        assertNotEquals(at(0, true), at(100, true))
        assertEquals(-1, at(24829).index)
        assertEquals(0, at(24830).index)
        assertEquals(at(24830), at(25350))
        assertEquals(1, timeline.lines.first().wordAt(25350 + 170L)?.from)
        assertEquals("间奏", at(25830).interval?.label)
        assertEquals(1L, at(50049).interval?.seconds)
        assertEquals(1, at(50050).index)
        assertEquals(at(25830), at(25900))
    }
}

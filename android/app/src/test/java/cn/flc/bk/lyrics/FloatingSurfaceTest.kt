package cn.flc.bk.lyrics

import android.view.Gravity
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

/** Synthetic timings and queue snapshots only. No window, player service or network. */
class FloatingSurfaceTest {
    @Test fun scaledPagesKeepLogicalAlignmentInBothLayoutDirections() {
        fun inset(edge: Int, rtl: Boolean) = floatingPageInset(Gravity.CENTER_VERTICAL or edge, rtl, 17f)
        assertEquals(0f, inset(Gravity.START, false), 0f)
        assertEquals(17f, inset(Gravity.START, true), 0f)
        assertEquals(0f, inset(Gravity.END, true), 0f)
        assertEquals(17f, inset(Gravity.END, false), 0f)
        for (rtl in listOf(true, false)) assertEquals(8.5f, inset(Gravity.CENTER_HORIZONTAL, rtl), 0f)
    }

    private val first = LyricWord(0, 1, 1200, 1400)
    private val last = LyricWord(1, 2, 1550, 2000)
    private val timeline = LyricTimeline(listOf(
        LyricLine(1000, "甲乙", 2000, listOf(first, last), krc = true),
        LyricLine(2100, ""),
        LyricLine(5200, "丙"),
        LyricLine(6000, "丁", words = listOf(LyricWord(0, 1, 6100, 6100)), krc = true)
    ))

    @Test fun defaultsAndPortableChoicesExcludeWindowState() {
        assertEquals(17, FloatingOptions().size)
        assertEquals("captions", FloatingOptions().second)
        assertEquals(setOf("captions", "auto", "next", "off"), floatingSecondNames.keys)
        assertEquals(14, FloatingOptions(14, "off").size)
        assertEquals(30, FloatingOptions(30, "next").size)
        assertTrue(runCatching { FloatingOptions(31) }.isFailure)
        assertTrue(runCatching { FloatingOptions(13) }.isFailure)
        assertTrue(runCatching { FloatingOptions(second = "locked") }.isFailure)
    }

    @Test fun shortLinesStayAlignedAndDragOffsetsNeverLeaveTheScreen() {
        assertEquals(12, floatingX(Gravity.LEFT, 350, 80, 12, 0))
        assertEquals(12, floatingX(Gravity.RIGHT, 350, 80, 12, 0))
        assertEquals(0, floatingX(Gravity.CENTER_HORIZONTAL, 350, 80, 12, 0))
        assertEquals(32, floatingX(Gravity.LEFT, 350, 80, 12, 20))
        assertEquals(32, floatingX(Gravity.RIGHT, 350, 80, 12, -20))
        assertEquals(0, floatingX(Gravity.RIGHT, 350, 80, 12, 20))
        assertEquals(-135, floatingX(Gravity.CENTER_HORIZONTAL, 350, 80, 12, -400))
        assertEquals(12, floatingX(Gravity.CENTER_HORIZONTAL, 350, 326, 12, 120))
        assertEquals(0, floatingX(Gravity.LEFT, 150, 180, 12, 30))
    }

    @Test fun lyricsRequireAnActiveConfirmedTrackAndNeverSubstitutePendingMetadata() {
        val track = Track("test", "样本")
        val state = PlaybackState(listOf(track, track), 0, playWhenReady = true, sessionActive = true)
        val options = FloatingOptions()
        assertEquals(track, state.eligibleFloatingTrack(options, false))
        assertNull(state.copy(sessionActive = false).eligibleFloatingTrack(options, false))
        assertNull(state.copy(currentIndex = -1).eligibleFloatingTrack(options, false))
        assertSame(track, state.copy(pending = Track("candidate", "另一项")).eligibleFloatingTrack(options, false))
        assertEquals(-1, timeline.floatingFrame(0, LyricSettings()).index)
        assertEquals(-1, timeline.floatingFrame(2100, LyricSettings()).index)
        assertEquals(2, timeline.floatingFrame(5200, LyricSettings()).index)
    }

    @Test fun revocationDoesNotNeedPlaybackAndQueuedEventsCannotDisableAnotherWindow() {
        var allowed = true
        var closed = 0
        var revoked = 0
        val events = mutableListOf<() -> Unit>()
        fun register(listener: () -> Unit): AutoCloseable {
            events.add(listener)
            return AutoCloseable { closed++ }
        }
        fun watcher() = FloatingAccess({ allowed }) { revoked++ }
        val firstWindow = watcher()
        assertTrue(firstWindow.start(::register))
        events.first()()
        assertEquals(0, revoked)
        firstWindow.close()
        val nextWindow = watcher()
        assertTrue(nextWindow.start(::register))
        allowed = false
        events.first()()
        assertEquals(0, revoked)
        events.last()()
        events.last()()
        nextWindow.close()
        assertEquals(1, revoked)
        assertEquals(2, closed)
        assertFalse(watcher().start(::register))
        assertEquals(3, closed)
        allowed = true
        assertFalse(watcher().start { null })
        assertEquals(1, revoked)
    }

    @Test fun onlySourceTimestampsCanMarkWordsAndNextSkipsBlankRows() {
        val settings = LyricSettings(offset = 50)
        fun at(ms: Long) = timeline.floatingStep(ms, settings)
        assertNull(at(1149).word)
        assertEquals(first, at(1150).word)
        assertNull(at(1350).word)
        assertEquals(last, at(1500).word)
        assertNull(at(1950).word)
        assertEquals(FloatingFrame(0, 1), at(1950).frame)
        assertEquals(FloatingFrame(-1), at(2050).frame)
        assertNull(at(5400).word)
        assertNull(at(6049).word)
        assertEquals(6100L, at(6150).word?.startMs)
        assertNull(timeline.floatingStep(1500, settings.copy(highlightWords = false)).word)
        assertEquals("丙", timeline.nextFloatingText(0))
        assertEquals("丁", timeline.nextFloatingText(2))
        assertNull(timeline.nextFloatingText(-1))
        assertNull(timeline.nextFloatingText(3))
    }

    @Test fun pausedSeeksAreImmediateAndLowPowerRemovesOnlyTheHighlight() = runBlocking {
        val loaded = LoadedLyrics(timeline, "example", LyricSettings())
        val visible = MutableStateFlow(true)
        val playback = MutableStateFlow(PlaybackState(positionMs = 1200))
        val frames = mutableListOf<FloatingFrame>()
        val marks = mutableListOf<LyricWord?>()
        var motion = true
        suspend fun count(expected: Int) = withTimeout(5000) {
            while (marks.size < expected) yield()
            assertEquals(expected, marks.size)
        }
        val job = launch {
            loaded.followFloating(visible, playback, { true }, { error("paused") },
                motion = { motion }, fill = { word, _ -> marks.add(word) }) { frame, _ -> frames.add(frame) }
        }
        try {
            count(1)
            playback.value = playback.value.copy(positionMs = 1700)
            count(2)
            playback.value = playback.value.copy(lowPower = true)
            count(3)
            assertEquals(FloatingFrame(0, 1), frames.last())
            playback.value = playback.value.copy(lowPower = false)
            count(4)
            motion = false
            playback.value = playback.value.copy(positionMs = 1750)
            count(5)
            motion = true
            playback.value = playback.value.copy(positionMs = 1200)
            count(6)
            assertEquals(listOf(first, last, null, last, null, first), marks)
            assertEquals(listOf(FloatingFrame(0), FloatingFrame(0, 1), FloatingFrame(0)), frames)
        } finally {
            job.cancelAndJoin()
        }
    }
}

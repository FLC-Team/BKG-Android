package cn.flc.bk.lyrics

import cn.flc.bk.player.PlaybackState
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

/** Explicit frame delivery and decoder readings. Test no projected clock and no sound. */
class FloatingProgressTest {
    private val a = LyricWord(0, 1, 1300, 1600)
    private val b = LyricWord(1, 2, 2000, 2400)
    private val instant = LyricWord(0, 1, 3200, 3200)
    private val timeline = LyricTimeline(listOf(
        LyricLine(0, "引导"),
        LyricLine(1200, "甲乙", words = listOf(a, b), krc = true),
        LyricLine(3200, "丙", words = listOf(instant), krc = true),
        LyricLine(3600, "普通行")
    ))
    private val loaded = LoadedLyrics(timeline, "synthetic", LyricSettings(offset = 50))
    private val playing = PlaybackState(playbackTurn = 1, sessionActive = true, playing = true, playWhenReady = true)

    private suspend fun until(ready: () -> Boolean) = withTimeout(3000) {
        while (!ready()) yield()
    }

    @Test fun anEarlierHeldVoiceKeepsTheClockUntilItEndsAndCanBeRewound() = runBlocking {
        val rows = parseLyrics("[1000,1400]<0,1000,0>甲<0,200,0>乙<300,100,0>丙\n[2400,300]丁")
        val document = loaded.copy(timeline = rows)
        val playback = MutableStateFlow(playing.copy(positionMs = 1050))
        val decoder = Channel<Long>(Channel.UNLIMITED)
        val anchors = mutableListOf<FloatingFrame>()
        val positions = mutableListOf<Long>()
        val inks = mutableListOf<List<Float>>()
        var brush: OverlappingWords? = null
        var ordinary: Pair<LyricWord?, Float>? = null
        var clock = -1L
        var waiting = false
        val job = launch {
            document.followFloating(MutableStateFlow(true), playback, { true }, { AutoCloseable {} },
                fill = { word, fraction -> ordinary = word to fraction },
                fillOverlaps = { group, word, time ->
                    if (brush != null) assertSame(brush, group)
                    brush = group
                    positions += time
                    assertEquals(rows.lines.first().wordAt(time), word)
                    val ink = FloatArray(3)
                    group.paint(time, completed = { from, limit -> ink.fill(1f, from, limit) },
                        partial = { token, fraction -> ink[token.from] = fraction })
                    inks += ink.toList()
                },
                nextFrame = {
                    waiting = true
                    try { clock = decoder.receive() } finally { waiting = false }
                }, sample = { clock }
            ) { frame, _ -> anchors += frame }
        }
        try {
            until { waiting }
            assertEquals(listOf(.1f, .5f, 0f), inks.single())
            decoder.send(1150)
            decoder.send(1300)
            decoder.send(1450)
            decoder.send(1700)
            until { positions.last() == 1750L && waiting }
            assertEquals(listOf(.35f, 1f, .5f), inks[2])
            assertEquals(listOf(.75f, 1f, 1f), inks.last())
            assertEquals(listOf(FloatingFrame(0, 1), FloatingFrame(0, 2)), anchors)
            decoder.send(1950)
            until { !waiting && positions.last() == 2000L }
            assertEquals(listOf(1f, 1f, 1f), inks.last())
            assertNull(ordinary)
            playback.value = playing.copy(positionMs = 1050, seekRevision = 1, playing = false)
            until { positions.last() == 1100L }
            assertFalse(waiting)
            assertEquals(inks.first(), inks.last())
            playback.value = playback.value.copy(lowPower = true)
            until { ordinary != null }
            assertEquals(null to 1f, ordinary)
            playback.value = playback.value.copy(lowPower = false)
            until { positions.size == 8 }
            assertEquals(inks.first(), inks.last())
            assertFalse(waiting)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun bothVoicesClipAtAudioZeroAfterFileAndUserOffsetsEvenInEfficientMode() = runBlocking {
        val rows = parseLyrics("[offset:300]\n[100,900]<0,900>甲乙<120,380>丙")
        val document = loaded.copy(timeline = rows, settings = LyricSettings(offset = 100))
        val playback = MutableStateFlow(playing.copy(positionMs = 0))
        val inks = mutableListOf<List<Pair<LyricWord, Float>>>()
        val job = launch {
            document.followFloating(MutableStateFlow(true), playback, { true }, { AutoCloseable {} },
                options = FloatingOptions(karaoke = "word", efficientMode = true),
                nextFrame = { error("efficient mode requested a frame") },
                fillOverlaps = { group, anchor, time ->
                    assertEquals(LyricWord(2, 3, 100, 300), anchor)
                    val parts = mutableListOf<Pair<LyricWord, Float>>()
                    group.paint(time, { _, _ -> fail("prematurely completed token") },
                        { word, progress -> parts += word to progress })
                    inks += parts
                }
            ) { frame, _ -> assertEquals(FloatingFrame(0, 2), frame) }
        }
        try {
            until { inks.size == 1 }
            assertTrue(inks.first().isEmpty())
            playback.value = playing.copy(positionMs = 100)
            until { inks.size == 2 }
            assertEquals(listOf(LyricWord(0, 2, 100, 700) to 1f / 6f, LyricWord(2, 3, 100, 300) to .5f), inks.last())
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun overlapHandoffUsesTheRealBoundaryAndEfficientModeNeverReadsTheDecoder() = runBlocking {
        val document = loaded.copy(timeline = parseLyrics(
            "[1000,600]<0,1000,0>甲乙<0,200,0>丙\n[1600,400]<0,400,0>丁"
        ))
        for (efficient in listOf(false, true)) {
            val playback = MutableStateFlow(playing.copy(positionMs = 1350))
            var latest = -1L
            var captured = -1L
            val ordinary = mutableListOf<Pair<LyricWord?, Float>>()
            val job = launch {
                document.followFloating(MutableStateFlow(true), playback, { true }, { AutoCloseable {} },
                    options = FloatingOptions(efficientMode = efficient),
                    fillOverlaps = { group, _, time ->
                        latest = time
                        if (time == 1400L) {
                            var part: LyricWord? = null
                            group.paint(time, completed = { _, _ -> }, partial = { word, fraction ->
                                part = word
                                assertEquals(.4f, fraction, .001f)
                            })
                            assertEquals(LyricWord(0, 2, 1000, 2000), part)
                        }
                    }, fill = { word, fraction -> ordinary += word to fraction },
                    nextFrame = { check(!efficient); awaitCancellation() }
                ) { _, promote -> if (promote) captured = latest }
            }
            try {
                until { latest == 1400L }
                playback.value = playback.value.copy(positionMs = 1450)
                until { latest == 1500L }
                playback.value = playback.value.copy(positionMs = 1550)
                until { ordinary.isNotEmpty() }
                assertEquals(if (efficient) -1L else 1600L, captured)
                assertEquals(document.timeline.lines.last().words.single() to 0f, ordinary.single())
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test fun absoluteSamplesFillAndFreezeWithoutRebuildingTheLine() = runBlocking {
        val playback = MutableStateFlow(playing.copy(positionMs = 1140))
        val visible = MutableStateFlow(true)
        val frames = mutableListOf<FloatingFrame>()
        val promoted = mutableListOf<Int>()
        val fills = mutableListOf<Pair<LyricWord?, Float>>()
        val decoder = Channel<Long>(Channel.UNLIMITED)
        var position = -1L
        var samples = 0
        var leases = 0
        var waiting = 0
        val job = launch {
            loaded.followFloating(visible, playback, { true }, {
                assertEquals(1, ++leases)
                AutoCloseable { assertEquals(0, --leases) }
            }, fill = { word, part -> fills += word to part }, nextFrame = {
                waiting++
                try { position = decoder.receive() } finally { waiting-- }
            }, sample = { clock ->
                assertTrue(clock.accepts(playback.value.playbackTurn, playback.value.seekRevision))
                samples++
                position
            }) { frame, transition ->
                frames += frame
                if (transition) promoted += frame.index
            }
        }
        try {
            until { waiting == 1 }
            assertEquals(FloatingFrame(0), frames.single())
            // A real sample, not the lookahead, advances to the next line.
            decoder.send(1170)
            until { frames.last().index == 1 }
            assertEquals(null to 0f, fills.last())
            assertEquals(listOf(1), promoted)
            decoder.send(1325)
            decoder.send(1400)
            decoder.send(1550)
            until { samples == 4 && waiting == 0 }
            assertEquals(listOf(a to .25f, a to .5f, a to 1f), fills.takeLast(3))
            assertEquals(2, frames.size)
            playback.value = playing.copy(positionMs = 1700)
            yield()
            assertEquals(0, waiting)
            playback.value = playing.copy(positionMs = 1900)
            until { waiting == 1 }
            decoder.send(2050)
            until { fills.last() == b to .25f }
            assertEquals(FloatingFrame(1, 1), frames.last())
            playback.value = playing.copy(positionMs = 2150, playing = false, playWhenReady = false)
            until { leases == 0 && waiting == 0 }
            assertEquals(b to .5f, fills.last())
            playback.value = playback.value.copy(seekRevision = 1, positionMs = 1400)
            until { fills.last() == a to .5f }
            assertEquals(FloatingFrame(1), frames.last())
            playback.value = playing.copy(positionMs = 1460, seekRevision = 1)
            until { waiting == 1 }
            visible.value = false
            until { leases == 0 && waiting == 0 && playback.subscriptionCount.value == 0 }
            assertEquals(5, samples)
            assertEquals("A different anchor cannot promote the same line again", listOf(1), promoted)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun crossingTheOnsetCompletesOnlyFinishedWordsBeforeCapturingTheOldLine() = runBlocking {
        for (end in listOf(1000L, 1020L)) {
            val last = LyricWord(0, 1, 970, end)
            val lyrics = LoadedLyrics(LyricTimeline(listOf(
                LyricLine(0, "甲", words = listOf(last), krc = true), LyricLine(1000, "乙")
            )), "synthetic", LyricSettings(offset = 50))
            val playback = MutableStateFlow(playing.copy(positionMs = 935))
            var painted = -1f
            var captured = -1f
            val job = launch {
                lyrics.followFloating(MutableStateFlow(true), playback, { true }, { AutoCloseable {} },
                    fill = { word, fraction -> if (word == last) painted = fraction },
                    nextFrame = { awaitCancellation() }, sample = { null }
                ) { _, promote -> if (promote) captured = painted }
            }
            try {
                until { painted >= 0f }
                assertEquals(last.progress(985), painted, 0f)
                playback.value = playing.copy(positionMs = 955)
                until { captured >= 0f }
                assertEquals(if (end == 1000L) 1f else last.progress(985), captured, 0f)
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test fun efficientModeKeepsWordProgressOnPublicTicksWithoutSamplingOrPromoting() = runBlocking {
        val playback = MutableStateFlow(playing.copy(positionMs = 1140))
        val fills = mutableListOf<Pair<LyricWord?, Float>>()
        var leases = 0
        val job = launch {
            loaded.followFloating(MutableStateFlow(true), playback, { true }, {
                leases++
                AutoCloseable { leases-- }
            }, options = FloatingOptions(efficientMode = true),
                fill = { word, fraction -> fills += word to fraction },
                nextFrame = { fail("efficient mode awaited a frame") },
                sample = { error("efficient mode read the decoder") }
            ) { _, transition -> assertFalse(transition) }
        }
        try {
            until { fills.size == 1 }
            assertEquals(1, leases)
            for ((index, tick) in listOf(1325L, 1400L, 1550L).withIndex()) {
                playback.value = playing.copy(positionMs = tick)
                until { fills.size == index + 2 }
            }
            assertEquals(listOf(a to .25f, a to .5f, a to 1f), fills.takeLast(3))
        } finally {
            job.cancelAndJoin()
        }
        assertEquals(0, leases)
    }

    @Test fun lineEffectSwitchDoesNotDisableKaraokeOrInventAnAdditionalClock() = runBlocking {
        val playback = MutableStateFlow(playing.copy(positionMs = 1140))
        var fill = 0f
        var reads = 0
        val job = launch {
            loaded.followFloating(MutableStateFlow(true), playback, { true }, { AutoCloseable {} },
                options = FloatingOptions(transitionEnabled = false),
                fill = { word, part -> if (word == a) fill = part }, nextFrame = { yield() },
                sample = { if (++reads == 1) 1400L else null }
            ) { _, transition -> assertFalse(transition) }
        }
        try {
            until { reads == 2 }
            assertEquals(.5f, fill, 0f)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun noFrameLoopForPlainRowsGapsPausedReducedMotionOrStaleSamples() = runBlocking {
        val playback = MutableStateFlow(playing.copy(positionMs = 600))
        var moving = true
        val frames = mutableListOf<FloatingFrame>()
        val fills = mutableListOf<Pair<LyricWord?, Float>>()
        var samples = 0
        val job = launch {
            loaded.followFloating(MutableStateFlow(true), playback, { true }, { AutoCloseable {} },
                motion = { moving }, fill = { word, part -> fills += word to part },
                nextFrame = { yield() }, sample = { samples++; null }) { frame, _ -> frames += frame }
        }
        try {
            until { frames.isNotEmpty() }
            assertEquals(null to 1f, fills.single())
            playback.value = playing.copy(positionMs = 1190, lowPower = true)
            until { frames.last().index == 1 }
            assertEquals(null to 1f, fills.last())
            moving = false
            playback.value = playing.copy(positionMs = 2040)
            until { frames.last().anchor == 1 }
            assertEquals(null to 1f, fills.last())
            moving = true
            playback.value = playing.copy(positionMs = 1620)
            until { fills.last() == a to 1f }
            playback.value = playing.copy(positionMs = 3150)
            until { fills.last() == instant to 1f }
            assertEquals(0, samples)
            playback.value = playing.copy(positionMs = 1400, seekRevision = 1)
            until { samples == 1 }
            repeat(5) { yield() }
            assertEquals(a to .5f, fills.last())
            assertEquals(1, samples)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun disablingMotionAfterTheFrameBoundaryDoesNotRestoreThePreviousLine() = runBlocking {
        val playback = MutableStateFlow(playing.copy(positionMs = 1140))
        val frames = mutableListOf<FloatingFrame>()
        val fills = mutableListOf<Pair<LyricWord?, Float>>()
        var moving = true
        var waits = 0
        val job = launch {
            loaded.followFloating(MutableStateFlow(true), playback, { true }, { AutoCloseable {} },
                motion = { moving }, fill = { word, part -> fills += word to part },
                nextFrame = { yield(); if (++waits == 2) moving = false }, sample = { 1170L }
            ) { frame, _ -> frames += frame }
        }
        try {
            until { waits == 2 && fills.size == 3 }
            assertEquals(listOf(FloatingFrame(0), FloatingFrame(1)), frames)
            assertEquals(null to 1f, fills.last())
            playback.value = playback.value.copy(durationMs = 9000)
            repeat(8) { yield() }
            assertEquals(2, frames.size)
            playback.value = playback.value.copy(seekRevision = 1)
            until { frames.size == 3 }
            assertEquals(FloatingFrame(0), frames.last())
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun explicitLineModeBypassesWordClockAndDoesNotChangeFullScreenSettings() = runBlocking {
        val playback = MutableStateFlow(playing.copy(positionMs = 1350))
        val fills = mutableListOf<Pair<LyricWord?, Float>>()
        val options = FloatingOptions(karaoke = "line")
        val settings = loaded.settings.copy(highlightWords = options.highlightWords(loaded.settings))
        val job = launch {
            loaded.copy(settings = settings).followFloating(MutableStateFlow(true), playback, { true },
                { AutoCloseable {} }, fill = { word, part -> fills += word to part },
                nextFrame = { error("line mode sampled a frame") }) { frame, _ -> assertEquals(0, frame.anchor) }
        }
        try {
            until { fills.size == 1 }
            playback.value = playing.copy(positionMs = 2150)
            playback.value = playing.copy(positionMs = 3150)
            until { fills.size == 2 }
            assertTrue(fills.all { it == null to 1f })
            assertTrue(loaded.settings.highlightWords)
            assertTrue(FloatingOptions(karaoke = "word").highlightWords(settings))
            assertFalse(FloatingOptions().highlightWords(settings))
        } finally {
            job.cancelAndJoin()
        }
    }
}

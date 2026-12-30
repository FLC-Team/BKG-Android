package cn.flc.bk.lyrics

import android.net.ConnectivityManager
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlaybackDisplay
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.SilentPair
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Use the actual Media3 clock and bounded overlay view, hosted inside the test activity.
 * Only an opt-in offline guest emulator may play the checksum-verified silent fixture.
 */
@RunWith(AndroidJUnit4::class)
class FloatingClockDeviceTest {
    private suspend fun awaitState(test: (PlaybackState) -> Boolean) =
        withTimeout(8_000) { Playback.state.first(test) }

    private suspend fun until(ready: () -> Boolean) = withTimeout(8_000) {
        while (!ready()) delay(20)
    }

    /** Use the real Android visibility callbacks with a synthetic public clock. No overlay
     * permission, system setting, provider or media source participates in this test.
     */
    @Test fun naturalLineIsEligibleButAHiddenViewPauseOrSeekCancelsPromotion() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        lateinit var text: FloatingLyricText
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                text = FloatingLyricText(activity)
                activity.setContentView(text, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                runBlocking(Dispatchers.Main) {
                    val sequence = List(5) { LyricLine(it * 400L, "测试卡$it") }
                    val document = LoadedLyrics(LyricTimeline(sequence), "synthetic", LyricSettings())
                    val options = FloatingOptions(karaoke = "line", second = "next")
                    val active = PlaybackState(positionMs = 100, playbackTurn = 7, sessionActive = true,
                        playWhenReady = true, playing = true)
                    val playback = MutableStateFlow(active)
                    val history = mutableListOf<Pair<Int, Boolean>>()
                    var stopped = 0
                    val observer = launch {
                        document.followFloating(text.displayed, playback, { true }, { AutoCloseable {} },
                            options = options, fill = text::fill, transitionReady = { text.displayed.value },
                            nextFrame = { error("plain lyrics sampled frames") },
                            stopTransition = { stopped++; text.stopTransition() }
                        ) { frame, transition ->
                            text.showLine(sequence[frame.index], document.settings, options,
                                sequence.getOrNull(frame.index + 1)?.text, transition = transition)
                            history += frame.index to transition
                        }
                    }
                    try {
                        until { history.size == 1 && text.displayed.value && !text.isLayoutRequested }
                        playback.value = active.copy(positionMs = 400)
                        until { history.size == 2 }
                        playback.value = playback.value.copy(playing = false, playWhenReady = false)
                        until { stopped == 1 }
                        playback.value = active.copy(positionMs = 800, seekRevision = 1)
                        until { history.size == 3 && !text.isLayoutRequested }
                        playback.value = playback.value.copy(positionMs = 1200)
                        until { history.size == 4 }
                        text.visibility = View.INVISIBLE
                        until { stopped == 2 && playback.subscriptionCount.value == 0 }
                        playback.value = playback.value.copy(positionMs = 1600)
                        text.visibility = View.VISIBLE
                        until { history.size == 5 }
                        assertEquals(listOf(0 to false, 1 to true, 2 to false, 3 to true, 4 to false), history)
                        assertEquals(sequence.last().text, text.text.toString())
                    } finally {
                        observer.cancelAndJoin()
                    }
                }
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }

    @Test fun readBetweenTicksFreezeOnPauseAndSeekWithoutStartingAnotherClock() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("floatingFixture") == "silent-pair")
        SilentPair.requireEmulator()
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(app.getSystemService(ConnectivityManager::class.java)!!.activeNetwork == null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var text: FloatingLyricText
            scenario.onActivity { host ->
                text = FloatingLyricText(host)
                host.addContentView(text, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            runBlocking(Dispatchers.Main) {
                val before = awaitState { it.queue.size == 2 }
                SilentPair.verify(before)
                val source = parseLyrics("[0,90000]<0,90000,0>甲乙丙丁戊己庚辛")
                val line = LyricDisplay(source).render("original").lines.single().copy(translation = "第二行")
                assertEquals(listOf(LyricWord(0, 8, 0, 90_000)), line.words)
                val style = LyricSettings(offset = 250)
                val token = LyricWord(0, 8, 250, 90_000)
                val document = LoadedLyrics(LyricTimeline(listOf(line)), "test", style)
                var observer: Job? = null
                var lease = 0
                var position = -1f
                var samples = 0
                var extra = 0
                var previous = -1L
                var lines = 0
                try {
                    Playback.toggle()
                    val started = awaitState { it.playing && it.current == before.current && !it.lowPower }
                    Playback.seek(10_000)
                    awaitState { it.playing && it.positionMs >= 10_000 && it.positionMs < 20_000 }
                    observer = launch {
                        document.followFloating(text.displayed, Playback.state,
                            current = { Playback.state.value.playbackTurn == started.playbackTurn },
                            observe = {
                                val handle = PlaybackDisplay.observe()
                                lease++
                                AutoCloseable { handle.close(); lease-- }
                            },
                            fill = { word, part ->
                                assertEquals(token, word)
                                val tick = Playback.state.value.positionMs
                                if (tick == previous && part > position) extra++
                                previous = tick
                                position = part
                                text.fill(word, part)
                            },
                            sample = { clock -> clock()?.also { samples++ } }
                        ) { frame, transition ->
                            assertEquals(0, frame.index)
                            assertFalse(transition)
                            lines++
                            text.showLine(line, style)
                            text.follow(frame.anchor)
                        }
                    }
                    until { samples >= 4 && extra >= 2 }
                    assertEquals(1, lines)
                    assertEquals(1, lease)
                    Playback.toggle()
                    awaitState { !it.playing && !it.playWhenReady }
                    until { lease == 0 }
                    val frozen = position
                    val count = samples
                    delay(240)
                    assertEquals(count, samples)
                    assertEquals(frozen, position, 0f)
                    for (time in listOf(3_000L, 7_000L)) {
                        Playback.seek(time)
                        until { position == token.progress(time + style.offset) }
                        assertFalse(Playback.state.value.playing)
                        assertEquals(count, samples)
                    }
                    assertEquals(1, lines)
                    text.visibility = View.INVISIBLE
                    until { !text.displayed.value }
                    Playback.toggle()
                    awaitState { it.playing }
                    delay(300)
                    assertEquals(0, lease)
                    assertEquals(count, samples)
                    text.visibility = View.VISIBLE
                    until { lease == 1 && samples > count }
                    Log.i("BKFloatingClock", "measured=$count betweenTicks=$extra visibleAgain=true")
                } finally {
                    withContext(NonCancellable) {
                        try {
                            observer?.cancelAndJoin()
                            if (Playback.state.value.playWhenReady) Playback.toggle()
                            awaitState { !it.playing && !it.playWhenReady }
                            if (Playback.state.value.sessionActive) {
                                Playback.seek(before.positionMs)
                                awaitState { it.positionMs == before.positionMs }
                            }
                        } finally {
                            Playback.exitPlayback()
                            delay(400)
                        }
                    }
                }
                val restored = Playback.state.value
                assertEquals(0, lease)
                assertEquals(before.queue, restored.queue)
                assertEquals(before.currentIndex, restored.currentIndex)
                assertEquals(before.positionMs, restored.positionMs)
                assertFalse(restored.playing || restored.playWhenReady || restored.sessionActive)
            }
        }
    }
}

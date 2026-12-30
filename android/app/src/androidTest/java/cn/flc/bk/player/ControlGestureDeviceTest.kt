package cn.flc.bk.player

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import cn.flc.bk.lyrics.LoadedLyrics
import cn.flc.bk.lyrics.LyricLine
import cn.flc.bk.lyrics.LyricSettings
import cn.flc.bk.lyrics.LyricTimeline
import cn.flc.bk.lyrics.TimedLyrics
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Dispatch touch to the real controls, substituting only the seek and queue destinations. */
@RunWith(AndroidJUnit4::class)
class ControlGestureDeviceTest {
    @Test fun oneTapDoesNotAlsoFireTheIconAndAHoldNeverBecomesATap() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        var taps = 0
        var holds = 0
        val ready = CountDownLatch(1)
        val longPress = CountDownLatch(1)
        var bounds = Rect.Zero
        lateinit var host: View
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                val focused = LocalWindowInfo.current.isWindowFocused
                MaterialTheme {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        androidx.compose.material3.IconButton(onClick = { taps++ }, modifier = Modifier.size(64.dp)
                            .holdButton("长按", { taps++ }, { true }, { holds++; longPress.countDown() })
                            .onGloballyPositioned {
                                bounds = it.boundsInRoot()
                                if (focused) ready.countDown()
                            }) {}
                        if (focused && !bounds.isEmpty) SideEffect { ready.countDown() }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue(ready.await(5, TimeUnit.SECONDS))
                fun press() = Touch(host, 1f, bounds.center.x, bounds.center.y)
                lateinit var held: Touch
                scenario.onActivity {
                    press().finish()
                    assertEquals(1, taps)
                    press().cancel()
                    assertEquals(1, taps)
                    held = press()
                }
                assertTrue(longPress.await(3, TimeUnit.SECONDS))
                scenario.onActivity {
                    held.finish()
                    assertEquals(1, taps)
                    assertEquals(1, holds)
                    press().finish()
                    assertEquals(2, taps)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }

    @Test fun fineScrubChangesOnlyFutureDeltasAndDoesNotOpenTheQueue() = withStrip { scenario ->
        scenario.onActivity {
            val pointer = touch().move(24, 0)
            val original = checkNotNull(previews.last())
            pointer.move(24, -128)
            assertEquals(original, previews.last())
            pointer.move(44, -128)
            val fine = checkNotNull(previews.last())
            assertTrue(fine > original)
            pointer.move(44, 0).move(64, 0)
            val ordinary = checkNotNull(previews.last())
            assertEquals((fine - original) * 10.0, (ordinary - fine).toDouble(), 12.0)
            pointer.finish()
            assertEquals(ordinary, seeks.single())
            touch().move(24, 0).move(24, -86).move(44, -86).finish()
            assertEquals(2, seeks.size)
            touch().move(24, 0).move(24, -86).move(44, -86).cancel()
            assertEquals(2, seeks.size)
            assertNull(previews.last())
            assertEquals(0, opened)
        }
    }

    @Test fun holdPreviewsContinuouslyThenCommitsOnceOrCancels() = withStrip { scenario ->
        fun press(label: String): Touch {
            lateinit var hold: Touch
            scenario.onActivity {
                previews.clear()
                hold = pressIcon(label)
            }
            val deadline = SystemClock.uptimeMillis() + 4_000
            do {
                var ready = false
                scenario.onActivity { ready = previews.size >= 3 }
                if (ready) return hold
                SystemClock.sleep(25)
            } while (SystemClock.uptimeMillis() < deadline)
            scenario.onActivity { hold.cancel() }
            error("No hold preview for $label")
        }
        val forward = press("下一首")
        scenario.onActivity {
            assertTrue(seeks.isEmpty())
            val position = checkNotNull(previews.last())
            assertTrue(checkNotNull(previews.first()) >= 14_000L)
            assertTrue(position > checkNotNull(previews.first()))
            forward.finish()
            assertEquals(position, seeks.single())
            assertNull(previews.last())
        }
        val reverse = press("上一首")
        scenario.onActivity {
            assertTrue(checkNotNull(previews.first()) in 1L..10_000L)
            assertTrue(checkNotNull(previews.last()) < checkNotNull(previews.first()))
            reverse.move(0, -66).finish()
            assertNull(previews.last())
            assertEquals(1, seeks.size)
            assertEquals(0, opened)
        }
    }

    @Test fun theSliderSeparatesQueueSwipesFromSeeksAndCancellation() = withStrip { scenario ->
        scenario.onActivity {
            touch().move(3, -72).finish()
            assertEquals(1, opened)
            touch().move(0, -23).finish()
            touch().move(0, 72).finish()
            touch().move(65, -65).finish()
            touch().move(0, -72).move(0, -4).finish()
            touch().move(0, -72).cancel()
            assertEquals(1, opened)
            assertTrue(seeks.isEmpty())
            assertTrue(previews.isEmpty())

            touch().finish()
            assertTrue(seeks.single() in 40_000L..50_000L)
            val horizontal = touch().move(30, 1)
            assertTrue(checkNotNull(previews.last()) > seeks.single())
            assertEquals(1, seeks.size)
            horizontal.finish()
            assertEquals(2, seeks.size)
            assertEquals(previews.last { value -> value != null }, seeks.last())
            assertNull(previews.last())
            touch().move(-30, 1).cancel()
            assertNull(previews.last())
            touch().move(-30, 1).move(-30, -72).finish()
            assertNull(previews.last())
            assertEquals(2, seeks.size)
            assertEquals(1, opened)
        }
        lateinit var held: Touch
        scenario.onActivity { held = touch().move(26, 0) }
        show(scenario, Mode.NextSong)
        scenario.onActivity {
            held.finish()
            assertNull(previews.last())
            assertEquals(2, seeks.size)
        }
    }

    @Test fun theSameStripHandlesWakeUpInlineAndExplicitAccessibleControls() = withStrip { scenario ->
        scenario.onActivity {
            touch(button = true).move(0, -72).finish()
            assertEquals(1, opened)
        }
        show(scenario, Mode.Hidden)
        lateinit var held: Touch
        scenario.onActivity { held = touch() }
        await(awake, "Controls did not wake up on press")
        scenario.onActivity {
            held.move(0, -72).finish()
            assertEquals(2, opened)
        }
        show(scenario, Mode.Inline)
        scenario.onActivity {
            touch().move(0, -72).finish()
            assertEquals(3, opened)
            assertTrue(seeks.isEmpty())
            assertTrue(previews.isEmpty())
            touch().move(22, 1).finish()
            assertEquals(1, seeks.size)
        }
        for (mode in listOf(Mode.Pinned, Mode.Reading)) {
            show(scenario, mode)
            scenario.onActivity {
                val before = opened
                touch().move(0, -72).finish()
                assertEquals(before, opened)
                assertEquals(1, seeks.size)
                touch(button = true).finish()
                assertEquals(before + 1, opened)
            }
        }
    }

    @Test fun aReplayInvalidatesHeldSliderAndCachedReaderActionsEvenWithIdenticalText() =
        withStrip(withLyrics = true) { scenario ->
            lateinit var oldSlider: (Float) -> Boolean
            lateinit var oldLyric: () -> Boolean
            lateinit var held: Touch
            scenario.onActivity {
                oldSlider = checkNotNull(node("播放进度").config[SemanticsActions.SetProgress].action)
                oldLyric = checkNotNull(node("合成时间").config[SemanticsActions.OnClick].action)
                held = touch().move(24, 0)
                assertNotNull(previews.last())
            }
            show(scenario, Mode.Replay)
            scenario.onActivity {
                assertNull("The old drag must end before release", previews.last())
                held.finish()
                assertNull(previews.last())
                oldSlider(.5f)
                oldLyric()
                assertTrue(seeks.isEmpty())
                checkNotNull(node("播放进度").config[SemanticsActions.SetProgress].action)(.5f)
                checkNotNull(node("合成时间").config[SemanticsActions.OnClick].action)()
                assertEquals(listOf(45_000L, 12_000L), seeks)
            }
        }

    private enum class Mode { Normal, NextSong, Replay, Hidden, Inline, Pinned, Reading }

    private class Strip(private val withLyrics: Boolean) {
        private var mode by mutableStateOf(Mode.Normal)
        private val ready = Mode.entries.associateWith { CountDownLatch(1) }
        val awake = CountDownLatch(1)
        private lateinit var view: View
        private lateinit var bounds: Rect
        private var scale = 1f
        val previews = mutableListOf<Long?>()
        val seeks = mutableListOf<Long>()
        var opened = 0
        private var currentTurn = 1L
        private val lyrics = LoadedLyrics(LyricTimeline(listOf(LyricLine(12_000, "合成时间"))), "test", LyricSettings())

        fun node(label: String): SemanticsNode {
            fun find(item: SemanticsNode): SemanticsNode? {
                val config = item.config
                if (config.getOrNull(SemanticsProperties.ContentDescription) == listOf(label) ||
                    config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true) return item
                return item.children.firstNotNullOfOrNull(::find)
            }
            return checkNotNull(find((view as RootForTest).semanticsOwner.rootSemanticsNode)) { "Missing $label" }
        }

        @Composable
        fun Content() {
            val screen = mode
            view = LocalView.current
            scale = LocalDensity.current.density
            val controls = remember { ControlVisibility() }
            val hidden = screen == Mode.Hidden && !controls.pressed
            // The hold samples the confirmed position. A separate display-only
            // time would leave the synthetic decoder at zero and unable to rewind.
            val state = PlaybackState(queue = listOf(Track("a", "甲"), Track("b", "乙")),
                currentIndex = if (screen == Mode.NextSong) 1 else 0, positionMs = 12_000, durationMs = 90_000, lowPower = true,
                playbackTurn = if (screen == Mode.Replay) 2L else 1L)
            val seek: (Long) -> Unit = remember(state.playbackTurn, state.currentIndex) {
                val target = SeekTarget(state.playbackTurn, state.currentIndex)
                return@remember { ms: Long -> if (target.matches(currentTurn, state.currentIndex)) seeks.add(ms) }
            }
            SideEffect { currentTurn = state.playbackTurn }
            val layout = PlayerLayout(360f, if (screen == Mode.Inline) 290f else 640f, 1f, false)
            CompositionLocalProvider(LocalPlayerReading provides (screen == Mode.Reading),
                LocalPlayerMotion provides false, LocalDensity provides Density(scale, 1f),
                LocalLayoutDirection provides LayoutDirection.Ltr) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize().observePlayerInput(controls),
                        contentAlignment = if (withLyrics) Alignment.BottomCenter else Alignment.Center) {
                        if (withLyrics) TimedLyrics(lyrics, state.positionMs, seek,
                            Modifier.align(Alignment.TopCenter).size(292.dp, 232.dp),
                            reduceMotion = true, previewing = false, onInteraction = {})
                        Box(Modifier.requiredWidth(300.dp).onGloballyPositioned { bounds = it.boundsInRoot() }) {
                            ControlStrip(state, state.positionMs, { previews.add(it) }, { opened++ }, controls, hidden,
                                layout, animated = false, queueVisible = screen == Mode.Pinned, seek = seek)
                        }
                    }
                }
            }
            if (LocalWindowInfo.current.isWindowFocused) SideEffect {
                ready.getValue(screen).countDown()
                if (screen == Mode.Hidden && !hidden) awake.countDown()
            }
        }

        fun show(scenario: ActivityScenario<MainActivity>, target: Mode) {
            scenario.onActivity { mode = target }
            await(ready.getValue(target), "Control strip not visible in $target")
        }

        fun await(latch: CountDownLatch, description: String) {
            assertTrue(description, latch.await(5, TimeUnit.SECONDS))
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        }

        fun pressIcon(label: String): Touch {
            val center = node(label).boundsInRoot.center
            return Touch(view, scale, center.x, center.y)
        }

        fun touch(button: Boolean = false): Touch {
            val x = when {
                button -> bounds.right - 24 * scale
                mode == Mode.Inline -> bounds.left + 76 * scale
                else -> bounds.center.x
            }
            return Touch(view, scale, x, bounds.top + (if (button) 82 else 24) * scale)
        }
    }

    private fun withStrip(withLyrics: Boolean = false, test: Strip.(ActivityScenario<MainActivity>) -> Unit) {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val strip = Strip(withLyrics)
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent { strip.Content() }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                strip.show(scenario, Mode.Normal)
                strip.test(scenario)
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    private class Touch(private val view: View, private val scale: Float, private val x: Float, private val y: Float) {
        private val start = SystemClock.uptimeMillis()
        private var dx = 0
        private var dy = 0
        init { send(MotionEvent.ACTION_DOWN) }

        fun move(horizontal: Int, vertical: Int) = apply {
            dx = horizontal
            dy = vertical
            send(MotionEvent.ACTION_MOVE)
        }
        fun finish() = send(MotionEvent.ACTION_UP)
        fun cancel() = send(MotionEvent.ACTION_CANCEL)

        private fun send(action: Int) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x + dx * scale, y + dy * scale, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }
}

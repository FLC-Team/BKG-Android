package cn.flc.bk.lyrics

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.activity.BackEventCompat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import cn.flc.bk.player.*
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real AndroidX back dispatch and Compose lyric rows, with a synthetic frozen clock and
 * no source reader, artwork, audio or player commands. Both layouts share the same host.
 */
@RunWith(AndroidJUnit4::class)
class LyricReturnDeviceTest {
    private class Scene(val dual: Boolean) {
        val timeline = LyricTimeline(List(32) { LyricLine(it * 1_500L, "编号 $it") })
        var current by mutableIntStateOf(5)
        var version by mutableIntStateOf(0)
        var swapped by mutableStateOf(false)
        var open by mutableStateOf(true)
        var queue by mutableStateOf(false)
        var secondary by mutableStateOf(false)
        var queueRegistered = false
        var queueBacks = 0
        var filterMounted = false
        val filter = FocusRequester()
        var filterKeys = 0
        var browsing = false
        var covered = false
        var renderedVersion = -1
        var closes = 0
        val jumps = mutableListOf<Long>()
        val seek: (Long) -> Unit = { jumps.add(it) }
        lateinit var view: View
        lateinit var state: LazyListState
        lateinit var back: LyricReturn
        var bounds = Rect.Zero

        fun close() { closes++; open = false }

        @Composable
        fun Content() {
            view = LocalView.current
            state = rememberLazyListState()
            val data = remember(version) {
                LoadedLyrics(timeline, "fixture-$version", LyricSettings(wheel = dual, size = 18))
            }
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val width = if (dual) 860 else 360
                val scale = minOf(constraints.maxWidth / width.toFloat(), constraints.maxHeight / 460f)
                CompositionLocalProvider(LocalDensity provides Density(scale, 1f)) {
                    PlayerStage(Modifier.size(width.dp, 460.dp), open) {
                        back = checkNotNull(LocalLyricReturn.current)
                        val full = playerCoversBrowser()
                        SideEffect { covered = full }
                        PlayerBackHandler(open && !queue, ::close)
                        PlayerOverlay {
                            Box(Modifier.fillMaxSize().playerInput(PlayerArea.Full) {
                                if (it == PlayerKey.Close) close()
                            }) {
                                val words: @Composable (Modifier) -> Unit = { pane ->
                                    key(version) {
                                        TimedLyrics(data, timeline.lines[current].startMs, seek,
                                            pane.onGloballyPositioned { bounds = it.boundsInRoot() },
                                            reduceMotion = !dual, previewing = false, onInteraction = { browsing = it },
                                            state = state, mirrorWheel = swapped)
                                        SideEffect { renderedVersion = version }
                                    }
                                }
                                if (dual) DualPlayerPanes(Modifier.fillMaxSize(), swapped, { Spacer(it) }, words)
                                else words(Modifier.fillMaxSize())
                            }
                        }
                        val queued = queue
                        BackHandler(queued) { queueBacks++; queue = false }
                        // Wait for the actual dispatcher registration. An idle main looper can
                        // still be between changing Compose state and the next frame.
                        SideEffect { queueRegistered = queued }
                    }
                    if (secondary) {
                        Box(Modifier.size(40.dp).focusRequester(filter).onPreviewKeyEvent {
                            if (it.nativeKeyEvent.keyCode != KeyEvent.KEYCODE_ESCAPE) false else {
                                filterKeys++
                                true
                            }
                        }.focusable())
                        DisposableEffect(Unit) {
                            filterMounted = true
                            onDispose { filterMounted = false }
                        }
                    }
                }
            }
        }

        fun center(): Int? {
            val info = state.layoutInfo
            val middle = (info.viewportStartOffset + info.viewportEndOffset) / 2f
            return info.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2f - middle) }?.index
        }

        fun row(label: String, node: SemanticsNode = (view as RootForTest).semanticsOwner.rootSemanticsNode): SemanticsNode? {
            if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true) return node
            return node.children.firstNotNullOfOrNull { row(label, it) }
        }

        fun focusNext() {
            val node = checkNotNull(row("编号 ${current + 1}"))
            assertTrue(node.config.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke() == true)
        }

        fun swipe() {
            val start = SystemClock.uptimeMillis() - 360
            val h = state.layoutInfo.viewportSize.height
            fun send(action: Int, offset: Long, ratio: Float) {
                val event = MotionEvent.obtain(start, start + offset, action, bounds.center.x, bounds.top + h * ratio, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try { view.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN, 0, .78f)
            repeat(6) { i -> send(MotionEvent.ACTION_MOVE, (i + 1) * 30L, .78f - .09f * (i + 1)) }
            send(MotionEvent.ACTION_UP, 350, .24f)
        }
    }

    private fun ActivityScenario<MainActivity>.await(label: String, test: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 4_000
        do {
            var ready = false
            onActivity { ready = test() }
            if (ready) return
            SystemClock.sleep(12)
        } while (SystemClock.uptimeMillis() < until)
        fail(label)
    }

    private fun host(dual: Boolean, run: ActivityScenario<MainActivity>.(Scene) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation()
        app.setInTouchMode(true)
        app.waitForIdleSync()
        val scene = Scene(dual)
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent { scene.Content() }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.await("Current sentence was not centred") {
                    scene.covered && !scene.bounds.isEmpty && scene.view.hasWindowFocus() &&
                        scene.center() == scene.current && !scene.browsing
                }
                scenario.run(scene)
                scenario.onActivity {
                    assertTrue(scene.jumps.isEmpty())
                    assertEquals(1, scene.closes)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    private fun event(progress: Float) = BackEventCompat(10f, 25f, progress, BackEventCompat.EDGE_LEFT)

    @Test fun cancelledBackAndQueueLeaveTheBrowseIntactThenBackFollowsWithoutSeeking() = host(false) { s ->
        onActivity { s.swipe() }
        await("Swipe was not held") { s.back.browsing && s.center() != s.current && !s.state.isScrollInProgress }
        onActivity {
            it.onBackPressedDispatcher.dispatchOnBackStarted(event(0f))
            it.onBackPressedDispatcher.dispatchOnBackProgressed(event(.72f))
        }
        val app = InstrumentationRegistry.getInstrumentation()
        app.waitForIdleSync()
        onActivity {
            assertTrue(s.covered && s.back.browsing)
            it.onBackPressedDispatcher.dispatchOnBackCancelled()
        }
        app.waitForIdleSync()
        onActivity { assertTrue(s.browsing && s.open); s.queue = true }
        await("Queue BackHandler was not registered") { s.queueRegistered }
        onActivity {
            assertNull("Player still handled Escape over queue", it.playerEscape)
            assertTrue("Opening queue lost manual browse", s.back.browsing && s.browsing)
            it.onBackPressedDispatcher.onBackPressed()
            assertEquals("Queue did not handle the first Back", 1, s.queueBacks)
            assertFalse("Queue still open after its handler", s.queue)
            assertEquals("Queue Back dismissed the player", 0, s.closes)
        }
        await("Queue did not release BackHandler") { !s.queueRegistered }
        onActivity {
            assertNotNull("Player Escape did not resume", it.playerEscape)
            assertTrue("Queue Back cancelled manual browse", s.open && s.browsing && s.back.browsing)
            it.onBackPressedDispatcher.dispatchOnBackStarted(event(0f))
            it.onBackPressedDispatcher.dispatchOnBackProgressed(event(.8f))
            s.current = 19
        }
        app.waitForIdleSync()
        onActivity {
            assertTrue(s.covered && s.center() != s.current)
            it.onBackPressedDispatcher.onBackPressed()
        }
        await("Commit did not centre the new current sentence") {
            !s.browsing && !s.back.browsing && s.open && s.center() == s.current
        }
        onActivity { it.onBackPressedDispatcher.onBackPressed() }
        await("Second Back did not close") { !s.open }
    }

    @Test fun heldEscapeCannotAffectANewVersionAndTheNextPairFollowsAcrossSwaps() = host(true) { s ->
        fun escape(action: Int) = onActivity {
            assertTrue(it.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ESCAPE)))
        }
        onActivity { s.focusNext() }
        await("Initial keyboard browse") { s.back.browsing }
        escape(KeyEvent.ACTION_DOWN)
        onActivity { s.version++ }
        await("New version") { s.renderedVersion == 1 && s.center() == s.current && !s.back.browsing }
        onActivity { s.focusNext() }
        await("Replacement keyboard browse") { s.back.browsing }
        escape(KeyEvent.ACTION_UP)
        onActivity {
            assertTrue(s.open && s.back.browsing)
            s.swapped = true
        }
        await("Swapped lyric column") { s.bounds.left < s.view.width / 2f && s.back.browsing }
        // Key-down bubbles out of the lyric row. Deliver the matching release through
        // the window fallback, as when focus leaves the row between the two events.
        onActivity {
            val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)
            (s.view as RootForTest).sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(down))
            val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE)
            assertTrue(it.onKeyUp(up.keyCode, up))
        }
        await("Escape did not return to the current row") { s.open && !s.browsing && s.center() == s.current }
        escape(KeyEvent.ACTION_DOWN)
        escape(KeyEvent.ACTION_UP)
        await("Second Escape did not close") { !s.open }
    }

    @Test fun anotherPanesEditorCanConsumeBothEventsBeforeTheActivityFallback() = host(true) { s ->
        onActivity { s.secondary = true }
        await("Editor was not mounted") { s.filterMounted }
        onActivity {
            s.filter.requestFocus()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
                assertTrue(it.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ESCAPE)))
            assertEquals(2, s.filterKeys)
            assertTrue(s.open)
            s.secondary = false
        }
        await("Editor was not removed") { !s.filterMounted }
        onActivity { it.onBackPressedDispatcher.onBackPressed() }
        await("Normal back after editor") { !s.open }
    }

    @Test fun explicitFStillClosesWhileTheLyricRowHasFocus() = host(false) { s ->
        onActivity { s.focusNext() }
        await("Keyboard browse") { s.back.browsing }
        onActivity {
            val root = s.view as RootForTest
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
                root.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(KeyEvent(action, KeyEvent.KEYCODE_F)))
        }
        await("Explicit F did not close the player") { !s.open }
    }
}

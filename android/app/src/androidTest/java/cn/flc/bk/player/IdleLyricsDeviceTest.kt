package cn.flc.bk.player

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the real Compose timer and pane request with a private playback stream. The host
 * never renders the catalogue, actual lyrics or artwork, or touches the playback service.
 */
@OptIn(ExperimentalComposeUiApi::class)
@RunWith(AndroidJUnit4::class)
class IdleLyricsDeviceTest {
    private class Clock : IdleTime {
        private val ticks = MutableStateFlow(0L)
        var deadline: Long? = null
        var onWake: (() -> Unit)? = null
        override fun now() = ticks.value
        override suspend fun sleep(ms: Long) {
            val due = now() + ms
            deadline = due
            try {
                ticks.first { it >= due }
                onWake?.invoke()
                onWake = null
            } finally {
                deadline = null
            }
        }
        fun advance(ms: Long) { ticks.value += ms }
        fun fresh() = deadline == now() + 60_000L
    }

    private class Scene {
        val clock = Clock()
        val playback = MutableStateFlow(PlaybackState(
            listOf(Track("fixture", "计时样本")), currentIndex = 0, sessionActive = true,
            playing = true, playWhenReady = true, playbackTurn = 3L
        ))
        var enabled by mutableStateOf(true)
        var focused by mutableStateOf(true)
        var reading by mutableStateOf(false)
        var blocked by mutableStateOf(false)
        var expanded by mutableStateOf(false)
        var preview by mutableStateOf(false)
        val focus = FocusRequester()
        lateinit var view: View
        lateinit var inputs: InputModeManager
        lateinit var idle: IdleLyrics
        lateinit var lifecycle: LifecycleRegistry
        lateinit var page: MutableState<Boolean>
        var keys = 0
        var opened = 0
        var consumed = 0
        var position = -1L
        var firstPage: Boolean? = null
        var shown: Boolean? = null
        var beforeConfirm: (() -> Unit)? = null

        @Composable
        fun Content() {
            view = LocalView.current
            inputs = LocalInputModeManager.current
            val owner = remember {
                object : LifecycleOwner {
                    override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
                }
            }
            lifecycle = owner.lifecycle
            val actual = LocalWindowInfo.current
            val window = remember(actual) {
                object : WindowInfo by actual {
                    override val isWindowFocused get() = focused
                }
            }
            CompositionLocalProvider(LocalWindowInfo provides window, LocalLifecycleOwner provides owner) {
                // Register before the player's own commit callback. This intercepts expiry
                // deterministically after the timer has proposed an opening, without a sleep.
                SideEffect {
                    if (idle.candidate != null) beforeConfirm?.let {
                        beforeConfirm = null
                        it()
                    }
                }
                idle = rememberIdleLyrics(enabled, expanded, { blocked || expanded }, playback, clock, reading) {
                    opened++
                    expanded = true
                }
                val current by playback.collectAsState()
                val progress = current.positionMs
                SideEffect { position = progress }
                Box(Modifier.fillMaxSize().then(idle.input)) {
                    Box(Modifier.fillMaxSize().focusRequester(focus).onKeyEvent { keys++; true }.focusable())
                }
                if (expanded || preview) {
                    CompositionLocalProvider(LocalPlayerPreview provides preview, LocalPlayerActive provides expanded) {
                        page = rememberSaveable { mutableStateOf(false) }
                        val show = enteringIdleLyrics(current, idle.request, { consumed++; idle.consume(it) }) {
                            page.value = true
                        } || page.value
                        if (expanded && !preview) SideEffect {
                            if (firstPage == null) firstPage = show
                            shown = show
                        }
                    }
                } else SideEffect {
                    firstPage = null
                    shown = null
                }
            }
        }
    }

    private fun ActivityScenario<MainActivity>.await(label: String, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 5_000
        do {
            var ready = false
            onActivity { ready = condition() }
            if (ready) return
            SystemClock.sleep(10)
        } while (SystemClock.elapsedRealtime() < until)
        fail(label)
    }

    private fun isolated(test: ActivityScenario<MainActivity>.(Scene) -> Unit) {
        val scene = Scene()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent { scene.Content() }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.await("Initial confirmed playback") { scene.clock.fresh() && scene.view.width > 0 }
                scenario.test(scene)
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    @Test fun interruptionsRestartTheMinuteAndOnlyAnActivePlayerConsumesTheRequest() = isolated { s ->
        val clock = s.clock
        fun interrupt(label: String, change: (Boolean) -> Unit) {
            onActivity { clock.advance(59_999); change(true) }
            await("Pause for $label") { clock.deadline == null }
            onActivity { clock.advance(120_000); change(false) }
            await("Restart after $label") { clock.fresh() }
            onActivity { assertEquals(0, s.opened) }
        }
        interrupt("disabled") { s.enabled = !it }
        interrupt("blocked") { s.blocked = it }
        interrupt("touch exploration") { s.reading = it }
        interrupt("window focus") { s.focused = !it }
        interrupt("background") {
            s.lifecycle.currentState = if (it) Lifecycle.State.STARTED else Lifecycle.State.RESUMED
        }
        interrupt("pause") { s.playback.value = s.playback.value.copy(playing = !it) }
        interrupt("quality change") { s.playback.value = s.playback.value.copy(changingQuality = it) }
        // The dialog appears in the same main-thread turn as expiry, before snapshotFlow
        // can cancel the suspended job. Only the live recheck can prevent an opening.
        onActivity {
            clock.onWake = { s.blocked = true }
            clock.advance(60_000)
        }
        await("Late dialog vetoed the timer") {
            s.blocked && s.playback.subscriptionCount.value == 1 && clock.deadline == null
        }
        onActivity { assertEquals(0, s.opened); s.blocked = false }
        await("Late dialog closed") { clock.fresh() }
        onActivity {
            clock.advance(56_000)
            s.playback.value = s.playback.value.copy(positionMs = 56_000)
        }
        await("Progress recomposed without restarting") { s.position == 56_000L }
        onActivity {
            assertEquals(clock.now() + 4_000, clock.deadline)
            s.playback.value = s.playback.value.copy(playbackTurn = 4)
        }
        await("Same row, new confirmed turn") { clock.fresh() }
        onActivity { s.preview = true; clock.advance(60_000) }
        await("Preview held the request") { s.expanded && s.idle.request == 4L && clock.deadline == null }
        onActivity { assertEquals(0, s.consumed); s.preview = false }
        await("Direct lyric entry") { s.firstPage == true && s.idle.request == null && s.consumed == 1 }
        onActivity { s.page.value = false }
        await("Manual cover persisted") { s.shown == false }
        onActivity { s.expanded = false }
        await("Fresh minute after close") { clock.fresh() && s.firstPage == null }
        onActivity { s.expanded = true }
        await("Manual entry still starts with the cover") { s.firstPage == false && clock.deadline == null }
        onActivity { s.expanded = false }
        await("Next minute") { clock.fresh() && s.firstPage == null }
        onActivity { s.preview = true; clock.advance(60_000) }
        await("Next pending request") { s.expanded && s.idle.request == 4L && clock.deadline == null }
        onActivity { s.playback.value = s.playback.value.copy(playbackTurn = 5, positionMs = 100) }
        await("Playback replaced while previewing") { s.position == 100L }
        onActivity { s.preview = false }
        await("Stale request discarded") { s.firstPage == false && s.idle.request == null && s.consumed == 2 }
        onActivity { assertEquals(2, s.opened) }
    }

    @Test fun frameCommitRechecksTheTurnPauseInputAndManualNavigation() = isolated { s ->
        fun atCommit(label: String, action: () -> Unit) {
            await("New timer for $label") { s.clock.fresh() }
            onActivity {
                s.beforeConfirm = action
                s.clock.advance(60_000)
            }
            await("Committed $label") { s.beforeConfirm == null }
            onActivity {
                assertEquals(label, 0, s.opened)
                assertEquals(label, 0, s.consumed)
                assertNull(label, s.idle.request)
                assertNull(label, s.idle.candidate)
            }
        }
        atCommit("pause") { s.playback.value = s.playback.value.copy(playing = false) }
        await("No timer during pause") { s.clock.deadline == null }
        onActivity { s.playback.value = s.playback.value.copy(playing = true) }
        atCommit("new turn in the same row") { s.playback.value = s.playback.value.copy(playbackTurn = 4) }
        atCommit("late input") { s.idle.interact() }
        atCommit("manual open") { s.expanded = true }
        await("Manual opening kept cover") { s.firstPage == false && s.clock.deadline == null }
        onActivity { s.expanded = false }
        await("Rearmed after manual close") { s.clock.fresh() && s.firstPage == null }
        onActivity { s.clock.advance(60_000) }
        await("One confirmed opening") { s.opened == 1 && s.firstPage == true && s.consumed == 1 }
    }

    @Test fun pointerKeyboardAndWheelRestartWithoutEatingTheChildKeyEvent() = isolated { s ->
        val clock = s.clock
        fun reset(label: String, send: () -> Unit) {
            onActivity {
                clock.advance(checkNotNull(clock.deadline) - clock.now() - 1)
                send()
                clock.advance(1)
            }
            await(label) { clock.deadline == clock.now() + 59_999 }
            onActivity { assertEquals(0, s.opened) }
        }
        onActivity { s.inputs.requestInputMode(InputMode.Keyboard) }
        reset("Key") {
            s.focus.requestFocus()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
                s.view.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_X))
            assertEquals(2, s.keys)
        }
        reset("Mouse motion") {
            mouse(s.view, MotionEvent.ACTION_HOVER_ENTER)
            mouse(s.view, MotionEvent.ACTION_HOVER_MOVE, 8f)
        }
        reset("Wheel") { mouse(s.view, MotionEvent.ACTION_SCROLL, 8f) }
        val start = SystemClock.uptimeMillis()
        fun touch(action: Int) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                s.view.width / 2f, s.view.height / 2f, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { s.view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        onActivity { touch(MotionEvent.ACTION_DOWN) }
        await("Held pointer") { clock.deadline == null }
        onActivity { clock.advance(120_000); touch(MotionEvent.ACTION_UP) }
        await("New minute on release") { clock.fresh() }
        onActivity { assertEquals(0, s.opened); clock.advance(60_000) }
        await("One automatic opening") { s.opened == 1 && s.firstPage == true }
    }

    private fun mouse(view: View, action: Int, dx: Float = 0f) {
        val mouse = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val coords = MotionEvent.PointerCoords().apply {
            x = view.width / 2f + dx
            y = view.height / 2f
            if (action == MotionEvent.ACTION_SCROLL) setAxisValue(MotionEvent.AXIS_VSCROLL, 1f)
        }
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, 1, arrayOf(mouse), arrayOf(coords),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        try { view.dispatchGenericMotionEvent(event) } finally { event.recycle() }
    }
}

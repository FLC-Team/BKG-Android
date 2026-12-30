package cn.flc.bk

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Send Android input through the actual Compose pointer pipeline. No song, player or menu
 * implementation is needed to distinguish row activation from the context-menu callback.
 */
@RunWith(AndroidJUnit4::class)
class SongInputDeviceTest {
    @OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
    @Test fun rightClickAndKeyboardOpenTheMenuWithoutPlayingOrSelecting() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val ready = CountDownLatch(1)
        val focus = FocusRequester()
        lateinit var view: View
        lateinit var inputMode: InputModeManager
        val actions = mutableListOf<String>()
        // Replace the pending content before the window attaches and the home page composes.
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                activity.setContent {
                    view = LocalView.current
                    inputMode = LocalInputModeManager.current
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Box(Modifier.fillMaxWidth().height(64.dp).focusRequester(focus)
                            .songMenuInput("fixture") { actions.add("menu") }
                            .combinedClickable(
                                onClick = { actions.add("play") },
                                onLongClick = { actions.add("select") }
                            ).onGloballyPositioned { ready.countDown() })
                    }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue("Synthetic row was not placed", ready.await(5, TimeUnit.SECONDS))
                instrumentation.waitForIdleSync()
                scenario.onActivity { mouseClick(view, MotionEvent.BUTTON_SECONDARY) }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    assertEquals(listOf("menu"), actions)
                    mouseClick(view, MotionEvent.BUTTON_PRIMARY)
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    assertEquals(listOf("menu", "play"), actions)
                    inputMode.requestInputMode(InputMode.Keyboard)
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    focus.requestFocus()
                    val now = SystemClock.uptimeMillis()
                    for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                        view.dispatchKeyEvent(KeyEvent(now, now, action, KeyEvent.KEYCODE_F10, 0, KeyEvent.META_SHIFT_ON))
                    }
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity { assertEquals(listOf("menu", "play", "menu"), actions) }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    private fun mouseClick(view: View, button: Int) {
        val start = SystemClock.uptimeMillis()
        val mouse = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val center = MotionEvent.PointerCoords().apply {
            x = view.width / 2f
            y = view.height / 2f
            size = 1f
        }
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val down = action == MotionEvent.ACTION_DOWN
            center.pressure = if (down) 1f else 0f
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, 1, arrayOf(mouse), arrayOf(center),
                0, if (down) button else 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }
}

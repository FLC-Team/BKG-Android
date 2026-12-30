package cn.flc.bk

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SheetPullDeviceTest {
    @Test fun contentDragCancelsWithoutClickAndOnlyClosesOnRelease() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        var view: View? = null
        var bounds = Rect.Zero
        var dp = 1f
        var closed by mutableIntStateOf(0)
        var clicks = 0
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                MaterialTheme {
                    if (closed == 0) ActionSheet("操作", { closed++ }) {
                        view = LocalView.current
                        dp = LocalDensity.current.density
                        Column(Modifier.fillMaxWidth().onGloballyPositioned { bounds = it.boundsInRoot() }) {
                            repeat(4) { n ->
                                MenuRow(MenuAction("测试操作 $n", MenuIcons.tune) { clicks++ })
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
        }
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun waitFor(expected: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 5000
                    do {
                        var ready = false
                        scenario.onActivity { ready = expected() }
                        if (ready) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < end)
                    fail("Missing sheet state, closed=$closed clicks=$clicks bounds=$bounds")
                }
                waitFor { view?.hasWindowFocus() == true && !bounds.isEmpty }
                SystemClock.sleep(350)
                fun drag(cancel: Boolean) {
                    val at = SystemClock.uptimeMillis()
                    val anchor = bounds.top + 20 * dp
                    fun send(action: Int, delta: Float) {
                        scenario.onActivity {
                            val event = MotionEvent.obtain(at, SystemClock.uptimeMillis(), action,
                                bounds.center.x, anchor + delta * dp, 0)
                            event.source = InputDevice.SOURCE_TOUCHSCREEN
                            try { checkNotNull(view).dispatchTouchEvent(event) } finally { event.recycle() }
                        }
                        SystemClock.sleep(32)
                    }
                    send(MotionEvent.ACTION_DOWN, 0f)
                    for (step in 1..6) send(MotionEvent.ACTION_MOVE, step * 21f)
                    scenario.onActivity { assertEquals(0, closed); assertEquals(0, clicks) }
                    send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, 126f)
                }
                drag(true)
                SystemClock.sleep(320)
                scenario.onActivity { assertEquals(0, closed); assertEquals(0, clicks) }
                drag(false)
                waitFor { closed == 1 }
                scenario.onActivity { assertEquals(0, clicks) }
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }
}

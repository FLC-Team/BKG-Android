package cn.flc.bk.player

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Simulate a lyric lookup slower than the old entrance. The loader and the fresh
 * content occupy the same slot, with no previous document underneath.
 */
@RunWith(AndroidJUnit4::class)
class LyricEntranceDeviceTest {
    @Test fun delayedDisplayStartsItsOwnMotionAndReducedMotionSettlesImmediately() {
        var ready by mutableStateOf<TrackChange?>(null)
        var animated by mutableStateOf(true)
        var content: LayoutCoordinates? = null
        var holder: LayoutCoordinates? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(120.dp).onGloballyPositioned { holder = it }) {
                        val change = ready
                        if (change != null) key(change) {
                            Box(Modifier.fillMaxSize().lyricEntrance(change, animated)
                                .onGloballyPositioned { content = it })
                        }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun x(): Float? {
                    val outer = holder?.takeIf { it.isAttached } ?: return null
                    val inner = content?.takeIf { it.isAttached } ?: return null
                    return outer.localPositionOf(inner, Offset.Zero).x
                }
                fun observe(label: String, check: (Float) -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 2500
                    while (SystemClock.uptimeMillis() < end) {
                        var match = false
                        scenario.onActivity { match = x()?.let(check) == true }
                        if (match) return
                        SystemClock.sleep(6)
                    }
                    fail(label)
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                SystemClock.sleep(600)
                scenario.onActivity {
                    assertNull(x())
                    ready = TrackChange.NEXT
                }
                observe("delayed next lyric never entered from the right") { it > 1f }
                observe("next lyric did not settle") { abs(it) < .01f }
                scenario.onActivity { ready = TrackChange.PREVIOUS }
                observe("previous lyric never entered from the left") { it < -1f }
                scenario.onActivity { animated = false }
                observe("motion off") { abs(it) < .01f }
                scenario.onActivity { ready = TrackChange.NEXT }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { assertEquals(0f, checkNotNull(x()), .01f) }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}

package cn.flc.bk.player

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the same vertical clipping and animation clock as the settings preview, with
 * no picture, service, account or screen-power permission.
 */
@RunWith(AndroidJUnit4::class)
class BackgroundVisibilityDeviceTest {
    @Test fun previewClockOnlyAdvancesWhileVisiblePlayingAndMotionAllowed() {
        var playing by mutableStateOf(true)
        var reduced by mutableStateOf(false)
        var active by mutableStateOf(true)
        var clock: LongState? = null
        var visible = false
        lateinit var scroll: ScrollState
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                scroll = rememberScrollState()
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.size(192.dp, 122.dp).verticalScroll(scroll)) {
                        CompositionLocalProvider(LocalPlayerActive provides active) {
                            BackgroundViewport(PlayerBackground("glow"), playing, reduced, Modifier.size(112.dp, 70.dp)) { time, animated ->
                                SideEffect { clock = time; visible = animated }
                            }
                        }
                        Spacer(Modifier.height(350.dp))
                    }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val deadline = SystemClock.uptimeMillis() + 5000
                    do {
                        var ready = false
                        scenario.onActivity { ready = condition() }
                        if (ready) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < deadline)
                    fail(label)
                }
                fun frozen(reason: String): Long {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    var before = -1L
                    scenario.onActivity { before = checkNotNull(clock).longValue }
                    SystemClock.sleep(200)
                    scenario.onActivity { assertEquals(reason, before, checkNotNull(clock).longValue) }
                    return before
                }
                await("Background did not start") { visible && (clock?.longValue ?: 0L) > 0L }
                scenario.onActivity { scroll.dispatchRawDelta(scroll.maxValue.toFloat()) }
                await("Clipped preview still visible") { !visible }
                val paused = frozen("Clipped preview is advancing")
                scenario.onActivity { scroll.dispatchRawDelta(-scroll.maxValue.toFloat()) }
                await("Scrolled-in preview did not resume") { visible && checkNotNull(clock).longValue > paused }
                scenario.onActivity { reduced = true }
                await("Reduced mode still animates") { !visible }
                frozen("Reduced mode clock")
                scenario.onActivity { active = false; reduced = false }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                frozen("Outgoing player clock")
                scenario.onActivity { active = true; playing = false }
                await("Preview not restored") { visible }
                val stopped = frozen("Paused player clock")
                scenario.onActivity { playing = true }
                await("Playback did not restart the clock") { checkNotNull(clock).longValue > stopped }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}

package cn.flc.bk

import android.os.SystemClock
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Track
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Render two independent panes and dispatch real touch events to the production toolbar.
 * The actions only record synthetic file IDs. No playback or playlist write is performed.
 */
@RunWith(AndroidJUnit4::class)
class SongSelectionDeviceTest {
    @Test fun filteredSelectAllPlayAndCancelStayWithinTheirOwnPanes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val first = Track("kg::1::entry:11", "甲", fileId = "11")
        val second = first.copy(id = "kg::1::entry:22", fileId = "22")
        val hidden = Track("kg::2:", "乙")
        val locked = Track("restricted:1:1", "甲")
        val tracks = listOf(locked, second, hidden, first)
        val rows = tracks.filter { it.matches("甲") }
        val widths = listOf(360f, 720f)
        val inputs = widths.map {
            SongListInput(mutableStateOf("甲"), mutableStateOf(setOf(first.id, hidden.id, locked.id)))
        }
        val bounds = Array(2) { Rect.Zero }
        val ready = Array(2) { CountDownLatch(1) }
        val selected = CountDownLatch(1)
        val actions = mutableListOf<Pair<SongBatchAction, List<String>>>()
        lateinit var view: View
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                activity.setContent {
                    view = LocalView.current
                    MaterialTheme {
                        Column(Modifier.fillMaxSize()) {
                            widths.forEachIndexed { i, width ->
                                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().onGloballyPositioned {
                                    bounds[i] = it.boundsInRoot()
                                    ready[i].countDown()
                                }) {
                                    val density = Density(constraints.maxWidth / width, if (i == 0) 1.5f else 1f)
                                    CompositionLocalProvider(LocalDensity provides density,
                                        LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        val current = rememberSongSelection(inputs[i], tracks, rows)
                                        SideEffect { if (i == 0 && current.songs.size == 2) selected.countDown() }
                                        SongSelectionFrame(current, filtered = true, allowAdd = true, allowRemove = true,
                                            act = { actions.add(it to current.songs.map { song -> song.fileId }) }) {}
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                for (latch in ready) assertTrue("Pane was not placed", latch.await(5, TimeUnit.SECONDS))
                instrumentation.waitForIdleSync()
                fun tap(pane: Int, xDp: Float) {
                    scenario.onActivity {
                        val area = bounds[pane]
                        val density = area.width / widths[pane]
                        val now = SystemClock.uptimeMillis()
                        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                            val event = MotionEvent.obtain(now, now, action,
                                area.left + xDp * density, area.top + 24 * density, 0)
                            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                        }
                    }
                    instrumentation.waitForIdleSync()
                }
                tap(0, widths[0] - 120) // Select the visible matches.
                assertTrue("Select all did not include both occurrences", selected.await(5, TimeUnit.SECONDS))
                tap(0, widths[0] - 72) // Play the two selected rows through the synthetic callback.
                tap(1, 24f) // Close only the wide pane's selection.
                scenario.onActivity {
                    assertEquals(listOf(SongBatchAction.Play to listOf("22", "11")), actions)
                    assertEquals(setOf(first.id, second.id), inputs[0].selected.value)
                    assertTrue(inputs[1].selected.value.isEmpty())
                    inputs[0].changeFilter("乙")
                    assertTrue(inputs[0].selected.value.isEmpty())
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}

package cn.flc.bk.player

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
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

/** Real queue rows and touch dispatch with a synthetic queue, no decoder or account writes. */
@RunWith(AndroidJUnit4::class)
class QueueGestureDeviceTest {
    private fun SemanticsNode.nodes(): List<SemanticsNode> = listOf(this) + children.flatMap { it.nodes() }

    @Test fun swipeAndLongPressDoNotTapTheSongOrCommitCancelledEdits() {
        val songs = List(6) { Track("gesture-$it", "队列样本 $it") }
        val edits = mutableListOf<QueueEdit>()
        val clicks = mutableListOf<QueueAction>()
        var state by mutableStateOf(PlaybackState(songs, currentIndex = 0, playbackTurn = 42L))
        var host: View? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val scale = minOf(constraints.maxWidth / 400f, constraints.maxHeight / 760f)
                    CompositionLocalProvider(LocalDensity provides Density(scale, 1f), LocalPlayerMotion provides false) {
                        host = LocalView.current
                        QueueContent(state, { fail("Closed queue") }, Modifier.size(380.dp, 720.dp),
                            onClear = { fail("Cleared queue") }, onEdit = { edits.add(it) }) { _, action -> clicks.add(action) }
                    }
                }
            }
        }
        fun row(i: Int): Rect? = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.nodes()
            ?.firstOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.label ==
                "播放第 ${i + 1} 首 ${songs[i].title}" }?.boundsInRoot
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val deadline = SystemClock.uptimeMillis() + 5000L
                var ready = false
                do {
                    scenario.onActivity { ready = row(3)?.height?.let { it > 0f } == true && host?.hasWindowFocus() == true }
                    if (!ready) SystemClock.sleep(30)
                } while (!ready && SystemClock.uptimeMillis() < deadline)
                assertTrue("Queue not laid out", ready)
                instrumentation.waitForIdleSync()
                lateinit var source: Rect
                lateinit var destination: Rect
                var start = 0L
                fun event(action: Int, horizontal: Float = .58f, y: Float = source.center.y) {
                    if (action == MotionEvent.ACTION_DOWN) start = SystemClock.uptimeMillis()
                    val finger = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
                    val coords = MotionEvent.PointerCoords().apply {
                        x = source.left + horizontal * source.width
                        this.y = y
                        pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f
                        size = 1f
                    }
                    val touch = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, 1, arrayOf(finger),
                        arrayOf(coords), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                    try { checkNotNull(host).dispatchTouchEvent(touch) } finally { touch.recycle() }
                }
                scenario.onActivity {
                    source = checkNotNull(row(1))
                    destination = checkNotNull(row(3))
                    // Staying within the same row is important. Leaving its bounds would
                    // cancel clickable even if the queue let a right swipe through.
                    event(MotionEvent.ACTION_DOWN, .18f)
                    event(MotionEvent.ACTION_MOVE, .76f)
                    event(MotionEvent.ACTION_UP, .76f)
                    event(MotionEvent.ACTION_DOWN, .18f)
                    event(MotionEvent.ACTION_MOVE, .76f)
                    event(MotionEvent.ACTION_MOVE, .18f)
                    event(MotionEvent.ACTION_UP, .18f)
                    assertTrue("Right swipe played a song", clicks.isEmpty())
                    assertTrue("Right swipe changed the queue", edits.isEmpty())
                    event(MotionEvent.ACTION_DOWN)
                    event(MotionEvent.ACTION_MOVE, .13f)
                    event(MotionEvent.ACTION_MOVE, .53f)
                    event(MotionEvent.ACTION_UP, .53f)
                    event(MotionEvent.ACTION_DOWN)
                    event(MotionEvent.ACTION_MOVE, .13f)
                    event(MotionEvent.ACTION_CANCEL, .13f)
                    assertTrue(edits.isEmpty())
                    event(MotionEvent.ACTION_DOWN)
                    event(MotionEvent.ACTION_MOVE, .13f)
                    event(MotionEvent.ACTION_UP, .13f)
                    assertEquals(listOf(QueueEdit.Remove(1)), edits)
                    event(MotionEvent.ACTION_DOWN)
                }
                SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 150L)
                scenario.onActivity {
                    event(MotionEvent.ACTION_MOVE, y = destination.center.y)
                    event(MotionEvent.ACTION_UP, y = destination.center.y)
                    assertEquals(QueueEdit.Move(1, 3, false), edits.last())
                    assertEquals(2, edits.size)
                    assertTrue(clicks.isEmpty())
                    event(MotionEvent.ACTION_DOWN)
                    event(MotionEvent.ACTION_MOVE, .13f)
                    state = state.copy(queueRevision = 2)
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    event(MotionEvent.ACTION_UP, .13f)
                    assertEquals(2, edits.size)
                    assertTrue(clicks.isEmpty())
                    event(MotionEvent.ACTION_DOWN)
                    event(MotionEvent.ACTION_UP)
                    assertEquals(listOf(QueueAction.Play), clicks)
                    state = state.copy(pending = songs[4])
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    source = checkNotNull(row(1))
                    event(MotionEvent.ACTION_DOWN, .18f)
                    event(MotionEvent.ACTION_MOVE, .76f)
                    event(MotionEvent.ACTION_UP, .76f)
                    assertEquals("Pending playback disables edits but must still reject swipes",
                        listOf(QueueAction.Play), clicks)
                    assertEquals(2, edits.size)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            instrumentation.setInTouchMode(true)
        }
    }
}

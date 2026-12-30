package cn.flc.bk.lyrics

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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

/** Dispatch Android gestures to the real Compose list. Supply a frozen clock and transient
 * seek-bar preview directly at the player boundary. No file, account or playback service.
 */
@RunWith(AndroidJUnit4::class)
class LyricGestureDeviceTest {
    @Test fun swipingNeverSeeksAndPreviewCancellationRestoresThePausedLine() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val lyrics = LyricTimeline(List(32) { LyricLine((it + 1) * 2000L, "方块 ${it + 1}") })
        val loaded = LoadedLyrics(lyrics, "test", LyricSettings(offset = 200, size = 18))
        var paused by mutableStateOf(3)
        var seekRevision by mutableStateOf(0L)
        val preview = 23
        val seeks = mutableListOf<Long>()
        val plays = mutableListOf<Long>()
        var bounds = Rect.Zero
        lateinit var view: View
        lateinit var state: LazyListState
        var browsing = false
        var pending by mutableStateOf<Int?>(null)
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                activity.setContent {
                    view = LocalView.current
                    state = rememberLazyListState()
                    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
                        contentAlignment = Alignment.Center) {
                        TimedLyrics(loaded, lyrics.lines[pending ?: paused].startMs,
                            onSeek = { seeks.add(it) },
                            modifier = Modifier.size(292.dp, 280.dp).onGloballyPositioned { bounds = it.boundsInRoot() },
                            reduceMotion = true, previewing = pending != null,
                            onInteraction = { browsing = it }, state = state, seekRevision = seekRevision,
                            onPlayLine = { plays.add(it) })
                    }
                }
            }
        }
        fun center(): Int? {
            if (bounds.isEmpty) return null
            val info = state.layoutInfo
            val middle = (info.viewportStartOffset + info.viewportEndOffset) / 2f
            return info.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2f - middle) }?.index
        }
        fun drag() {
            val start = SystemClock.uptimeMillis() - 350
            val h = state.layoutInfo.viewportSize.height
            val x = bounds.center.x
            val top = bounds.top
            send(view, start, start, MotionEvent.ACTION_DOWN, x, top + h * .77f)
            repeat(6) { i ->
                send(view, start, start + 30 * (i + 1), MotionEvent.ACTION_MOVE, x, top + h * (.77f - .09f * (i + 1)))
            }
            send(view, start, start + 350, MotionEvent.ACTION_UP, x, top + h * .23f)
        }
        // The previous keyboard scenario can leave the whole display in non-touch mode.
        // Android then assigns focus to the first lyric, which correctly suspends following.
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, timeout: Long = 4000L, condition: () -> Boolean) {
                    val deadline = SystemClock.uptimeMillis() + timeout
                    do {
                        var matched = false
                        scenario.onActivity { matched = condition() }
                        if (matched) return
                        SystemClock.sleep(20)
                    } while (SystemClock.uptimeMillis() < deadline)
                    var detail = "view not placed"
                    scenario.onActivity {
                        if (!bounds.isEmpty) detail = "touch=${view.isInTouchMode}, browsing=$browsing, center=${center()}"
                    }
                    fail("$label ($detail)")
                }
                await("Initial row did not center") { center() == paused }
                scenario.onActivity { assertTrue("Touch mode required for swipes", view.isInTouchMode) }
                scenario.onActivity { drag() }
                await("Swipe did not enter manual browsing") { browsing && center() != paused }
                scenario.onActivity {
                    assertTrue(seeks.isEmpty())
                    pending = preview
                }
                await("Preview did not override the browse timeout") { center() == preview && !browsing }
                scenario.onActivity { pending = null }
                await("Cancelled preview did not restore actual time") { center() == paused && !browsing }
                scenario.onActivity { drag() }
                await("Second swipe did not enter manual browsing") { browsing && center() != paused }
                // System, keyboard and tap seeks have no preview lifecycle. Correct even when
                // a second seek returns to exactly the same line and frozen timestamp.
                scenario.onActivity { paused = 18; seekRevision++ }
                await("Confirmed seek waited for browse timeout", 2500) { !browsing && center() == paused }
                scenario.onActivity { drag() }
                await("Did not browse again after a confirmed seek") { browsing && center() != paused }
                scenario.onActivity { seekRevision++ }
                await("Same-line seek was ignored", 2500) { !browsing && center() == paused }
                scenario.onActivity { drag() }
                await("Did not browse after a same-line seek") { browsing && center() != paused }
                await("Follow did not resume after the browse timeout", 9000) { !browsing && center() == paused }

                // A single tap must be inert. Two quick taps on a visible row seek exactly once.
                val next = paused + 1
                fun tap() = scenario.onActivity {
                    val info = state.layoutInfo
                    val row = info.visibleItemsInfo.first { it.index == next }
                    val x = bounds.center.x
                    val y = bounds.top + row.offset - info.viewportStartOffset + row.size / 2f
                    val t = SystemClock.uptimeMillis()
                    send(view, t, t, MotionEvent.ACTION_DOWN, x, y)
                    send(view, t, t + 8, MotionEvent.ACTION_UP, x, y)
                }
                tap()
                SystemClock.sleep(80)
                scenario.onActivity { assertTrue(seeks.isEmpty()) }
                tap()
                await("Double tap did not activate the selected row") { seeks.isNotEmpty() }
                scenario.onActivity { assertEquals(listOf(lyrics.lines[next].startMs - 200), seeks) }

                fun findPlay(node: SemanticsNode): SemanticsNode? {
                    if (node.config.getOrNull(SemanticsProperties.ContentDescription)?.any {
                            it.startsWith("从这句播放 ")
                        } == true) return node
                    return node.children.firstNotNullOfOrNull(::findPlay)
                }
                fun playNode() = findPlay((view as RootForTest).semanticsOwner.rootSemanticsNode)
                scenario.onActivity { drag() }
                await("No centre-line action after browsing") {
                    browsing && !state.isScrollInProgress && playNode() != null
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    val position = lyrics.lines[checkNotNull(center())].seekMs(200)
                    val node = checkNotNull(playNode())
                    assertTrue(plays.isEmpty())
                    assertEquals(listOf("从这句播放 " + timingClock(position).substringBefore('.')),
                        node.config[SemanticsProperties.ContentDescription])
                    val action = checkNotNull(node.config[SemanticsActions.OnClick].action)
                    action()
                    action()
                    assertEquals(listOf(position), plays)
                    assertEquals(1, seeks.size)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    private fun send(view: View, down: Long, time: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(down, time, action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try {
            view.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }
}

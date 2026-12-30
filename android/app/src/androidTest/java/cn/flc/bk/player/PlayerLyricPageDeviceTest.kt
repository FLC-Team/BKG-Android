package cn.flc.bk.player

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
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
import cn.flc.bk.lyrics.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise touch dispatch through the actual lyric rows and their parent, without a
 * file, player, preference change or remote source. Keep the page mounted to count
 * every action, including accidental callbacks after the double-tap timeout.
 */
@RunWith(AndroidJUnit4::class)
class PlayerLyricPageDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @Test fun lineBlankDoubleTapScrollAndFooterHaveIndependentActions() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val lyrics = LyricTimeline(List(10) { LyricLine(1_000L + 2_000L * it, "样本第${it + 1}句") })
        val data = LoadedLyrics(lyrics, "fixture", LyricSettings(offset = 150, size = 18))
        val jumps = mutableListOf<Long>()
        var covers = 0
        var turn by mutableIntStateOf(1)
        var rendered = 0
        var host: View? = null
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                val owner = turn
                val seek: (Long) -> Unit = remember(owner) { { jumps.add(it) } }
                BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    val scale = minOf(constraints.maxWidth / 360f, constraints.maxHeight / 480f)
                    CompositionLocalProvider(LocalDensity provides Density(scale, 1f)) {
                        LyricPage(Modifier.size(332.dp, 420.dp), seek, { covers++ }) {
                            TimedLyrics(data, 1_000, seek, Modifier.fillMaxSize(),
                                reduceMotion = true, previewing = false, onInteraction = {})
                        }
                        SideEffect { rendered = owner }
                    }
                }
            }
        }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
        fun text(label: String) = nodes().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true &&
                node.boundsInRoot.height > 0f
        }
        fun back() = nodes().firstOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.label == "返回封面" }
        fun send(action: Int, point: Offset, down: Long, time: Long) {
            val event = MotionEvent.obtain(down, time, action, point.x, point.y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { checkNotNull(host).dispatchTouchEvent(event) } finally { event.recycle() }
        }
        fun tap(point: Offset) {
            val start = SystemClock.uptimeMillis()
            send(MotionEvent.ACTION_DOWN, point, start, start)
            send(MotionEvent.ACTION_UP, point, start, start + 8)
        }
        val runner = InstrumentationRegistry.getInstrumentation()
        runner.setInTouchMode(true)
        runner.waitForIdleSync()
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, test: () -> Boolean) {
                    val until = SystemClock.elapsedRealtime() + 5_000
                    do {
                        var ready = false
                        scenario.onActivity { ready = host?.hasWindowFocus() == true && test() }
                        if (ready) return
                        SystemClock.sleep(20)
                    } while (SystemClock.elapsedRealtime() < until)
                    fail(label)
                }
                val settle = ViewConfiguration.getDoubleTapTimeout().toLong() + 100
                await("Initial timed row") {
                    back() != null && text("样本第1句") != null && text("样本第2句") != null
                }
                fun line() = checkNotNull(text("样本第2句")).boundsInRoot.center
                scenario.onActivity {
                    for (moved in listOf("歌词版本", "校准", "歌词设置")) assertNull(text(moved))
                    val body = checkNotNull(back()).boundsInRoot
                    tap(Offset(body.center.x, body.top + body.height * .12f))
                }
                await("Blank margin did not return") { covers == 1 }
                scenario.onActivity {
                    assertEquals(1, covers)
                    tap(line())
                }
                SystemClock.sleep(80)
                scenario.onActivity {
                    assertEquals(1, covers)
                    assertTrue(jumps.isEmpty())
                    tap(line())
                }
                await("Double tap did not seek") { jumps.size == 1 }
                SystemClock.sleep(settle)
                scenario.onActivity {
                    assertEquals(listOf(2_850L), jumps)
                    assertEquals(1, covers)
                    tap(line())
                }
                await("Single tap on text did not return") { covers == 2 }
                lateinit var stale: () -> Boolean
                scenario.onActivity {
                    stale = checkNotNull(back()).config[SemanticsActions.OnClick].action!!
                    tap(line())
                    turn++
                }
                await("Replacement playback turn") { rendered == 2 }
                SystemClock.sleep(settle)
                scenario.onActivity {
                    assertFalse("Retired page must reject a delayed action", stale())
                    assertNotSame("Replacement page kept the retired action", stale,
                        checkNotNull(back()).config[SemanticsActions.OnClick].action)
                    assertEquals(2, covers)
                    val start = SystemClock.uptimeMillis() - 360
                    val point = line()
                    val height = checkNotNull(back()).boundsInRoot.height
                    send(MotionEvent.ACTION_DOWN, point, start, start)
                    repeat(6) { step ->
                        send(MotionEvent.ACTION_MOVE, point - Offset(0f, height * .065f * (step + 1)),
                            start, start + 30L * (step + 1))
                    }
                    send(MotionEvent.ACTION_UP, point - Offset(0f, height * .39f), start, start + 350)
                }
                await("Scroll did not enter manual browsing") { text("回到当前句") != null }
                SystemClock.sleep(settle)
                scenario.onActivity { tap(checkNotNull(text("回到当前句")).boundsInRoot.center) }
                await("Footer tap did not resume follow") { text("回到当前句") == null && text("样本第1句") != null }
                SystemClock.sleep(settle)
                scenario.onActivity {
                    assertEquals(listOf(2_850L), jumps)
                    assertEquals(2, covers)
                    assertTrue("Current page rejected return after manual scrolling",
                        checkNotNull(back()).config[SemanticsActions.OnClick].action!!.invoke())
                    assertEquals(3, covers)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }
}

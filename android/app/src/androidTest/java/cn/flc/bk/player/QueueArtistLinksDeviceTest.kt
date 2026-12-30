package cn.flc.bk.player

import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import cn.flc.bk.SongArtist
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Compact synthetic queue. Neither covers nor playback, metadata requests or navigation are started. */
@RunWith(AndroidJUnit4::class)
class QueueArtistLinksDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun tapFifoAndKeyboardCreditsWithoutPlayingOrReusingAnOldOccurrence() {
        val a = SongArtist("圆", "20")
        val b = SongArtist("圆", "21")
        val group = SongArtist("甲 & 乙", "12")
        val legacy = SongArtist("三角")
        val first = Track("kg::18:22:entry:8", "同名", "缩写", audioId = "18", albumId = "22",
            fileId = "8", artists = listOf(a))
        val second = first.copy(id = "kg::18:22:entry:9", fileId = "9", artists = listOf(a, b, group, legacy))
        val local = Track("local:1", "当前", "本机署名", artists = listOf(SongArtist("本机署名", "1")))
        var state by mutableStateOf(PlaybackState(listOf(local, first, second), 0, upcoming = listOf(second)))
        var placement by mutableStateOf(QueuePlacement.Bottom)
        var active by mutableStateOf(true)
        val received = mutableListOf<Pair<Int, SongArtist>>()
        var host: View? = null
        var density = 0f
        lateinit var mode: InputModeManager
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                mode = LocalInputModeManager.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    density = minOf(constraints.maxWidth / 380f, constraints.maxHeight / 900f)
                    CompositionLocalProvider(
                        LocalDensity provides Density(density, 1.4f), LocalLayoutDirection provides LayoutDirection.Ltr,
                        LocalPlayerMotion provides false, LocalQueueActive provides active, LocalQueuePlacement provides placement
                    ) {
                        MaterialTheme {
                            QueueContent(state, { fail("Unexpected close") },
                                Modifier.size(if (placement == QueuePlacement.Bottom) 300.dp else 356.dp, 880.dp),
                                onClear = { fail("Unexpected clear") },
                                onArtist = { row, artist ->
                                    assertSame(state.queue[row.index], row.song)
                                    received += row.index to artist
                                }) { _, action -> fail("Unexpected player action $action") }
                        }
                    }
                }
            }
        }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
        fun matches(label: String) = nodes().filter {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }
        fun target(label: String) = matches(label).lastOrNull()
        fun click(label: String) = checkNotNull(target(label)?.config?.getOrNull(SemanticsActions.OnClick)?.action) { label }
        fun field() = nodes().firstOrNull { it.config.getOrNull(SemanticsActions.SetText) != null }
        fun focused(label: String): Boolean {
            val node = target(label) ?: return false
            return node.config.getOrNull(SemanticsProperties.Focused) == true &&
                node.boundsInRoot.width >= node.size.width - 1f
        }
        fun tap(node: SemanticsNode) {
            assertEquals(Role.Button, node.config.getOrNull(SemanticsProperties.Role))
            assertTrue(node.boundsInRoot.width >= 48 * density - 1 && node.boundsInRoot.height >= 48 * density - 1)
            val point = node.boundsInRoot.center
            val start = SystemClock.uptimeMillis()
            for (event in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val touch = MotionEvent.obtain(start, SystemClock.uptimeMillis(), event, point.x, point.y, 0)
                try { assertTrue(checkNotNull(host).dispatchTouchEvent(touch)) } finally { touch.recycle() }
            }
        }
        fun key(code: Int, cancelled: Boolean = false) {
            val down = KeyEvent(KeyEvent.ACTION_DOWN, code)
            val up = KeyEvent(KeyEvent.ACTION_UP, code)
            assertTrue(checkNotNull(host).dispatchKeyEvent(down))
            assertTrue(checkNotNull(host).dispatchKeyEvent(
                if (cancelled) KeyEvent.changeFlags(up, KeyEvent.FLAG_CANCELED) else up))
        }
        val nameA = "查看歌手 圆，ID 20"
        val nameB = "查看歌手 圆，ID 21"
        val nameGroup = "查看歌手 甲 & 乙"
        val nameLegacy = "查看歌手 三角"
        val runner = InstrumentationRegistry.getInstrumentation()
        runner.setInTouchMode(true)
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 6000
                    do {
                        var ready = false
                        scenario.onActivity { ready = condition() }
                        if (ready) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < end)
                    fail(label)
                }
                await("Missing duplicate and FIFO artist targets") {
                    host?.hasWindowFocus() == true && matches(nameA).size == 2 && target("查看歌手 圆") != null
                }
                scenario.onActivity {
                    assertNull(target("查看歌手 本机署名"))
                    tap(matches(nameA).first())
                }
                await("FIFO artist tap did not reach the original third row") { received == listOf(2 to a) }
                scenario.onActivity { mode.requestInputMode(InputMode.Keyboard) }
                runner.waitForIdleSync()
                scenario.onActivity {
                    assertTrue(checkNotNull(target(nameA)).config[SemanticsActions.RequestFocus].action?.invoke() == true)
                }
                await("No keyboard focus") { focused(nameA) }
                scenario.onActivity { key(KeyEvent.KEYCODE_DPAD_RIGHT) }
                await("Second artist did not scroll into view") { focused(nameB) }
                scenario.onActivity {
                    key(KeyEvent.KEYCODE_SPACE, cancelled = true)
                    key(KeyEvent.KEYCODE_SPACE)
                    assertEquals(listOf(2 to a, 2 to b), received)
                    key(KeyEvent.KEYCODE_DPAD_RIGHT)
                }
                await("Structured group label not reached") { focused(nameGroup) }
                scenario.onActivity { key(KeyEvent.KEYCODE_ENTER); key(KeyEvent.KEYCODE_DPAD_RIGHT) }
                await("Name-only credit not reached") { focused(nameLegacy) }
                lateinit var stale: () -> Boolean
                scenario.onActivity {
                    stale = click(nameLegacy)
                    stale()
                    assertEquals(listOf(2 to a, 2 to b, 2 to group, 2 to legacy), received)
                    click("搜索队列")()
                }
                await("Search field missing") { field() != null }
                scenario.onActivity {
                    assertTrue(checkNotNull(field()).config[SemanticsActions.SetText].action?.invoke(AnnotatedString("乙")) == true)
                }
                await("Filtered original row lost its artist") {
                    matches(nameA).size == 1 && target("查看歌手 圆") == null && target("第 3 首 同名 更多操作") != null
                }
                var width = 0f
                scenario.onActivity {
                    stale()
                    assertEquals(4, received.size)
                    stale = click(nameA)
                    stale()
                    width = checkNotNull(target("第 3 首 同名 更多操作")).boundsInRoot.right
                    placement = QueuePlacement.Pinned
                }
                await("Pinned panel did not remeasure") {
                    (target("第 3 首 同名 更多操作")?.boundsInRoot?.right ?: 0f) > width + 1
                }
                scenario.onActivity {
                    stale()
                    stale = click(nameA)
                    state = state.copy(queue = listOf(local, second), upcoming = emptyList())
                }
                await("New queue missing") { target("第 2 首 同名 更多操作") != null && target(nameA) != null }
                scenario.onActivity {
                    stale()
                    stale = click(nameA)
                    active = false
                }
                await("Outgoing links remain interactive") {
                    target(nameA)?.config?.getOrNull(SemanticsProperties.Disabled) != null
                }
                scenario.onActivity {
                    stale()
                    assertEquals(listOf(2 to a, 2 to b, 2 to group, 2 to legacy, 2 to a), received)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            runner.setInTouchMode(true)
        }
    }
}

package cn.flc.bk

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.CollectionInfo

/** Exercise the actual mouse hit path and lazy rows without a network, account, or playlist writes. */
@RunWith(AndroidJUnit4::class)
class TabletRailDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    private fun pointer(view: View, action: Int, xPos: Float, yPos: Float) {
        val mouse = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val coords = MotionEvent.PointerCoords().apply { x = xPos; y = yPos }
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, 1, arrayOf(mouse), arrayOf(coords),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        try { view.dispatchGenericMotionEvent(event) } finally { event.recycle() }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun hoveringFloatsPinningReservesSpaceAndLongDirectoriesRemainReachable() {
        val playlists = (1..901).map { ShelfLink("test", Kind.USER, CollectionInfo("$it", "测试歌单 $it", "")) }
        val account = RailLibrary(null, null, true, true, playlists, emptyList())
        var data by mutableStateOf(account)
        var pinned by mutableStateOf(false)
        var width by mutableStateOf(1000.dp)
        var accounts = 0
        var settings = 0
        var motion by mutableStateOf(true)
        var left = -1f
        var view: View? = null
        var opens = 0
        var creates = 0
        var destination by mutableIntStateOf(0)
        var shelf = -1
        fun tree() = (view as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
        fun node(label: String) = tree().firstOrNull { n ->
            n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
                n.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }
        val toggle = "展开或收起侧栏"
        fun click(label: String) {
            assertTrue(label, node(label)?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
        }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val listener = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                view = LocalView.current
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.2f), LocalWindowMotion provides motion) {
                    MaterialTheme {
                        Box(Modifier.width(width).fillMaxHeight()) {
                            Row(Modifier.fillMaxSize()) {
                                RailInset(pinned, 10.dp)
                                Spacer(Modifier.weight(1f).fillMaxHeight().onGloballyPositioned {
                                    left = it.positionInRoot().x
                                })
                            }
                            TabletRail(pinned, { pinned = it }, 10.dp, destination, { destination = it },
                                RailProfileTarget.Mine, data, {
                                    shelf = it
                                    destination = 2
                                    data = data.copy(selected = it)
                                }, { creates++ }, {
                                    data = data.copy(activeSheet = it.navigationKey)
                                    opens++
                                }, { accounts++ }, { settings++ }, {})
                        }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(listener)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, check: () -> Boolean) {
                    val deadline = SystemClock.elapsedRealtime() + 5000
                    do {
                        var ok = false
                        scenario.onActivity { ok = check() }
                        if (ok) return
                        SystemClock.sleep(30)
                    } while (SystemClock.elapsedRealtime() < deadline)
                    fail("$label, pinned=$pinned, inset=$left, shelf=$shelf, creates=$creates, opens=$opens")
                }
                fun selected() = tree().filter { it.config.getOrNull(SemanticsProperties.Selected) == true }
                fun scrollTo(index: Int) {
                    val scroll = tree().firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollToIndex)?.action }
                    assertTrue(scroll(index))
                }
                await("Compact icons") {
                    left == 80f && node(toggle) != null && view?.hasWindowFocus() == true &&
                        node("我的音乐")?.config?.getOrNull(SemanticsProperties.Text) == null &&
                        node("我的音乐") != null && node("设置") != null
                }
                scenario.onActivity { scrollTo(6) }
                await("Playlist in icon mode") {
                    node("测试歌单 1")?.config?.getOrNull(SemanticsProperties.ContentDescription) != null
                }
                scenario.onActivity { scrollTo(0) }
                await("Back to the first row") { node("我的音乐") != null }
                scenario.onActivity {
                    val center = node("主页")!!.boundsInRoot.center
                    pointer(view!!, MotionEvent.ACTION_HOVER_ENTER, center.x, center.y)
                    pointer(view!!, MotionEvent.ACTION_HOVER_MOVE, center.x, center.y)
                }
                await("Floating only") {
                    node("我的音乐")?.config?.getOrNull(SemanticsProperties.Text) != null && !pinned && left == 80f
                }
                scenario.onActivity {
                    assertEquals(0, creates + opens + destination)
                    click(toggle)
                }
                await("Pinned") { pinned && left == 200f }
                var header = 0f
                var footer = 0f
                scenario.onActivity {
                    pointer(view!!, MotionEvent.ACTION_HOVER_EXIT, 44f, 110f)
                    header = node("主页")!!.boundsInRoot.top
                    footer = node("设置")!!.boundsInRoot.top
                    scrollTo(3)
                }
                await("Recent shortcut visible") { node("最近播放") != null }
                scenario.onActivity {
                    click("最近播放")
                    assertEquals(2, shelf)
                }
                await("One active shortcut") { selected().singleOrNull()?.id == node("最近播放")?.id && selected().size == 1 }
                scenario.onActivity { scrollTo(6 + playlists.lastIndex) }
                await("Directory end") {
                    node("测试歌单 901") != null && node("测试歌单 1") == null && node("新建歌单") != null
                }
                scenario.onActivity {
                    assertEquals(header, node("主页")!!.boundsInRoot.top)
                    assertEquals(footer, node("设置")!!.boundsInRoot.top)
                    click("新建歌单")
                    assertEquals(1, creates)
                    val row = node("测试歌单 901")!!
                    assertTrue(row.boundsInRoot.height >= 48f)
                    click("测试歌单 901")
                }
                await("Selected playlist only") {
                    opens == 1 && selected().size == 1 && selected().first().id == node("测试歌单 901")?.id
                }
                scenario.onActivity {
                    motion = false
                    data = RailLibrary(1, null, false, false, emptyList(), emptyList())
                }
                await("Guest") {
                    node("本机喜欢") != null && node("新建歌单") == null && node("测试歌单 901") == null
                }
                scenario.onActivity { scrollTo(0) }
                await("Guest library visible") { node("我的音乐") != null }
                scenario.onActivity { click(toggle) }
                await("Collapsed") { node("本机喜欢") != null && left == 80f }
                scenario.onActivity {
                    width = 600.dp
                    click("我喜欢")
                    click("账号")
                    click("设置")
                    assertEquals(2, accounts)
                    assertEquals(1, settings)
                    click("我的音乐")
                    assertEquals(2, destination)
                    click(toggle)
                }
                await("Compact tablet can pin") { node("已固定") != null && left == 200f }
            }
        } finally {
            monitor.removeLifecycleCallback(listener)
        }
    }
}

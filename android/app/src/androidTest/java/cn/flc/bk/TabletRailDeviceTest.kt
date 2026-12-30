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
        var wide by mutableStateOf(true)
        var motion by mutableStateOf(true)
        var left = -1f
        var view: View? = null
        var opens = 0
        var creates = 0
        var destination = 0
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
                        Box(Modifier.fillMaxSize()) {
                            Row(Modifier.fillMaxSize()) {
                                RailInset(wide && pinned)
                                Spacer(Modifier.weight(1f).fillMaxHeight().onGloballyPositioned {
                                    left = it.positionInRoot().x
                                })
                            }
                            TabletRail(wide, wide && pinned, { pinned = it }, 0, { destination = it }, {},
                                { data }, { shelf = it }, { creates++ }, {
                                    data = data.copy(activeSheet = it.navigationKey)
                                    opens++
                                })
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
                await("Compact") { left == 86f && node(toggle) != null && view?.hasWindowFocus() == true }
                scenario.onActivity {
                    val center = node("首页")!!.boundsInRoot.center
                    pointer(view!!, MotionEvent.ACTION_HOVER_ENTER, center.x, center.y)
                    pointer(view!!, MotionEvent.ACTION_HOVER_MOVE, center.x, center.y)
                }
                await("Floating only") { node("新建歌单") != null && !pinned && left == 86f }
                scenario.onActivity {
                    assertEquals(0, creates + opens + destination)
                    click(toggle)
                }
                await("Pinned") { pinned && left == 194f }
                scenario.onActivity {
                    pointer(view!!, MotionEvent.ACTION_HOVER_EXIT, 44f, 110f)
                    click("最近播放")
                    click("新建歌单")
                    assertEquals(2, shelf)
                    assertEquals(1, creates)
                    val scroll = tree().firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollToIndex)?.action }
                    // Navigation, shelves and heading precede all 901 lazy playlist entries.
                    assertTrue(scroll(903))
                }
                await("Directory end") { node("测试歌单 901") != null && node("测试歌单 1") == null }
                scenario.onActivity {
                    val row = node("测试歌单 901")!!
                    assertTrue(row.boundsInRoot.height >= 48f)
                    click("测试歌单 901")
                }
                await("Selected") {
                    opens == 1 && node("测试歌单 901")?.config?.getOrNull(SemanticsProperties.Selected) == true
                }
                scenario.onActivity {
                    motion = false
                    data = RailLibrary(1, null, false, false, emptyList(), emptyList())
                }
                await("Guest") {
                    node("本机喜欢") != null && node("新建歌单") == null && node("测试歌单 901") == null
                }
                scenario.onActivity { click(toggle) }
                await("Collapsed") { node("本机喜欢") == null && left == 86f }
                scenario.onActivity { wide = false }
                await("Compact tablet") { node(toggle) == null && node("音乐") != null }
                scenario.onActivity { click("音乐"); assertEquals(2, destination) }
            }
        } finally {
            monitor.removeLifecycleCallback(listener)
        }
    }
}

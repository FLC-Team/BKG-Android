package cn.flc.bk.player

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.inspector.WindowInspector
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import cn.flc.bk.player.QueueLibraryAction.*
import cn.flc.bk.recordingId
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Only synthetic rows and callbacks. Large type keeps artwork out of the composition. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class QueueLibraryDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun keyboardAndAccessibilityCommandsKeepTheChosenOccurrenceAndRetireStaleMenus() {
        val hash = "ba".repeat(16)
        val track = Track("kg:$hash:1:2", "同名", hash = hash, audioId = "1", albumId = "2")
        val first = track.copy(id = "${track.id}:entry:11", artist = "甲", fileId = "11")
        val second = track.copy(id = "${track.id}:entry:12", artist = "乙", fileId = "12")
        val songs = listOf(Track("fixture", "当前"), first, second)
        var state by mutableStateOf(PlaybackState(songs, 0, upcoming = listOf(second)))
        var info by mutableStateOf(QueueMembership(local = false))
        var active by mutableStateOf(true)
        var placement by mutableStateOf(QueuePlacement.Bottom)
        val received = mutableListOf<Pair<Int, QueueLibraryAction>>()
        var host: View? = null
        lateinit var mode: InputModeManager
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                mode = LocalInputModeManager.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth / 380f, constraints.maxHeight / 900f)
                    CompositionLocalProvider(
                        LocalDensity provides Density(density, 1.4f),
                        LocalPlayerMotion provides false, LocalQueueActive provides active,
                        LocalQueuePlacement provides placement
                    ) {
                        MaterialTheme {
                            QueueContent(state, { fail("Closed queue") }, Modifier.size(355.dp, 880.dp),
                                onClear = { fail("Cleared queue") },
                                membership = { if (it.recordingId == track.id) info else QueueMembership() },
                                onLibrary = { row, action ->
                                    assertSame(songs[row.index], row.song)
                                    received += row.index to action
                                    info = when (action) {
                                        LikeLocal -> info.copy(local = true)
                                        UnlikeLocal -> info.copy(local = false)
                                        LikeCloud -> info.copy(cloud = true)
                                        UnlikeCloud -> info.copy(cloud = false)
                                        else -> info
                                    }
                                    true
                                }) { _, action -> fail("Unexpected playback action $action") }
                        }
                    }
                }
            }
        }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
        fun button(label: String) = nodes().firstOrNull {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }
        fun rows(number: Int) = nodes().filter {
            it.config.getOrNull(SemanticsActions.OnClick)?.label == "播放第 $number 首 同名" &&
                it.boundsInRoot.height > 0f
        }
        fun custom(number: Int, label: String, fifo: Boolean = false): (() -> Boolean)? {
            val row = if (fifo) rows(number).firstOrNull() else rows(number).lastOrNull()
            return row?.config?.getOrNull(SemanticsActions.CustomActions)?.singleOrNull { it.label == label }?.action
        }
        fun menu(label: String) = WindowInspector.getGlobalWindowViews().asSequence()
            .filter { it.isShown && it.hasWindowFocus() }.flatMap { it.allViews }.filterIsInstance<RootForTest>()
            .flatMap { it.semanticsOwner.rootSemanticsNode.tree() }.firstOrNull {
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
        fun click(node: SemanticsNode?) {
            assertTrue(checkNotNull(node).config[SemanticsActions.OnClick].action?.invoke() == true)
        }
        fun filter() = nodes().firstOrNull { it.config.getOrNull(SemanticsActions.SetText) != null }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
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
                await("Expected FIFO preview and original third row") {
                    rows(3).size == 2 && custom(2, "加入本机喜欢") != null
                }
                scenario.onActivity { mode.requestInputMode(InputMode.Keyboard) }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    val row = rows(3).last()
                    assertEquals(false, row.config[SemanticsProperties.Selected])
                    assertTrue(row.config[SemanticsActions.RequestFocus].action?.invoke() == true)
                    val now = SystemClock.uptimeMillis()
                    for (event in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                        assertTrue(checkNotNull(host).dispatchKeyEvent(KeyEvent(
                            now, SystemClock.uptimeMillis(), event, KeyEvent.KEYCODE_F10, 0, KeyEvent.META_SHIFT_ON)))
                    }
                }
                await("Shift+F10 did not open the guest menu") { menu("加入本机喜欢") != null }
                scenario.onActivity {
                    assertNull(menu("加入我喜欢"))
                    assertNull(menu("添加到歌单"))
                    assertNotNull(menu("歌曲资料"))
                    val add = checkNotNull(menu("加入本机喜欢"))
                    click(add)
                    click(add)
                    assertEquals(listOf(2 to LikeLocal), received)
                }
                await("Different entries of the same recording did not update") {
                    custom(2, "取消本机喜欢") != null && custom(3, "取消本机喜欢", fifo = true) != null &&
                        menu("加入本机喜欢") == null
                }
                lateinit var stale: () -> Boolean
                scenario.onActivity {
                    stale = checkNotNull(custom(2, "取消本机喜欢"))
                    assertTrue(checkNotNull(custom(3, "取消本机喜欢", fifo = true)).invoke())
                    assertFalse(stale())
                    info = QueueMembership(false, false, allowAdd = true)
                }
                await("Independent cloud and local commands missing") {
                    custom(2, "加入本机喜欢") != null && custom(3, "加入我喜欢") != null
                }
                scenario.onActivity {
                    assertFalse(stale())
                    assertTrue(checkNotNull(custom(2, "加入我喜欢")).invoke())
                }
                await("Cloud membership did not propagate") {
                    custom(3, "从我喜欢移除") != null && custom(3, "加入本机喜欢") != null
                }
                scenario.onActivity {
                    stale = checkNotNull(custom(3, "添加到歌单"))
                    click(button("搜索队列"))
                }
                await("Missing search field") { filter() != null }
                scenario.onActivity {
                    assertTrue(checkNotNull(filter()).config[SemanticsActions.SetText].action?.invoke(
                        AnnotatedString("乙")) == true)
                }
                await("Filtered occurrence missing or renumbered") { rows(2).isEmpty() && rows(3).size == 1 }
                scenario.onActivity {
                    assertFalse(stale())
                    assertTrue(checkNotNull(custom(3, "添加到歌单")).invoke())
                    click(button("第 3 首 同名 更多操作"))
                }
                await("Account menu missing") { menu("添加到歌单") != null && menu("从我喜欢移除") != null }
                scenario.onActivity {
                    stale = checkNotNull(custom(3, "从我喜欢移除"))
                    placement = QueuePlacement.Pinned
                }
                await("Popup followed a cross-window move") {
                    menu("从我喜欢移除") == null && custom(3, "从我喜欢移除") != null
                }
                scenario.onActivity {
                    assertFalse(stale())
                    assertTrue(checkNotNull(custom(3, "从我喜欢移除")).invoke())
                    info = QueueMembership(reviewCloud = true, localUnavailable = true, allowAdd = true)
                }
                await("Review and retry commands missing") {
                    custom(3, "核对云端收藏") != null && custom(3, "重新读取本机喜欢") != null
                }
                scenario.onActivity {
                    assertNull(custom(3, "加入本机喜欢"))
                    assertNull(custom(3, "加入我喜欢"))
                    assertTrue(checkNotNull(custom(3, "核对云端收藏")).invoke())
                    assertTrue(checkNotNull(custom(3, "重新读取本机喜欢")).invoke())
                    stale = checkNotNull(custom(3, "添加到歌单"))
                    state = state.copy(queue = listOf(songs[0], second), upcoming = emptyList())
                }
                await("Replacement queue missing") { rows(3).isEmpty() && custom(2, "添加到歌单") != null }
                scenario.onActivity {
                    assertFalse(stale())
                    stale = checkNotNull(custom(2, "添加到歌单"))
                    active = false
                }
                await("Hidden panel still offers commands") {
                    rows(2).singleOrNull()?.config?.getOrNull(SemanticsProperties.Disabled) != null
                }
                scenario.onActivity {
                    assertFalse(stale())
                    assertNull(custom(2, "添加到歌单"))
                    assertSame(songs[0], state.current)
                    assertEquals(listOf(2 to LikeLocal, 2 to UnlikeLocal, 1 to LikeCloud, 2 to AddToPlaylist,
                        2 to UnlikeCloud, 2 to ReviewCloud, 2 to ReloadLocal), received)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            instrumentation.setInTouchMode(true)
        }
    }
}

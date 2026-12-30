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
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Render the real queue and popup with synthetic entries. Never start a player, write
 * history, or request metadata. A compact viewport omits the artwork composable.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class QueueTitleSearchDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @Test fun fifoMenuKeyboardAndFilteredActionsRetireWithoutPlayingOrRemovingRows() = exercise(share = false)

    @Test fun shareUsesTheChosenDuplicateAcrossFifoFilterAndPinnedQueueOnlyOnce() = exercise(share = true)

    /** Both commands run on the same queue and windows. Sharing records the exact
     * occurrence, without creating an Android share intent or leaving the host.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun exercise(share: Boolean) {
        val label = if (share) "分享歌曲信息" else FIND_PLAYER_TITLE
        val first = Track("kg:duplicate", if (share) "同名样本" else "普通样本", "甲")
        val second = first.copy(title = if (share) first.title else "插播样本", artist = "乙")
        val songs = listOf(Track("kg:playing", "暂停样本"), first, second, Track("cloud:4", "云端样本"))
        val original = PlaybackState(songs, 0, positionMs = 8_000, upcoming = listOf(second), queueRevision = 5)
        var frame by mutableStateOf(original)
        var live: PlaybackState? = original
        var placement by mutableStateOf(QueuePlacement.Bottom)
        var active by mutableStateOf(true)
        var rendered: PlaybackState? = null
        var renderedPlacement: QueuePlacement? = null
        var host: View? = null
        lateinit var mode: InputModeManager
        val received = mutableListOf<Pair<Int, String>>()
        val shared = mutableListOf<Pair<Int, Track>>()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                mode = LocalInputModeManager.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val screen = frame
                    val panel = placement
                    val scale = minOf(constraints.maxWidth / 380f, constraints.maxHeight / 900f)
                    CompositionLocalProvider(LocalDensity provides Density(scale, 1.4f),
                        LocalPlayerMotion provides false, LocalQueueActive provides active,
                        LocalQueuePlacement provides panel) {
                        MaterialTheme {
                            val shareAction: (QueueRow) -> Boolean = { row ->
                                screen.shareQueueSong(row, live) { song -> shared.add(row.index to song) }
                            }
                            QueueContent(screen, { fail("Unexpected close") }, Modifier.size(355.dp, 880.dp),
                                onClear = { fail("Unexpected clear") }, onFindTitle = { row ->
                                    screen.findQueueTitle(row, live) { query -> received.add(row.index to query) }
                                }, onShare = if (share) shareAction else null) { _, action ->
                                fail("Unexpected queue command: $action")
                            }
                            SideEffect { rendered = screen; renderedPlacement = panel }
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
            it.config.getOrNull(SemanticsActions.OnClick)?.label == "播放第 $number 首 ${songs[number - 1].title}" &&
                it.boundsInRoot.height > 0f
        }.sortedBy { it.boundsInRoot.top }
        fun custom(number: Int, fifo: Boolean = false): (() -> Boolean)? {
            val row = if (fifo) rows(number).firstOrNull() else rows(number).lastOrNull()
            return row?.config?.getOrNull(SemanticsActions.CustomActions)
                ?.singleOrNull { it.label == label }?.action
        }
        fun windowNodes() = WindowInspector.getGlobalWindowViews().asSequence()
            .filter { it.isShown && it.hasWindowFocus() }.flatMap { it.allViews }.filterIsInstance<RootForTest>()
            .flatMap { it.semanticsOwner.rootSemanticsNode.tree() }
        fun popup(item: String) = windowNodes().firstOrNull {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == item } == true &&
                it.config.getOrNull(SemanticsActions.OnClick) != null
        }?.config?.getOrNull(SemanticsActions.OnClick)?.action
        fun click(node: SemanticsNode?) {
            assertTrue(checkNotNull(node).config[SemanticsActions.OnClick].action?.invoke() == true)
        }
        fun filter() = nodes().firstOrNull { it.config.getOrNull(SemanticsActions.SetText)?.action != null }
        val runner = InstrumentationRegistry.getInstrumentation()
        runner.setInTouchMode(true)
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, test: () -> Boolean) {
                    val until = SystemClock.uptimeMillis() + 6000
                    do {
                        var ready = false
                        scenario.onActivity { ready = rendered == frame && renderedPlacement == placement && test() }
                        if (ready) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < until)
                    fail(label)
                }
                fun focused() = host?.hasWindowFocus() == true
                await("Expected the FIFO preview, original occurrences and the blocked row") {
                    focused() && rows(3).size == 2 && rows(4).isNotEmpty() && custom(2) != null
                }
                if (share) {
                    scenario.onActivity {
                        assertNull(custom(4))
                        click(button("第 4 首 云端样本 更多操作"))
                    }
                    await("Missing cloud row menu") { popup("播放第 4 首") != null }
                    scenario.onActivity {
                        assertFalse("Cloud title must not be shared", windowNodes().any {
                            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
                        })
                        click(windowNodes().firstOrNull {
                            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("关闭菜单") == true &&
                                it.config.getOrNull(SemanticsActions.OnClick) != null
                        })
                    }
                    await("Queue focus after cloud menu") { focused() && custom(3, fifo = true) != null }
                }
                scenario.onActivity {
                    assertNull(custom(4))
                    assertTrue(checkNotNull(custom(3, fifo = true))())
                    mode.requestInputMode(InputMode.Keyboard)
                }
                await("Keyboard input unavailable") { focused() && mode.inputMode == InputMode.Keyboard }
                scenario.onActivity {
                    val row = rows(2).single()
                    assertTrue(row.config[SemanticsActions.RequestFocus].action?.invoke() == true)
                    val down = SystemClock.uptimeMillis()
                    for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                        assertTrue(checkNotNull(host).dispatchKeyEvent(KeyEvent(down, SystemClock.uptimeMillis(),
                            action, KeyEvent.KEYCODE_F10, 0, KeyEvent.META_SHIFT_ON)))
                    }
                }
                await("Missing keyboard command $label") { popup(label) != null }
                scenario.onActivity {
                    val activate = checkNotNull(popup(label))
                    activate()
                    activate()
                    if (share) {
                        assertEquals(listOf(2 to second, 1 to first), shared)
                        assertSame(second, shared.first().second)
                        assertSame(first, shared.last().second)
                        assertTrue(received.isEmpty())
                    } else assertEquals(listOf(2 to second.title, 1 to first.title), received)
                }
                lateinit var stale: () -> Boolean
                await("Queue focus did not return") { focused() && custom(3) != null }
                scenario.onActivity {
                    stale = checkNotNull(custom(3, fifo = true))
                    click(button("搜索队列"))
                    assertFalse(stale())
                }
                await("Missing filter") { filter()?.config?.getOrNull(SemanticsProperties.Focused) == true }
                // Accessibility can set text without focusing the field. Deliberately keep
                // keyboard focus on a row that will disappear with the first character.
                scenario.onActivity {
                    assertTrue(rows(2).single().config[SemanticsActions.RequestFocus].action?.invoke() == true)
                }
                await("Missing keyboard focus on the unfiltered row") {
                    rows(2).singleOrNull()?.config?.getOrNull(SemanticsProperties.Focused) == true
                }
                scenario.onActivity {
                    val field = checkNotNull(filter())
                    assertTrue(field.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("乙")) == true)
                }
                await("Filtered occurrence missing or input lost focus") {
                    rows(2).isEmpty() && rows(3).size == 1 && focused() &&
                        filter()?.config?.getOrNull(SemanticsProperties.Focused) == true
                }
                scenario.onActivity {
                    assertFalse(stale())
                    stale = checkNotNull(custom(3))
                    live = null
                    assertFalse(stale())
                    if (share) {
                        live = frame.copy(upcoming = listOf(first))
                        assertFalse(stale())
                        live = frame.copy(queueRevision = 7)
                        assertFalse(stale())
                    }
                    live = frame
                    assertTrue(stale())
                    click(button("第 3 首 ${second.title} 更多操作"))
                }
                await("Filtered menu did not open") { popup(label) != null }
                lateinit var popupAction: () -> Boolean
                scenario.onActivity {
                    popupAction = checkNotNull(popup(label))
                    frame = original.copy(queueRevision = 7)
                    live = frame
                }
                await("Retired popup is still active") { focused() && popup(label) == null }
                scenario.onActivity {
                    popupAction()
                    assertFalse(stale())
                    stale = checkNotNull(custom(3))
                    placement = QueuePlacement.Pinned
                }
                await("Missing command in pinned queue") { custom(3) != null && focused() }
                scenario.onActivity {
                    assertFalse(stale())
                    stale = checkNotNull(custom(3))
                    if (share) {
                        assertEquals(3, shared.size)
                        assertTrue(stale())
                    }
                    active = false
                }
                await("Hidden queue kept its actions") { custom(3) == null }
                scenario.onActivity {
                    assertFalse(stale())
                    if (share) {
                        assertEquals(listOf(2 to second, 1 to first, 2 to second, 2 to second), shared)
                        assertTrue(received.isEmpty())
                    } else assertEquals(listOf(2 to second.title, 1 to first.title, 2 to second.title), received)
                    assertEquals(original.copy(queueRevision = 7), live)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
            runner.setInTouchMode(true)
        }
    }
}

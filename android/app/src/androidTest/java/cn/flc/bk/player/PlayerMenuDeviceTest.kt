package cn.flc.bk.player

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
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

/** Synthetic UI only. No real recordings, external shares, player commands or library writes. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class PlayerMenuDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
    private fun SemanticsNode.hasText(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true

    private fun popup(label: String) = WindowInspector.getGlobalWindowViews().asSequence()
        .filter { it.isShown && it.hasWindowFocus() }.flatMap { it.allViews }.filterIsInstance<RootForTest>()
        .flatMap { it.semanticsOwner.rootSemanticsNode.tree() }.firstOrNull {
            it.hasText(label) && it.config.getOrNull(SemanticsActions.OnClick) != null
        }

    private fun mouse(view: View, node: SemanticsNode, button: Int) {
        val point = node.boundsInRoot.center
        val start = SystemClock.uptimeMillis()
        val mouse = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val coord = MotionEvent.PointerCoords().apply { x = point.x; y = point.y; size = 1f }
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val down = action == MotionEvent.ACTION_DOWN
            coord.pressure = if (down) 1f else 0f
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, 1, arrayOf(mouse), arrayOf(coord),
                0, if (down) button else 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }

    @Test fun capsuleSongActionsFollowConfirmedRecordingAndPermissions() = checkSongActions(full = false)

    @Test fun fullPlayerSongActionsFollowConfirmedRecordingAndPermissions() = checkSongActions(full = true)

    /** Exercise both menu entry points with local sinks, including stale callbacks fired
     * before the next composition and after another sheet has taken over the window.
     */
    private fun checkSongActions(full: Boolean) {
        val details = "歌曲资料"
        val share = "分享歌曲信息"
        val add = "添加到歌单"
        val labels = listOf(details, share, add)
        // Empty artwork on an otherwise valid recording would trigger a catalogue lookup.
        // A nonblank, invalid address is discarded locally by the artwork store.
        fun recording(hash: String) = Track("kg:$hash::", "合成曲目", "甲", artwork = "fixture-no-art", hash = hash)
        val first = recording("a".repeat(32))
        val second = recording("b".repeat(32))
        val cloud = first.copy(id = "cloud:fixture", cloudAudioId = "1")
        val initial = PlaybackState(listOf(first, second, cloud), 0, playbackTurn = 51)
        val next = initial.copy(currentIndex = 1, playbackTurn = 52)
        var state by mutableStateOf(initial)
        var writable by mutableStateOf(true)
        var rendered: PlayerMenu? = null
        var renderedWritable = false
        var host: View? = null
        val events = mutableListOf<Pair<String, Track>>()
        val onAdd: (Track) -> Unit = { events += add to it }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val scale = minOf(constraints.maxWidth / 362f, constraints.maxHeight / 450f)
                    val shown = state
                    val editable = writable
                    val actions = remember(editable) {
                        PlayerSongActions(onDetails = { events += details to it }, onShare = { events += share to it },
                            onAdd = if (editable) onAdd else null)
                    }
                    CompositionLocalProvider(LocalDensity provides Density(scale), LocalPlayerMotion provides false,
                        LocalPlayerSongActions provides actions) {
                        MaterialTheme {
                            val menu = remember(shown) {
                                PlayerMenu(PlayerMenuTarget(shown), true, null, { state },
                                    { fail("Cycle") }, { fail("Mode") }, null)
                            }
                            DisposableEffect(menu) { onDispose { menu.retire() } }
                            Box(Modifier.width(360.dp)) {
                                if (full) {
                                    val lyrics = remember(menu) { PlayerLyricTools(menu::current) }
                                    PlayerHeaderTools(menu, true, { fail("Settings") }, null, null, lyrics,
                                        cover = true, reveal = { fail("Lyrics") }, versions = { fail("Versions") })
                                } else PlaybackCapsule(shown, { fail("Expand") }, { fail("Queue") }, null, menu)
                            }
                            SideEffect { rendered = menu; renderedWritable = editable }
                        }
                    }
                }
            }
        }
        fun opener(): (() -> Boolean)? {
            val nodes = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
            return if (full) nodes.singleOrNull {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("播放设置") == true &&
                    SemanticsProperties.Disabled !in it.config
            }?.config?.getOrNull(SemanticsActions.OnClick)?.action
            else nodes.singleOrNull {
                it.config.getOrNull(SemanticsActions.OnClick)?.label == "展开播放器"
            }?.config?.getOrNull(SemanticsActions.OnLongClick)?.action
        }
        fun click(label: String): () -> Boolean {
            val item = checkNotNull(popup(label)) { "Missing $label" }
            assertFalse(label, SemanticsProperties.Disabled in item.config)
            return item.config[SemanticsActions.OnClick].action!!
        }
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, match: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 6000
                    do {
                        var ok = false
                        scenario.onActivity { ok = match() }
                        if (ok) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < end)
                    fail("$label full=$full writable=$writable events=$events")
                }
                fun open(expected: List<String>) {
                    await("Player ready") {
                        host?.hasWindowFocus() == true && rendered?.current() == true &&
                            rendered?.token == null && renderedWritable == writable && opener() != null
                    }
                    scenario.onActivity { assertTrue(checkNotNull(opener())()) }
                    await("Playback menu") { popup("列表循环") != null }
                    scenario.onActivity {
                        assertEquals(expected, labels.filter { popup(it) != null })
                        expected.forEach { click(it) }
                    }
                }
                for ((index, label) in labels.withIndex()) {
                    open(labels)
                    scenario.onActivity {
                        val execute = click(label)
                        assertTrue(execute())
                        execute()
                        assertEquals(labels.take(index + 1).map { it to first }, events)
                        assertNull(rendered?.token)
                    }
                }
                open(labels)
                lateinit var stale: () -> Boolean
                scenario.onActivity {
                    stale = click(add)
                    state = next
                    stale()
                    assertEquals(3, events.size)
                    writable = false
                }
                open(listOf(details, share))
                scenario.onActivity {
                    stale()
                    assertTrue(click(share)())
                    assertEquals(labels.map { it to first } + (share to second), events)
                    state = next.copy(currentIndex = 2, playbackTurn = 53)
                    writable = true
                }
                open(listOf(details))
                scenario.onActivity {
                    assertTrue(click(details)())
                    assertEquals(details to cloud, events.last())
                }
                for (unconfirmed in listOf(initial.copy(pending = second), initial.copy(failed = second),
                    initial.copy(playbackTurn = 0))) {
                    scenario.onActivity { state = unconfirmed }
                    open(emptyList())
                    scenario.onActivity { checkNotNull(rendered).dismiss() }
                }
                scenario.onActivity { assertEquals(5, events.size) }
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun compactAndWideCapsulesKeepFavoritesAndModeCommandsOnTheirOriginalRow() {
        val first = Track("fixture-a", "同名曲目 · 窗口宽度测试", "甲")
        val next = Track("fixture-b", first.title, "乙")
        val original = PlaybackState(listOf(first, next), 0, playbackTurn = 11)
        var state by mutableStateOf(original)
        var liked by mutableStateOf(false)
        var width by mutableIntStateOf(240)
        var renderedWidth = 0
        var enabled by mutableStateOf(true)
        val events = mutableListOf<String>()
        var host: View? = null
        lateinit var activeMenu: PlayerMenu
        var scale = 1f
        lateinit var input: InputModeManager
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                input = LocalInputModeManager.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    scale = minOf(constraints.maxWidth / (width + 2f), constraints.maxHeight / 450f)
                    CompositionLocalProvider(LocalDensity provides Density(scale, if (width == 240) 1.8f else 1f),
                        LocalPlayerMotion provides false) {
                        MaterialTheme {
                            val menu = remember(state, liked, enabled) {
                                PlayerMenu(PlayerMenuTarget(state), enabled, liked, { state },
                                    { events += "cycle" }, { events += it.label }) { track, before ->
                                    events += "${track.id}:$before"
                                    liked = !before
                                }
                            }
                            DisposableEffect(menu) {
                                activeMenu = menu
                                onDispose { menu.retire() }
                            }
                            val frameWidth = width
                            Box(Modifier.width(frameWidth.dp)) {
                                PlaybackCapsule(state, { events += "expand" }, { events += "queue" }, null, menu,
                                    phone = frameWidth < 600)
                                SideEffect { renderedWidth = frameWidth }
                            }
                        }
                    }
                }
            }
        }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
        fun capsule() = nodes().singleOrNull {
            it.config.getOrNull(SemanticsActions.OnClick)?.label == "展开播放器"
        }
        fun button(label: String) = nodes().singleOrNull {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }
        fun titleBounds() = (host as RootForTest).semanticsOwner.unmergedRootSemanticsNode.tree()
            .first { it.hasText(first.title) }.boundsInRoot
        fun checkRow(vararg labels: String) {
            val title = titleBounds()
            val minimum = when (width) { 240 -> 46; 360 -> 72; else -> 90 }
            assertTrue("Missing title at $width dp ($title)", title.width >= minimum * scale - 1f)
            val buttons = labels.map {
                val box = checkNotNull(button(it)) { "Missing $it at $width dp" }.boundsInRoot
                assertTrue("$it $box at $width dp", box.width >= 48 * scale - 1 && box.height >= 48 * scale - 1)
                assertFalse("Title overlaps $it", title.overlaps(box))
                box
            }
            for (i in buttons.indices) for (j in 0 until i) assertFalse(buttons[i].overlaps(buttons[j]))
        }
        fun press(node: SemanticsNode?) = checkNotNull(node).config[SemanticsActions.OnClick].action!!
        val runner = InstrumentationRegistry.getInstrumentation()
        runner.setInTouchMode(true)
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, match: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 6000
                    do {
                        var ok = false
                        scenario.onActivity { ok = match() }
                        if (ok) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < end)
                    fail("$label width=$width events=$events")
                }
                await("Narrow player") { host?.hasWindowFocus() == true && button("播放队列") != null }
                scenario.onActivity {
                    checkRow("播放", "播放队列")
                    assertNull(button("更多播放操作"))
                    val root = checkNotNull(capsule())
                    assertTrue(root.config[SemanticsActions.CustomActions].any { it.label == "更多播放操作" })
                    assertTrue(root.config[SemanticsActions.OnLongClick].action!!.invoke())
                }
                await("Favorite action") { popup("喜欢") != null }
                scenario.onActivity {
                    assertTrue(checkNotNull(popup("列表循环")).config[SemanticsProperties.Selected])
                    assertTrue(press(popup("喜欢"))())
                    width = 360
                }
                await("Phone controls") { renderedWidth == 360 && host?.hasWindowFocus() == true && capsule() != null }
                scenario.onActivity {
                    assertEquals(listOf("fixture-a:false"), events)
                    checkRow("播放", "播放队列")
                    assertNull(button("更多播放操作"))
                    assertNull(button("下一首"))
                    width = 392
                }
                await("Readable title at 392 dp") { renderedWidth == 392 && titleBounds().width >= 90 * scale - 1f }
                scenario.onActivity {
                    checkRow("播放", "播放队列")
                    assertNull(button("更多播放操作"))
                    assertNull(button("下一首"))
                    assertNull(button("取消喜欢"))
                    assertTrue(checkNotNull(capsule()).config[SemanticsActions.OnLongClick].action!!.invoke())
                }
                await("Remove favorite action") { popup("取消喜欢") != null }
                lateinit var stale: () -> Boolean
                scenario.onActivity {
                    stale = press(popup("取消喜欢"))
                    state = original.copy(pending = next)
                }
                await("Pending label and fresh menu anchor") {
                    activeMenu.target.pending == next && host?.hasWindowFocus() == true &&
                        capsule() != null && popup("取消喜欢") == null &&
                        (host as RootForTest).semanticsOwner.unmergedRootSemanticsNode.tree().any { it.hasText("正在准备…") }
                }
                scenario.onActivity {
                    stale()
                    assertEquals(listOf("fixture-a:false"), events)
                    assertTrue(checkNotNull(capsule()).config[SemanticsActions.OnLongClick].action!!.invoke())
                    assertNotNull("Pending track should still allow mode selection", activeMenu.token)
                }
                await("New menu") { popup("单曲循环") != null }
                scenario.onActivity {
                    assertTrue(SemanticsProperties.Disabled in checkNotNull(popup("取消喜欢")).config)
                    assertTrue(press(popup("单曲循环"))())
                    state = original.copy(mode = PlayMode.SINGLE)
                    width = 840
                }
                val cycle = "单曲循环，切换模式"
                await("Tablet controls") { host?.hasWindowFocus() == true && button(cycle) != null }
                scenario.onActivity {
                    checkRow("取消喜欢", cycle, "选择播放模式", "上一首", "播放", "下一首", "播放队列")
                    mouse(checkNotNull(host), checkNotNull(button(cycle)), MotionEvent.BUTTON_PRIMARY)
                }
                await("Primary click cycles only") { events.last() == "cycle" }
                scenario.onActivity {
                    mouse(checkNotNull(host), checkNotNull(button(cycle)), MotionEvent.BUTTON_SECONDARY)
                }
                await("Right click opens mode selection") { popup("随机播放") != null }
                scenario.onActivity {
                    assertTrue(checkNotNull(popup("单曲循环")).config[SemanticsProperties.Selected])
                    assertTrue(press(popup("随机播放"))())
                }
                await("Selection returns to player") { host?.hasWindowFocus() == true }
                scenario.onActivity { input.requestInputMode(InputMode.Keyboard) }
                runner.waitForIdleSync()
                scenario.onActivity {
                    val node = checkNotNull(button(cycle))
                    assertEquals("选择播放模式", node.config[SemanticsActions.OnLongClick].label)
                    assertTrue(node.config[SemanticsActions.RequestFocus].action!!.invoke())
                    val time = SystemClock.uptimeMillis()
                    for (event in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                        assertTrue(checkNotNull(host).dispatchKeyEvent(KeyEvent(
                            time, SystemClock.uptimeMillis(), event, KeyEvent.KEYCODE_F10, 0, KeyEvent.META_SHIFT_ON)))
                    }
                }
                await("Keyboard mode selection") { popup("列表循环") != null }
                scenario.onActivity {
                    stale = press(popup("列表循环"))
                    enabled = false
                }
                await("Hidden controls retire the menu") { popup("列表循环") == null }
                scenario.onActivity {
                    stale()
                    enabled = true
                }
                await("Visible heart") {
                    host?.hasWindowFocus() == true && button("取消喜欢")?.let { SemanticsProperties.Disabled !in it.config } == true
                }
                scenario.onActivity {
                    assertTrue(press(button("取消喜欢"))())
                    assertEquals(listOf("fixture-a:false", "单曲循环", "cycle", "随机播放", "fixture-a:true"), events)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
            runner.setInTouchMode(true)
        }
    }
}

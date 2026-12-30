package cn.flc.bk.player

import android.os.SystemClock
import android.view.View
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Render the capsule and full-player header actions with no identifiers, URIs or
 * artwork to resolve. Keep both the playback feed and the search sink in this test.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class PlayerTitleSearchDeviceTest {
    private data class Frame(val width: Int, val full: Boolean, val state: PlaybackState)
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
    private fun popup(label: String) = WindowInspector.getGlobalWindowViews().asSequence()
        .filter { it.isShown && it.hasWindowFocus() }.flatMap { it.allViews }.filterIsInstance<RootForTest>()
        .flatMap { it.semanticsOwner.rootSemanticsNode.tree() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true &&
                node.config.getOrNull(SemanticsActions.OnClick) != null
        }

    @Test fun directAndOverflowActionsPreserveExpansionDetailsAndRejectStaleSearches() {
        val first = Track("kg:fixture", "合成样本", "甲")
        val next = first.copy(id = "kg:other", artist = "乙")
        val confirmed = PlaybackState(listOf(first, next), 0, playbackTurn = 23)
        var live: PlaybackState? = confirmed
        var frame by mutableStateOf(Frame(240, false, confirmed))
        var rendered: Frame? = null
        var host: View? = null
        var density = 1f
        val events = mutableListOf<String>()
        val submit: (String) -> Unit = { events += it }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val screen = frame
                    val width = screen.width
                    val font = if (width == 240) 1.8f else 1f
                    density = minOf(constraints.maxWidth / (width + 4f), constraints.maxHeight / 440f)
                    CompositionLocalProvider(LocalDensity provides Density(density, font),
                        LocalPlayerMotion provides false) {
                        MaterialTheme {
                            val state = screen.state
                            val menu = remember(state, screen.full) {
                                PlayerMenu(PlayerMenuTarget(state), true, false, { live },
                                    { fail("Cycle") }, { fail("Mode") }, { _, _ -> fail("Favorite") })
                            }
                            DisposableEffect(menu) { onDispose { menu.retire() } }
                            Column(Modifier.width(width.dp)) {
                                if (screen.full) {
                                    val layout = PlayerLayout(width.toFloat(), 720f, font, false)
                                    val lyrics = remember(menu) { PlayerLyricTools(menu::current) }
                                    Row {
                                        PlayerHeaderTools(menu, true, { events += "settings" }, submit, null, lyrics,
                                            cover = true, reveal = { events += "reveal" }, versions = { events += "versions" })
                                    }
                                    PlayerSongLabel(state, checkNotNull(state.current), layout, null,
                                        information = { events += "details" }, live = { checkNotNull(live) })
                                } else PlaybackCapsule(state, { events += "expand" },
                                    { fail("Queue") }, null, menu, submit, phone = width < 600)
                            }
                            SideEffect { rendered = screen }
                        }
                    }
                }
            }
        }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
        fun button(label: String) = nodes().singleOrNull {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }
        fun gearReady() = button("播放设置")?.let { SemanticsProperties.Disabled !in it.config } == true
        fun action(label: String) = nodes().singleOrNull {
            it.config.getOrNull(SemanticsActions.OnClick)?.label == label
        }
        fun click(node: SemanticsNode?) =
            checkNotNull(node).config[SemanticsActions.OnClick].action!!
        fun custom() = action("展开播放器")?.config?.getOrNull(SemanticsActions.CustomActions)
            ?.singleOrNull { it.label == FIND_PLAYER_TITLE }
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
                    fail("$label at ${frame.width}, full=${frame.full}, events=$events")
                }
                fun ready(label: String, match: () -> Boolean) = await(label) {
                    rendered == frame && host?.hasWindowFocus() == true && match()
                }
                ready("Narrow custom action") { custom() != null }
                scenario.onActivity {
                    assertTrue(click(action("展开播放器"))())
                    assertTrue(checkNotNull(custom()).action())
                    assertEquals(listOf("expand", first.title), events)
                    frame = Frame(392, false, confirmed)
                }
                ready("Phone long press") { action("展开播放器") != null }
                scenario.onActivity {
                    assertNull(button(FIND_PLAYER_TITLE))
                    assertNull(button("更多播放操作"))
                    assertNull(button("下一首"))
                    assertTrue(checkNotNull(action("展开播放器")).config[SemanticsActions.OnLongClick].action!!.invoke())
                }
                await("Search and favorite") { popup(FIND_PLAYER_TITLE) != null && popup("喜欢") != null }
                scenario.onActivity {
                    val search = click(popup(FIND_PLAYER_TITLE))
                    live = confirmed.copy(positionMs = 4600)
                    search()
                    search()
                    assertEquals(listOf("expand", first.title, first.title), events)
                    frame = Frame(850, false, confirmed)
                }
                ready("Tablet button") { button(FIND_PLAYER_TITLE) != null }
                scenario.onActivity {
                    val direct = checkNotNull(button(FIND_PLAYER_TITLE))
                    val bounds = direct.boundsInRoot
                    assertTrue(bounds.width >= 48 * density - 1 && bounds.height >= 48 * density - 1)
                    assertFalse(bounds.overlaps(checkNotNull(button("喜欢")).boundsInRoot))
                    val search = click(direct)
                    search()
                    live = confirmed.copy(currentIndex = 1, playbackTurn = 24)
                    search()
                    live = null
                    search()
                    assertEquals(3, events.count { it == first.title })
                    live = confirmed
                    frame = Frame(240, true, confirmed)
                }
                ready("Small header") { gearReady() }
                scenario.onActivity {
                    assertNull(button(FIND_PLAYER_TITLE))
                    click(button("播放设置"))()
                }
                await("Header tools") {
                    listOf(FIND_PLAYER_TITLE, "歌词版本", "校准", "歌词设置", "播放控件设置").all { popup(it) != null }
                }
                lateinit var obsolete: () -> Boolean
                scenario.onActivity {
                    obsolete = click(popup("歌词版本"))
                    click(popup(FIND_PLAYER_TITLE))()
                    assertEquals(4, events.count { it == first.title })
                    frame = Frame(392, true, confirmed)
                }
                // The popup returns focus to the activity before the title's callback
                // has recomposed. A disabled semantics node still carries an OnClick label.
                ready("Full player") {
                    gearReady() && action("歌曲资料")?.let {
                        SemanticsProperties.Disabled !in it.config
                    } == true
                }
                scenario.onActivity {
                    val gear = checkNotNull(button("播放设置"))
                    assertTrue(gear.boundsInRoot.height >= 48 * density - 1 && gear.boundsInRoot.width >= 48 * density - 1)
                    assertNull(button(FIND_PLAYER_TITLE))
                    assertTrue(click(action("歌曲资料"))())
                    assertEquals("details", events.last())
                    assertTrue(click(gear)())
                }
                await("Full player search in settings") { popup(FIND_PLAYER_TITLE) != null }
                scenario.onActivity {
                    assertTrue(click(popup(FIND_PLAYER_TITLE))())
                    assertEquals(listOf("details", first.title), events.takeLast(2))
                    frame = Frame(850, true, confirmed)
                }
                ready("Tablet header") { gearReady() }
                scenario.onActivity {
                    assertNull(button(FIND_PLAYER_TITLE))
                    assertTrue(click(button("播放设置"))())
                }
                await("Wide gear") {
                    popup("歌词版本") != null && popup("播放控件设置") != null && popup(FIND_PLAYER_TITLE) != null
                }
                scenario.onActivity {
                    obsolete()
                    val pick = click(popup("歌词版本"))
                    pick()
                    pick()
                    assertEquals(1, events.count { it == "versions" })
                    assertFalse("The picker must not mount lyrics", "reveal" in events)
                }
                ready("Gear after opening picker") { gearReady() }
                scenario.onActivity { click(button("播放设置"))() }
                await("Cover editor") { popup("校准") != null }
                scenario.onActivity {
                    val adjust = click(popup("校准"))
                    live = confirmed.copy(playbackTurn = confirmed.playbackTurn + 1)
                    adjust()
                    assertFalse("Stale calibration opened for a replay", "reveal" in events)
                    val preparing = confirmed.copy(pending = next)
                    live = preparing
                    frame = Frame(392, true, preparing)
                }
                ready("Preparing") { gearReady() && button(FIND_PLAYER_TITLE) == null }
                scenario.onActivity { click(button("播放设置"))() }
                await("No search while preparing") { popup("播放控件设置") != null && popup(FIND_PLAYER_TITLE) == null }
                scenario.onActivity {
                    val privateSong = confirmed.copy(queue = listOf(first.copy(title = "content://private/item")))
                    live = privateSong
                    frame = Frame(850, false, privateSong)
                }
                ready("Private title") { action("展开播放器") != null && custom() == null && button(FIND_PLAYER_TITLE) == null }
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }
}

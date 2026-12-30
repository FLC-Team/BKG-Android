package cn.flc.bk

import android.animation.ValueAnimator
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/** Inject a synthetic current occurrence. No playback, catalogue identifiers, files or account writes. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class SongJumpDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
    private fun SemanticsNode.matches(label: String) =
        config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
            config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
    private fun SemanticsNode.focused() = config.getOrNull(SemanticsProperties.Focused) == true

    private fun tap(view: View, bounds: Rect) {
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, bounds.center.x, bounds.center.y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }

    @Test fun floatingLocatorAndDoubleTapAnimateLongJumpsWithoutReservingListSpace() {
        assumeTrue(ValueAnimator.areAnimatorsEnabled())
        lateinit var list: LazyListState
        lateinit var view: View
        var count by mutableIntStateOf(102)
        var current by mutableIntStateOf(-1)
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val listener = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                view = LocalView.current
                list = rememberLazyListState()
                val navigation = remember(current) {
                    SongListNavigation(current, if (current < 0) null else "row${current + 2}")
                }
                CompositionLocalProvider(LocalDensity provides Density(1f),
                    LocalDesktopStyle provides DesktopStyle(transitionMs = 600)) {
                    Column(Modifier.requiredSize(300.dp, 408.dp)) {
                        MusicBackBar({}, {}, favorites = true, top = rememberSongTop(list))
                        Box(Modifier.requiredSize(300.dp, 360.dp)) {
                            SongTable(list, 100, navigation) { _, _, _ ->
                                items(count, key = { "row$it" }) { Spacer(Modifier.height(56.dp)) }
                            }
                        }
                    }
                }
            }
        }
        val runner = InstrumentationRegistry.getInstrumentation()
        fun node(label: String) = (view as RootForTest).semanticsOwner.rootSemanticsNode.tree()
            .firstOrNull { it.matches(label) }
        fun await(label: String, ready: () -> Boolean) {
            val limit = SystemClock.elapsedRealtime() + 4_000
            do {
                var done = false
                runner.runOnMainSync { done = view.hasWindowFocus() && ready() }
                if (done) return
                SystemClock.sleep(12)
            } while (SystemClock.elapsedRealtime() < limit)
            fail(label)
        }
        monitor.addLifecycleCallback(listener)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                await("Scrollable without a current song") { list.canScrollForward && node("定位当前歌曲") == null }
                runner.runOnMainSync { current = 88 }
                await("Visible scale-in frame") { (node("定位当前歌曲")?.boundsInRoot?.width ?: 0f) in 37f..46f }
                await("Full button") { (node("定位当前歌曲")?.boundsInRoot?.width ?: 0f) >= 47.9f }
                fun touch(label: String) = runner.runOnMainSync { tap(view, checkNotNull(node(label)).boundsInRoot) }
                touch("定位当前歌曲")
                await("Locating scrolls through intermediate frames") {
                    list.isScrollInProgress && list.firstVisibleItemIndex in 1..85
                }
                await("Measured target centred") {
                    val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 90 }
                    row != null && !list.isScrollInProgress && abs(row.offset + 28 - 168) <= 1
                }
                touch("我喜欢")
                SystemClock.sleep(400)
                runner.runOnMainSync {
                    assertFalse(list.isScrollInProgress)
                    assertTrue(list.firstVisibleItemIndex > 80)
                    assertNull(node("回到顶部"))
                }
                touch("我喜欢")
                SystemClock.sleep(75)
                touch("我喜欢")
                await("Double tap animates back") { list.isScrollInProgress && list.firstVisibleItemIndex in 1..85 }
                await("Full header restored") { !list.canScrollBackward && !list.isScrollInProgress }
                runner.runOnMainSync { current = -1 }
                await("Exit removes the action") { node("定位当前歌曲") == null }
                runner.runOnMainSync { current = 0 }
                await("Locate active on the long list") { node("定位当前歌曲") != null }
                runner.runOnMainSync { list.requestScrollToItem(101) }
                await("Long result at end") { !list.canScrollForward && list.canScrollBackward }
                // Six 56px slots + two 12px insets exactly fill this 360px pane.
                // The retained current song must not keep its own scrollable gap alive.
                runner.runOnMainSync { count = 6 }
                await("No floating action or extra space on an exact fit") {
                    list.layoutInfo.totalItemsCount == 6 && !list.canScrollForward && !list.canScrollBackward &&
                        node("定位当前歌曲") == null && node("回到顶部") == null
                }
            }
        } finally {
            monitor.removeLifecycleCallback(listener)
        }
    }

    @Test fun jumpsKeepSelectionAndFocusOnExactOccurrenceAndLeaveTheLastMenuTappable() {
        val guest = runBlocking { withTimeout(5000) { Catalog.active.filterNotNull().first() } }
        assumeTrue(guest.login == null)
        val tracks = (1..1001).map { n ->
            Track("kg:fixture:entry:$n", "相同标题", "样本", fileId = n.toString())
        }
        val playback = MutableStateFlow(PlaybackState(queue = tracks, currentIndex = 680))
        val selected = mutableStateOf(setOf(tracks.first().id))
        val input = SongListInput(mutableStateOf(""), selected)
        lateinit var list: LazyListState
        lateinit var view: View
        var width by mutableIntStateOf(260)
        var density = 1f
        var pane = Rect.Zero
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                list = rememberLazyListState()
                view = LocalView.current
                val model = viewModel<BrowseModel>()
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    density = minOf(constraints.maxWidth / 680f, constraints.maxHeight / 480f)
                    CompositionLocalProvider(LocalDensity provides Density(density, if (width == 360) 1f else 1.65f),
                        LocalLayoutDirection provides if (width == 660) LayoutDirection.Rtl else LayoutDirection.Ltr,
                        LocalWindowMotion provides false) {
                        MaterialTheme {
                            Box(Modifier.size(width.dp, 420.dp)
                                .onGloballyPositioned { pane = it.boundsInRoot() }) {
                                SongList(model, tracks, emptyList(), {}, "guest:fixture-jump", list,
                                    header = { Text("列表标题") }, source = input, playback = playback)
                            }
                        }
                    }
                }
            }
        }
        fun rows() = (view as RootForTest).semanticsOwner.rootSemanticsNode.tree()
        fun node(label: String) = rows().firstOrNull { it.matches(label) }
        fun menu() = WindowInspector.getGlobalWindowViews().asSequence().filter { it.isShown && it.hasWindowFocus() }
            .flatMap { it.allViews }.filterIsInstance<RootForTest>().flatMap { it.semanticsOwner.rootSemanticsNode.tree() }
            .firstOrNull { it.matches("多选") && it.config.getOrNull(SemanticsActions.OnClick) != null }
        fun enter() {
            for (event in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                (view as RootForTest).sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(KeyEvent(event, KeyEvent.KEYCODE_ENTER)))
            }
        }
        fun checkLayout() {
            assertNull(node("回到顶部"))
            assertNull(node("返回列表标题"))
            val locate = checkNotNull(node("定位当前歌曲")).boundsInRoot
            val actions = rows().filter { it.matches("更多操作") && !it.boundsInRoot.isEmpty }
            assertTrue(actions.isNotEmpty())
            if (list.canScrollForward || width == 660)
                assertEquals("Physical right, including RTL", pane.right - 8 * density, locate.right, 2f)
            assertEquals("Lower inset", pane.bottom - 8 * density, locate.bottom, 2f)
            assertTrue("Full touch target", locate.width >= 48 * density - 1 && locate.height >= 48 * density - 1)
            assertTrue("Button outside pane", pane.contains(locate.center))
            val viewport = rows().single { it.config.contains(SemanticsActions.ScrollToIndex) }.boundsInRoot
            assertEquals("List fills the viewport", pane.bottom, viewport.bottom, 1f)
            assertEquals("No blank footer", list.layoutInfo.beforeContentPadding, list.layoutInfo.afterContentPadding)
            if (width < 420) {
                assertEquals("No reserved column", pane.right - 8 * density,
                    actions.maxOf { it.boundsInRoot.right }, 2f)
                assertTrue("Rows continue behind the overlay", actions.any { it.boundsInRoot.bottom > locate.top })
            }
            if (!list.canScrollForward) {
                assertTrue("Both final menus can be reached",
                    actions.sortedBy { it.boundsInRoot.top }.takeLast(2).all { !it.boundsInRoot.overlaps(locate) })
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(message: String, test: () -> Boolean) {
                    val end = SystemClock.elapsedRealtime() + 6_000L
                    do {
                        var done = false
                        scenario.onActivity { done = pane.width > 0 && test() }
                        if (done) return
                        SystemClock.sleep(30)
                    } while (SystemClock.elapsedRealtime() < end)
                    fail(message)
                }
                fun keyboardJump(label: String) {
                    scenario.onActivity {
                        assertTrue(node(label)?.config?.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke() == true)
                    }
                    await("Button keyboard focus $label") { node(label)?.focused() == true }
                    scenario.onActivity { enter() }
                }
                await("Phone") { node("定位当前歌曲") != null && node("回到顶部") == null }
                keyboardJump("定位当前歌曲")
                await("Exact occurrence receives focus") {
                    node("当前曲目，第 681 首")?.focused() == true && node("回到顶部") == null && !list.isScrollInProgress
                }
                scenario.onActivity {
                    checkLayout()
                    val info = list.layoutInfo
                    val row = info.visibleItemsInfo.single { it.key == tracks[680].id }
                    assertTrue(abs(row.offset * 2 + row.size - info.viewportStartOffset - info.viewportEndOffset) <= 2)
                    assertEquals(setOf(tracks.first().id), selected.value)
                    enter()
                }
                await("Enter toggles only the focused occurrence") {
                    selected.value == setOf(tracks.first().id, tracks[680].id)
                }
                keyboardJump("已选 2 首")
                await("Focus follows the header") {
                    !list.canScrollBackward && node("回到顶部") == null &&
                        rows().any { item -> item.focused() && item.tree().any { it.matches("列表标题") } }
                }
                scenario.onActivity {
                    playback.value = playback.value.copy(currentIndex = tracks.lastIndex)
                    list.requestScrollToItem(tracks.lastIndex + 2)
                }
                await("Phone list end") {
                    node("当前曲目，第 1001 首") != null && !list.canScrollForward &&
                        (node("定位当前歌曲")?.boundsInRoot?.right ?: pane.right) < pane.right - 48 * density
                }
                scenario.onActivity {
                    checkLayout()
                    width = 360
                    list.requestScrollToItem(682)
                }
                await("Phone with track numbers") {
                    abs(pane.width - 360 * density) <= 1 && list.canScrollForward &&
                        list.layoutInfo.visibleItemsInfo.any { it.index == 682 }
                }
                scenario.onActivity {
                    checkLayout()
                    width = 660
                    list.requestScrollToItem(0)
                }
                await("Wide RTL") { pane.width > 600 * density && node("定位当前歌曲") != null }
                keyboardJump("定位当前歌曲")
                await("Last occurrence") { node("当前曲目，第 1001 首")?.focused() == true && !list.canScrollForward }
                scenario.onActivity {
                    checkLayout()
                    val last = checkNotNull(node("当前曲目，第 1001 首")).boundsInRoot
                    val more = rows().single { it.matches("更多操作") && last.contains(it.boundsInRoot.center) }
                    val target = more.boundsInRoot
                    assertTrue("Last action $target measured as ${more.size} at density=$density, row=$last, pane=$pane",
                        target.height >= 48 * density - 1 && target.width >= 48 * density - 1)
                    tap(view, more.boundsInRoot)
                }
                await("Last menu opens on touch") { menu() != null }
                scenario.onActivity { assertTrue(menu()?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true) }
                await("Menu selects only the last occurrence") {
                    selected.value == setOf(tracks.first().id, tracks[680].id, tracks.last().id)
                }
                scenario.onActivity { input.changeFilter("不存在的词") }
                await("No stale navigation after filtering") {
                    node("没有匹配的歌曲") != null && node("定位当前歌曲") == null && node("回到顶部") == null &&
                        selected.value.isEmpty()
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            instrumentation.setInTouchMode(true)
        }
    }
}

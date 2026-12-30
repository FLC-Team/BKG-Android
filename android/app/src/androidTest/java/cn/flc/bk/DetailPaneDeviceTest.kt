package cn.flc.bk

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.activity.BackEventCompat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.*
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.LocalPlayerMotion
import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/** Real movable content, drawer grip, search session and back dispatcher. All data is synthetic. */
@RunWith(AndroidJUnit4::class)
class DetailPaneDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @Test fun resizeAndBackKeepOneDetailAndRestoreTheSearchSource() {
        val owner = Any()
        val draft = TextFieldValue("合成检索", TextRange(1, 3))
        var open by mutableStateOf(false)
        var queue by mutableStateOf(false)
        var selecting by mutableStateOf(false)
        var width by mutableIntStateOf(960)
        var rail by mutableIntStateOf(86)
        var fold by mutableStateOf(false)
        var rtl by mutableStateOf(false)
        var motion by mutableStateOf(false)
        var searches = 0
        var reads = 0
        var released = 0
        var opened = 0
        var popCount = 0
        var settledAt = -1
        var selectionEnabled = false
        var selectionBackCount = 0
        var sourceState: LazyListState? = null
        var detailState: LazyListState? = null
        fun position(list: LazyListState?) = list?.run { firstVisibleItemIndex to firstVisibleItemScrollOffset }
        var text: TextFieldValue? = null
        var detail: LayoutCoordinates? = null
        var slot: LayoutCoordinates? = null
        var drawn: DetailPlacement? = null
        var scale = 1f
        var host: View? = null
        fun back() { popCount++; open = false }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                host = LocalView.current
                val scope = rememberCoroutineScope()
                val session = remember {
                    SearchSession(scope, { true }, {}, { _, _, page ->
                        searches++
                        Results(List(200) { Track("fixture:$it", "来源 $it") }, total = 200, page = page)
                    }, { emptyList() }, { "" }, { emptyList() })
                }
                LaunchedEffect(session) {
                    session.submit(draft.text)
                    session.edit(draft)
                }
                val sourceList = rememberLazyListState(37, 9)
                SideEffect { sourceState = sourceList }
                val details = remember {
                    movableContentOf<() -> Unit> { close ->
                        val list = rememberLazyListState(23, 7)
                        LaunchedEffect(Unit) { reads++ }
                        DisposableEffect(Unit) { onDispose { released++; detail = null } }
                        val selectionActive = selecting && LocalSelectionBackEnabled.current
                        BackHandler(enabled = selectionActive) {
                            selectionBackCount++
                            selecting = false
                        }
                        // Run after BackHandler's SideEffect. The callback changes selecting
                        // synchronously, but the dispatcher still routes to it until this commit.
                        SideEffect { selectionEnabled = selectionActive; detailState = list }
                        Column(Modifier.fillMaxSize().onGloballyPositioned { detail = it }) {
                            TextButton(close) { Text("返回来源") }
                            LazyColumn(state = list) {
                                items(200) { Text("详情 $it", Modifier.height(50.dp)) }
                            }
                        }
                    }
                }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    scale = minOf(constraints.maxWidth / 1260f, constraints.maxHeight / 560f)
                    val placement = detailPlacement(width.dp, fold, queue, open)
                    CompositionLocalProvider(LocalDensity provides Density(scale, 1.35f),
                        LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                        LocalPlayerMotion provides motion, LocalSelectionBackEnabled provides !queue) {
                        MaterialTheme {
                            Row(Modifier.size(width.dp, 520.dp)) {
                                Spacer(Modifier.width(rail.dp))
                                DetailPane(Modifier.weight(1f).fillMaxHeight().onGloballyPositioned { slot = it },
                                    placement, owner.takeIf { open }, !queue, ::back, details, sourceList) {
                                    DisposableEffect(session) {
                                        session.attach()
                                        onDispose { session.detach() }
                                    }
                                    val currentText = session.draft
                                    SideEffect { text = currentText }
                                    Column {
                                        // The real search field is a keyboard stop before the first partial row.
                                        Text(session.draft.text, Modifier.focusable())
                                        if (session.result.count > 0) LazyColumn(state = sourceList) {
                                            items(session.result.count) { n ->
                                                Text("来源 $n", Modifier.fillMaxWidth().height(50.dp)
                                                    .clickable { opened++; open = true })
                                            }
                                        }
                                    }
                                }
                                if (open) Box(if (placement == DetailPlacement.Fold) Modifier.weight(1f) else Modifier.size(0.dp)) {
                                    if (placement == DetailPlacement.Fold) details(::back)
                                }
                            }
                            BackHandler(queue) { queue = false }
                            SideEffect { drawn = placement }
                            if (!open) {
                                val revision = popCount
                                // Do not count the transitional frame before focus is reassigned.
                                LaunchedEffect(revision) {
                                    repeat(4) { withFrameNanos { } }
                                    settledAt = revision
                                }
                            }
                        }
                    }
                }
            }
        }
        fun node(label: String) = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree()?.firstOrNull {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
        }
        fun placed() = detail?.takeIf { it.isAttached }
        fun expectedDrawer(): Boolean {
            val panel = placed() ?: return false
            val body = slot?.takeIf { it.isAttached } ?: return false
            val inset = panel.positionInRoot().x - body.positionInRoot().x
            return drawn == DetailPlacement.Drawer &&
                abs(panel.size.width - detailDrawerWidth((body.size.width / scale).dp).value * scale) <= 1 &&
                abs(inset - (if (rtl) 0 else body.size.width - panel.size.width)) < 2f
        }
        fun gesture(start: Offset, dx: Float = 0f, cancel: Boolean = false) {
            val time = SystemClock.uptimeMillis()
            fun send(action: Int, delta: Float) {
                val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, start.x + delta, start.y, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try { checkNotNull(host).dispatchTouchEvent(event) } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN, 0f)
            if (dx != 0f) send(MotionEvent.ACTION_MOVE, dx)
            send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, dx)
        }
        val runner = InstrumentationRegistry.getInstrumentation()
        runner.setInTouchMode(false)
        runner.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, test: () -> Boolean) {
                    val until = SystemClock.elapsedRealtime() + 6000L
                    do {
                        var ok = false
                        scenario.onActivity { ok = test() }
                        if (ok) return
                        SystemClock.sleep(30)
                    } while (SystemClock.elapsedRealtime() < until)
                    fail("$label placement=$drawn calls=$reads/$searches open=$open pops=$popCount selected=$selecting " +
                        "selectionEnabled=$selectionEnabled selectionBackCount=$selectionBackCount " +
                        "position=${position(sourceState)}/${position(detailState)}")
                }
                fun restored() = !open && settledAt == popCount && drawn == DetailPlacement.Source && text == draft &&
                    position(sourceState) == (37 to 9) && node("来源 37") != null
                fun show() {
                    scenario.onActivity {
                        assertEquals("Opening #${opened + 1} source position", 37 to 9, position(sourceState))
                        assertTrue(node("来源 37")?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
                    }
                    await("Side drawer") { expectedDrawer() && node("来源 37") == null && node("详情 23") != null }
                }
                await("Search source") { restored() && host?.hasWindowFocus() == true }
                show()
                scenario.onActivity { width = 840; rail = 194 }
                await("Expanded rail") { expectedDrawer() && placed()!!.size.width <= 421 * scale + 1 }
                for ((dp, mode) in listOf(839 to DetailPlacement.Page, 1200 to DetailPlacement.Split,
                    1199 to DetailPlacement.Drawer, 960 to DetailPlacement.Fold, 960 to DetailPlacement.Drawer)) {
                    scenario.onActivity { width = dp; fold = mode == DetailPlacement.Fold }
                    await("Reparent at $dp to $mode") {
                        drawn == mode && (mode != DetailPlacement.Drawer || expectedDrawer()) &&
                            node("详情 23") != null && (node("来源 37") != null) == mode.sourceVisible
                    }
                }
                scenario.onActivity {
                    assertEquals(1, reads)
                    assertEquals(0, released)
                    assertEquals(1, searches)
                    assertEquals(23 to 7, position(detailState))
                    assertNotNull(it.detailEscape)
                    selecting = true
                    queue = true
                }
                await("Queue masks detail") { node("返回来源") == null }
                scenario.onActivity { assertNull(it.detailEscape) }
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                await("Dismiss queue first") { !queue && open && selecting && selectionEnabled && node("返回来源") != null }
                runner.waitForIdleSync()
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                await("Cancel selection before dismissing") { !selecting && !selectionEnabled && selectionBackCount == 1 && open }
                runner.waitForIdleSync()
                scenario.onActivity {
                    assertTrue(node("返回来源")?.config?.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke() == true)
                }
                await("Keyboard focus") { host?.hasWindowFocus() == true &&
                    node("返回来源")?.config?.getOrNull(SemanticsProperties.Focused) == true }
                scenario.onActivity { activity ->
                    assertNotNull(activity.detailEscape)
                    assertTrue("Expected an active Back callback", activity.onBackPressedDispatcher.hasEnabledCallbacks())
                    for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                        assertTrue("Escape requires a focused activity", activity.hasWindowFocus())
                        assertTrue("Activity must consume Escape action=$action", activity.window.callback.dispatchKeyEvent(
                            KeyEvent(action, KeyEvent.KEYCODE_ESCAPE)))
                    }
                    assertEquals("No stale selection callback", 1, selectionBackCount)
                }
                await("Escape restores draft and exact scroll") { restored() && popCount == 1 }
                scenario.onActivity { assertNull(it.detailEscape) }
                scenario.onActivity { rtl = true }
                show()
                scenario.onActivity {
                    val panel = checkNotNull(placed())
                    val grip = panel.positionInRoot() + Offset(panel.size.width / 2f, -12f * scale)
                    gesture(grip, 90f * scale)
                    gesture(grip, -90f * scale, cancel = true)
                    assertEquals(1, popCount)
                    gesture(grip, -90f * scale)
                }
                await("RTL grip closes towards the end") { restored() && popCount == 2 }
                scenario.onActivity { rtl = false; motion = true }
                show()
                fun event(amount: Float) = BackEventCompat(10f, 38f, amount, BackEventCompat.EDGE_LEFT)
                scenario.onActivity {
                    it.onBackPressedDispatcher.dispatchOnBackStarted(event(0f))
                    it.onBackPressedDispatcher.dispatchOnBackProgressed(event(.6f))
                }
                await("Predictive back follows the gesture") { !expectedDrawer() && open }
                scenario.onActivity { it.onBackPressedDispatcher.dispatchOnBackCancelled() }
                await("Cancelled back returns to the open slot") { expectedDrawer() && open }
                scenario.onActivity {
                    val body = checkNotNull(slot)
                    gesture(body.positionInRoot() + Offset(48f * scale, 100f * scale))
                }
                await("Scrim dismisses without tapping the list") { restored() && popCount == 3 }
                scenario.onActivity {
                    assertEquals(3, opened)
                    assertEquals(1, searches)
                    assertEquals(3, reads)
                    assertEquals(3, released)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            runner.setInTouchMode(true)
        }
    }
}

package cn.flc.bk

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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
import cn.flc.bk.player.LocalPlayerMotion
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.CollectionInfo

@RunWith(AndroidJUnit4::class)
class SearchResultsDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
    private fun SemanticsNode.contains(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true

    /** Reflow the production card list without network images or a real search history. */
    @Test fun cardOccurrenceSurvivesResizeTabAbsenceAndLargeType() {
        val cards = List(50) { CollectionInfo((it / 2 + 1).toString(), "结果 $it", "") }
        val result = Results(cards = cards, total = 54, page = 1, received = 51,
            searchCaptions = List(50) { "署名 $it" })
        val position = SearchPosition()
        var root: RootForTest? = null
        var size by mutableIntStateOf(340)
        var away by mutableStateOf(false)
        var selected: CollectionInfo? = null
        var retried = 0
        var rail by mutableIntStateOf(86)
        var opened by mutableStateOf<CollectionInfo?>(null)
        var closed = 0
        var settled = ""
        var deepOffset = 0
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                val host = LocalView.current as RootForTest
                SideEffect { root = host }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val tablet = size >= 840
                    val scale = minOf(constraints.maxWidth / (if (tablet) 950f else 750f), constraints.maxHeight / 680f)
                    SideEffect { deepOffset = (scale * 140).toInt() }
                    CompositionLocalProvider(LocalDensity provides Density(scale, if (size < 300) 1.5f else 1f)) {
                        MaterialTheme {
                            Column(Modifier.size(size.dp, 640.dp)) {
                                if (tablet) {
                                    val owner = opened
                                    val placement = detailPlacement(size.dp, false, false, owner != null)
                                    val stageId = "$rail/$placement"
                                    LaunchedEffect(stageId) {
                                        // The pane hands focus and scroll back two frames after closing.
                                        repeat(4) { withFrameNanos { } }
                                        settled = stageId
                                    }
                                    CompositionLocalProvider(LocalPlayerMotion provides false) {
                                        Row(Modifier.fillMaxSize()) {
                                            Spacer(Modifier.width(rail.dp))
                                            DetailPane(Modifier.weight(1f).fillMaxHeight(), placement, owner, true,
                                                back = { closed++; opened = null },
                                                details = { close -> TextButton(close) { Text("收起详情") } },
                                                sourceList = position.list, searchPosition = position) {
                                                Box(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                                                    SearchCards(Kind.ALBUM, result, position, { fail("unexpected page") }) {
                                                        opened = it
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } else if (away) {
                                    SearchRefreshError { retried++ }
                                    SearchMatch("匹配标记", "标记")
                                } else SearchCards(Kind.ALBUM, result, position, { fail("unexpected page") }) {
                                    selected = it
                                }
                            }
                        }
                    }
                }
            }
        }
        fun node(label: String) = root?.semanticsOwner?.rootSemanticsNode?.tree()?.firstOrNull { it.contains(label) }
        fun click(label: String) {
            assertTrue(label, node(label)?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val limit = SystemClock.elapsedRealtime() + 5_000
                    do {
                        var ok = false
                        scenario.onActivity { ok = condition() }
                        if (ok) return
                        SystemClock.sleep(30)
                    } while (SystemClock.elapsedRealtime() < limit)
                    fail("$label at row ${position.list.firstVisibleItemIndex}, " +
                        "offset=${position.list.firstVisibleItemScrollOffset}, settled=$settled")
                }
                await("two columns") {
                    node("署名 1") != null && node("结果 1")?.boundsInRoot?.top == node("结果 0")?.boundsInRoot?.top
                }
                scenario.onActivity { position.list.requestScrollToItem(8, 5) }
                await("eighth row") { position.list.firstVisibleItemIndex == 8 && node("署名 14") != null }
                scenario.onActivity { size = 690 }
                await("four columns") { position.list.firstVisibleItemIndex == 4 && node("署名 15") != null }
                scenario.onActivity {
                    click("结果 15")
                    assertSame(cards[15], selected)
                    away = true
                }
                await("refresh and hint") { node("匹配标记") != null && node("重试刷新") != null }
                scenario.onActivity {
                    click("重试刷新")
                    assertEquals(1, retried)
                    size = 275
                    away = false
                }
                await("one column after return") { position.list.firstVisibleItemIndex == 15 && node("署名 14") != null }
                scenario.onActivity { size = 340 }
                await("back to two") { position.list.firstVisibleItemIndex == 8 && node("结果 14") != null }
                scenario.onActivity {
                    assertEquals(5, position.list.firstVisibleItemScrollOffset)
                    position.reset()
                }
                await("successful refresh") { position.list.firstVisibleItemIndex == 0 && node("署名 0") != null }
                // A 925dp window holds five cards per row with the narrow rail and four
                // with the expanded one. Both 20 and 21 deliberately share an album ID.
                scenario.onActivity { size = 925 }
                await("tablet five columns") {
                    settled == "86/Source" && node("结果 4") != null &&
                        node("结果 4")?.boundsInRoot?.top == node("结果 0")?.boundsInRoot?.top
                }
                scenario.onActivity { position.list.requestScrollToItem(5, 5) }
                await("original card occurrence") {
                    position.list.firstVisibleItemIndex == 5 && position.list.firstVisibleItemScrollOffset == 5 &&
                        node("结果 20") != null && node("结果 21") != null
                }
                scenario.onActivity {
                    click("结果 21")
                    assertSame(cards[21], opened)
                }
                await("drawer hides source") {
                    settled == "86/Drawer" && node("收起详情") != null && node("结果 20") == null
                }
                scenario.onActivity { rail = 194 }
                await("rail expands behind drawer") { settled == "194/Drawer" && node("收起详情") != null }
                scenario.onActivity { click("收起详情") }
                await("drawer restores occurrence in four columns") {
                    settled == "194/Source" && closed == 1 && node("收起详情") == null &&
                        position.list.firstVisibleItemIndex == 6 && position.list.firstVisibleItemScrollOffset == 5 &&
                        node("结果 20") != null && node("署名 21") != null &&
                        node("结果 20")?.boundsInRoot?.top == node("结果 23")?.boundsInRoot?.top
                }
                scenario.onActivity { position.list.requestScrollToItem(6, deepOffset) }
                await("scrolled into a tall cover") { position.list.firstVisibleItemScrollOffset == deepOffset }
                scenario.onActivity { size = 275 }
                await("short row does not consume the anchor") {
                    position.list.firstVisibleItemIndex == 21 && node("署名 20") != null
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}

package cn.flc.bk

import android.animation.ValueAnimator
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.QueueLibraryAction
import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The actual lazy table, clock and heart drawing modifier, without a browser or any media. */
@RunWith(AndroidJUnit4::class)
class SongMotionDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @Test fun visibleOccurrencesOnlyScrollCancellationControlsAndReducedMotion() {
        assumeTrue(ValueAnimator.areAnimatorsEnabled())
        val rows = (1..1001).map { Track("fixture:$it", "合成第 $it 行") }
        val input = SongListInput(mutableStateOf(""), mutableStateOf(emptySet()))
        var descending by mutableStateOf(false)
        var motion by mutableStateOf(true)
        var active by mutableStateOf(true)
        val add = SongFavorites.Heart(false, QueueLibraryAction.LikeLocal)
        val remove = SongFavorites.Heart(true, QueueLibraryAction.UnlikeLocal)
        var heart by mutableStateOf(add)
        var ink = false
        var heartDraws = 0
        var sawFade = false
        var iconSize = 0
        var selected: Track? = null
        var focused = false
        var root: RootForTest? = null
        lateinit var list: LazyListState
        lateinit var animation: State<SongReveal?>
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val listener = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                val host = LocalView.current as RootForTest
                val hasFocus = LocalWindowInfo.current.isWindowFocused
                val position = rememberLazyListState()
                val navigation = remember { SongListNavigation(-1, null) }
                val order = if (descending) SongOrder.Descending else SongOrder.Ascending
                val query = input.filter.value
                val shown = remember(order, query) {
                    order.arrange(rows).map { it.value }.filter { it.title.contains(query) }
                }
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalWindowMotion provides motion,
                    LocalSelectionBackEnabled provides active,
                    LocalDesktopStyle provides DesktopStyle(transitionMs = 800)) {
                    MaterialTheme {
                        val reveal = rememberSongReveal(position, input, order, query, false, shown)
                        val effect = Modifier.favoriteInk(rows.first(), false, heart)
                        SideEffect {
                            root = host
                            list = position
                            animation = reveal
                            focused = hasFocus
                            ink = effect !== Modifier
                        }
                        Column(Modifier.size(320.dp, 340.dp)) {
                            PageIcon(Icons.Default.Favorite, null,
                                effect.onGloballyPositioned { iconSize = it.size.width }.drawWithContent {
                                    if (effect !== Modifier) heartDraws++
                                    drawContent()
                                })
                            SongTable(position, shown.size, navigation) { _, _, _ ->
                                item { Text("合成列表") }
                                item { Text("合成筛选") }
                                itemsIndexed(shown, key = { _, row -> row.id }) { index, row ->
                                    val modifier = Modifier.songReveal(reveal.value, index + 2)
                                    Text(row.title, modifier.fillMaxWidth().height(54.dp).clickable { selected = row })
                                }
                            }
                        }
                    }
                }
            }
        }
        fun row(name: String) = root?.semanticsOwner?.rootSemanticsNode?.tree()?.firstOrNull {
            it.config.getOrNull(SemanticsProperties.Text)?.any { label -> label.text == name } == true
        }
        monitor.addLifecycleCallback(listener)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                // ActivityScenario.onActivity may wait for the entire animation to go idle.
                // Sample on the UI thread while it is drawing and propagate failures to JUnit.
                val runner = InstrumentationRegistry.getInstrumentation()
                fun onMain(block: () -> Unit) {
                    var result: Result<Unit>? = null
                    runner.runOnMainSync { result = runCatching(block) }
                    checkNotNull(result).getOrThrow()
                }
                fun await(label: String, check: () -> Boolean) {
                    val end = SystemClock.elapsedRealtime() + 5_000
                    do {
                        var done = false
                        onMain { done = check() }
                        if (done) return
                        SystemClock.sleep(12)
                    } while (SystemClock.elapsedRealtime() < end)
                    fail("$label focused=$focused ink=$ink icon=$iconSize draws=$heartDraws sawFade=$sawFade")
                }
                await("Initial list") { focused && row(rows.first().title) != null && iconSize == 18 }
                onMain {
                    assertNull(animation.value)
                    assertFalse(ink)
                    descending = true
                    heart = remove
                }
                await("Visible list and confirmed heart animate") {
                    val alpha = animation.value?.opacity ?: 1f
                    if (alpha > .48f && alpha < 1f) sawFade = true
                    row(rows.last().title) != null && ink && heartDraws > 0 && alpha > .48f && alpha < 1f
                }
                onMain {
                    val fade = checkNotNull(animation.value)
                    assertSame(Modifier, Modifier.songReveal(fade, 1))
                    assertNotSame(Modifier, Modifier.songReveal(fade, 2))
                    assertSame(Modifier, Modifier.songReveal(fade, 800))
                    assertEquals(18, iconSize)
                    val top = checkNotNull(row(rows.last().title))
                    assertTrue(top.config[SemanticsActions.OnClick].action!!.invoke())
                    assertSame(rows.last(), selected)
                    list.requestScrollToItem(713, 3)
                }
                await("Jump interrupts fade") { list.firstVisibleItemIndex == 713 && animation.value == null }
                onMain {
                    assertEquals(3, list.firstVisibleItemScrollOffset)
                    list.requestScrollToItem(0)
                }
                await("Back at the header") { list.firstVisibleItemIndex == 0 && row(rows.last().title) != null }
                onMain { input.changeFilter("第 99") }
                await("Filtering starts a new transition") { row(rows[998].title) != null && animation.value != null }
                onMain { motion = false }
                await("Reduced motion interrupts active frames") { animation.value == null && !ink }
                onMain {
                    descending = false
                    heart = add
                }
                await("Resting list and ink") { row(rows[98].title) != null && animation.value == null && !ink }
                onMain {
                    active = false
                    motion = true
                    input.clearFilters()
                    heart = remove
                }
                await("Inactive list stays static") { row(rows.first().title) != null && animation.value == null && !ink }
                onMain { active = true }
                onMain { assertNull(animation.value); assertFalse(ink) }
            }
        } finally {
            monitor.removeLifecycleCallback(listener)
        }
    }
}

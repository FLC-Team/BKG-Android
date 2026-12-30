package cn.flc.bk

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.LocalPlayerMotion
import cn.flc.bk.player.Track
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.CollectionInfo

/** Drive the real detail trail, tabs and song list. Cancel the test browser's reads
 * before opening any page and supply only synthetic rows, never an account or artwork.
 */
@RunWith(AndroidJUnit4::class)
class ListeningRankDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
    private fun SemanticsNode.hasText(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true

    @Test fun weekToAllAndBackRestoresRowsAndExitsInOneTap() = exercise(startWeek = true)

    @Test fun allToWeekAndBackRestoresRowsAndExitsWithSystemBack() = exercise(startWeek = false)

    private fun exercise(startWeek: Boolean) {
        val guest = runBlocking { withTimeout(5000) { Catalog.active.filterNotNull().first() } }
        assumeTrue(guest.login == null)
        val week = Sheet(Kind.LISTEN, CollectionInfo("week", "最近一周", ""))
        val all = Sheet(Kind.LISTEN, CollectionInfo("all", "全部时间", ""))
        val initial = if (startWeek) week else all
        val other = if (startWeek) all else week
        val rows = mapOf(
            "week" to listOf(Track("sample:week", "本周合成甲")),
            "all" to listOf(Track("sample:all-1", "总榜合成乙"), Track("sample:all-2", "总榜合成丙"))
        )
        val width = if (startWeek) 336 else 800
        val source = "合成音乐库"
        var root: RootForTest? = null
        lateinit var model: BrowseModel
        lateinit var host: MainActivity
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                val browser = viewModel<BrowseModel>(key = "offline-listening-rank")
                val view = LocalView.current as RootForTest
                SideEffect {
                    host = activity
                    model = browser
                    root = view
                }
                val page = browser.catalogPage
                BackHandler(page != null) { browser.backSheet() }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val scale = minOf(constraints.maxWidth / (width + 2f), constraints.maxHeight / 820f)
                    CompositionLocalProvider(LocalDensity provides Density(scale), LocalWindowMotion provides false,
                        LocalPlayerMotion provides false) {
                        MaterialTheme {
                            Box(Modifier.size(width.dp, 810.dp)) {
                                if (page == null) Text(source)
                                else key(page) {
                                    DetailPage(browser, page.sheet, emptyList(), { fail("Unexpected search") }) {
                                        if (browser.catalogPage === page) browser.backSheet()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        val runner = InstrumentationRegistry.getInstrumentation()
        // A paused request deliberately keeps the loading indicator animating.
        // Poll the committed semantics without waiting for the entire UI to go idle.
        fun <T> main(block: () -> T): T {
            var outcome: Result<T>? = null
            runner.runOnMainSync { outcome = runCatching(block) }
            return checkNotNull(outcome).getOrThrow()
        }
        fun nodes() = root?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
        fun tab(sheet: Sheet) = nodes().singleOrNull {
            it.hasText(sheet.item.title) && it.config.getOrNull(SemanticsProperties.Role) == Role.Tab
        }
        fun press(sheet: Sheet) = checkNotNull(tab(sheet)).config[SemanticsActions.OnClick].action!!
        fun await(label: String, condition: () -> Boolean) {
            val until = SystemClock.elapsedRealtime() + 6000
            do {
                if (main { root != null && condition() }) return
                SystemClock.sleep(25)
            } while (SystemClock.elapsedRealtime() < until)
            fail(label)
        }
        fun assertSource() = await("Back should exit the ranking in one step") {
            model.sheet == null && nodes().any { it.hasText(source) } && tab(week) == null && tab(all) == null
        }
        fun provide(sheet: Sheet) {
            assertEquals(sheet.item.id, model.sheet?.item?.id)
            assertTrue(model.detail.loading)
            assertEquals(0, model.detail.count)
            val tracks = rows.getValue(sheet.item.id)
            model.detail = Results(tracks = tracks, total = tracks.size, page = 1)
        }
        fun show(sheet: Sheet, loading: Boolean = false) = await("Wrong range or rows for ${sheet.item.id}, loading=$loading") {
            val expected = if (loading) emptyList() else rows.getValue(sheet.item.id)
            val tree = nodes()
            model.sheet?.item?.id == sheet.item.id && model.detail.loading == loading &&
                model.detail.tracks == expected && listOf(week, all).all { period ->
                    tab(period)?.config?.getOrNull(SemanticsProperties.Selected) == (period == sheet)
                } && rows.values.flatten().all { track ->
                    tree.any { it.hasText(track.title) } == (track in expected)
                }
        }
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                assertSource()
                main {
                    assertSame(guest, Catalog.active.value)
                    model.viewModelScope.cancel()
                    assertFalse(model.viewModelScope.isActive)
                    model.open(initial)
                    provide(initial)
                }
                show(initial)
                main {
                    val page = model.catalogPage
                    assertTrue(press(initial)())
                    assertSame(page, model.catalogPage)
                    assertFalse(model.detail.loading)
                    assertTrue(press(other)())
                }
                show(other, loading = true)
                main { provide(other) }
                show(other)
                main { assertTrue(press(initial)()) }
                show(initial)
                // The opposite range is cached too. Do not supply either list twice.
                main { assertTrue(press(other)()) }
                show(other)
                val stale = main {
                    val old = press(initial)
                    if (startWeek) {
                        val back = nodes().single {
                            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("返回") == true
                        }
                        assertTrue(back.config[SemanticsActions.OnClick].action!!.invoke())
                    } else host.onBackPressedDispatcher.onBackPressed()
                    old
                }
                assertSource()
                main {
                    model.open(other)
                    provide(other)
                }
                show(other)
                main {
                    val visit = model.catalogPage
                    stale()
                    assertSame(visit, model.catalogPage)
                    assertFalse(model.detail.loading)
                }
                show(other)
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }
}

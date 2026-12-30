package cn.flc.bk

import android.net.ConnectivityManager
import android.provider.Settings
import android.view.inspector.WindowInspector
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.SilentPair
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in only on an offline disposable guest emulator. Leave the real MainActivity,
 * search session, Room history and restored paused queue in the loop throughout.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class PlayerSearchNavigationDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var guest: ActiveScope
    private lateinit var initial: PlaybackState
    private var keyboard = false

    private fun offline() {
        check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(app.getSystemService(ConnectivityManager::class.java)!!.activeNetwork == null)
    }

    private fun unchanged() {
        offline()
        check(guest.isCurrentSession() && Playback.restoredScope.value?.matches(guest.owner, null) == true)
        val state = Playback.state.value
        check(!state.playing && !state.playWhenReady && !state.sessionActive && !Playback.waitingForService())
        check(state.queue == initial.queue && state.currentIndex == initial.currentIndex &&
            state.queueRevision == initial.queueRevision && state.playbackTurn == initial.playbackTurn &&
            state.positionMs == initial.positionMs && state.seekRevision == initial.seekRevision &&
            state.mode == initial.mode && state.upcoming == initial.upcoming &&
            state.pending == null && state.failed == null && !state.changingQuality)
    }

    private fun SemanticsNode.tree(): Sequence<SemanticsNode> =
        sequenceOf(this) + children.asSequence().flatMap { it.tree() }

    private fun SemanticsNode.has(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
            config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
            config.getOrNull(SemanticsActions.OnClick)?.label == label

    private fun SemanticsNode.tab(label: String) = has(label) &&
        config.getOrNull(SemanticsProperties.Role) == Role.Tab

    private fun SemanticsNode.selected(label: String) = tab(label) &&
        config.getOrNull(SemanticsProperties.Selected) == true

    private fun List<SemanticsNode>.button(label: String) = singleOrNull {
        it.has(label) && !it.config.contains(SemanticsProperties.Disabled) &&
            it.config.getOrNull(SemanticsActions.OnClick)?.action != null
    }

    private fun List<SemanticsNode>.noPlayerOverlay() = none {
        it.config.getOrNull(SemanticsProperties.PaneTitle) in listOf("全屏播放器", "播放队列") ||
            it.has("收起播放器") || it.has("关闭队列")
    }

    private fun SemanticsNode.click() = assertTrue(config[SemanticsActions.OnClick].action!!.invoke())

    /** Read the focused popup or activity window, never the obscured capsule behind it. */
    private suspend fun await(label: String, ready: List<SemanticsNode>.() -> Boolean): List<SemanticsNode> {
        var result: List<SemanticsNode>? = null
        withTimeoutOrNull(10_000) {
            while (result == null) {
                unchanged()
                val nodes = WindowInspector.getGlobalWindowViews().asSequence()
                    .filter { it.isShown && it.hasWindowFocus() }.flatMap { it.allViews }
                    .filterIsInstance<RootForTest>().flatMap { it.semanticsOwner.rootSemanticsNode.tree() }
                    .filterNot { it.boundsInRoot.isEmpty }.toList()
                if (nodes.ready()) result = nodes else delay(40)
            }
        }
        return checkNotNull(result) { "Player search timed out at $label" }
    }

    private suspend fun browser() = await("return to music") {
        (any { it.selected("我的音乐") } || any { it.selected("我的") } && any { it.has("返回我的") }) &&
            any { it.selected("本地") } && noPlayerOverlay() && button("展开播放器") != null &&
            none { it.has("搜索歌曲、歌手、专辑、歌单或歌词") }
    }

    private suspend fun findAction(full: Boolean): SemanticsNode {
        val label = "查找同名歌曲"
        val menu = if (full) "播放设置" else "更多播放操作"
        val controls = await(if (full) "full player" else "capsule") {
            val shown = if (full) any { it.config.getOrNull(SemanticsProperties.PaneTitle) == "全屏播放器" } &&
                button("收起播放器") != null else noPlayerOverlay() && button("展开播放器") != null
            shown && (button(menu) != null || !full && (button(label) != null ||
                button("展开播放器")?.config?.getOrNull(SemanticsActions.OnLongClick)?.action != null))
        }
        if (full) check(controls.button(label) == null) else controls.button(label)?.let { return it }
        val more = controls.button(menu)
        if (more != null) more.click() else {
            check(!full)
            assertTrue(checkNotNull(controls.button("展开播放器"))
                .config[SemanticsActions.OnLongClick].action!!.invoke())
        }
        return checkNotNull(await("player search menu") { button(label) != null }.button(label))
    }

    /** Filter on a suffix that differs from the actual search term. The other row is
     * never played, even when the queue is covering the full player.
     */
    private suspend fun queueAction(index: Int, filtered: Boolean): () -> Unit {
        val title = initial.queue[index].title
        val more = "第 ${index + 1} 首 $title 更多操作"
        val row = "播放第 ${index + 1} 首 $title"
        val label = "查找同名歌曲"
        val controls = await("open queue") {
            button("播放队列") != null && (!filtered || button("收起播放器") != null)
        }
        checkNotNull(controls.button("播放队列")).click()
        if (!filtered) {
            fun read(nodes: List<SemanticsNode>) = nodes.button(row)?.config
                ?.getOrNull(SemanticsActions.CustomActions)?.singleOrNull { it.label == label }
            val queue = await("queue row accessibility action") { read(this) != null }
            val custom = checkNotNull(read(queue))
            return { assertTrue(custom.action()) }
        }
        val queue = await("queue search") { button("搜索队列") != null }
        checkNotNull(queue.button("搜索队列")).click()
        fun editor(nodes: List<SemanticsNode>) = nodes.singleOrNull {
            it.config.contains(SemanticsActions.SetText)
        }
        val input = checkNotNull(editor(await("queue filter editor") { editor(this) != null }))
        assertTrue(input.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(title.substringAfter('-'))))
        val results = await("only the other queue item matches") {
            any { it.has("搜索队列 · 1 首") } && button(more) != null
        }
        checkNotNull(results.button(more)).click()
        // Match the row's play command so only its own menu can provide the search action.
        val popup = await("search from queue menu") {
            button("播放第 ${index + 1} 首") != null && button(label) != null && button("歌曲资料") != null
        }
        return { checkNotNull(popup.button(label)).click() }
    }

    /** Each tap must create exactly one new row. Remove just that key after checking the
     * original entries in order. Never trim, clear or rewrite any other keyword.
     */
    private suspend fun search(
        full: Boolean, baseline: List<String>, inspect: Int, queue: Boolean, back: () -> Unit
    ) {
        val index = if (queue) 1 - initial.currentIndex else initial.currentIndex
        val title = initial.queue[index].title
        val db = Catalog.db
        val history = db.history(guest.owner)
        fun expected(rows: List<String>) = rows.size == baseline.size + 1 &&
            rows.count { it == title } == 1 && rows.filterNot { it == title } == baseline
        fun describe(rows: List<String>) = "queue=$queue full=$full wanted=$index " +
            "sampleIndices=${initial.queue.indices.filter { initial.queue[it].title in rows }} " +
            "prior=${baseline.size} actual=${rows.size}"
        check(history.first() == baseline)
        val action = if (queue) queueAction(index, full) else findAction(full).let { node -> { node.click() } }
        unchanged()
        var recorded = false
        try {
            action()
            val written = withTimeout(5_000) { history.first { it != baseline } }
            check(expected(written)) { "Unexpected guest search history change. ${describe(written)}" }
            recorded = true
            val results = await("submitted song search") {
                noPlayerOverlay() && any { it.has("搜索歌曲、歌手、专辑、歌单或歌词") } &&
                    any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == title } &&
                    any { it.selected("歌曲") } && any { it.has("刷新歌曲搜索结果") } &&
                    button("返回") != null && (!keyboard ||
                    button("返回")?.config?.getOrNull(SemanticsProperties.Focused) == true)
            }
            if (full) {
                if (inspect > 0) delay(inspect * 1000L)
                unchanged()
                back()
            } else checkNotNull(results.button("返回")).click()
            browser()
        } finally {
            withContext(NonCancellable) {
                check(guest.isCurrentSession())
                // If a tap failed mid-dispatch, allow its asynchronous Room write to finish.
                if (!recorded) withTimeoutOrNull(5_000) { history.first { it != baseline } }
                val rows = history.first()
                if (rows != baseline) {
                    check(expected(rows) && guest.isCurrentSession()) {
                        "Guest history changed. Refusing cleanup. ${describe(rows)}"
                    }
                    db.removeKeyword(guest.owner, title)
                }
                check(history.first() == baseline)
            }
        }
        unchanged()
    }

    @Test fun capsuleAndFullPlayerSearchTheConfirmedTitleOffline() = runNavigation(queue = false)

    @Test fun directAndFilteredQueueSearchUseTheOtherTitleOffline() = runNavigation(queue = true)

    private fun runNavigation(queue: Boolean) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("titleFixture") == "silent-pair")
        SilentPair.requireEmulator()
        val inspect = args.getString("inspectTitleSeconds")?.toIntOrNull()?.coerceIn(0, 15) ?: 0
        offline()
        val baseline = runBlocking(Dispatchers.Main) {
            withTimeout(10_000) {
                guest = checkNotNull(Catalog.active.first { it != null })
                check(guest.login == null && guest.owner == "guest" && guest.isCurrentSession())
                Playback.restoredScope.first { it?.matches(guest.owner, null) == true }
                initial = Playback.state.value
                SilentPair.verify(initial)
                check(initial.playbackTurn != 0L && checkNotNull(initial.current).canFindTitle())
                unchanged()
                Catalog.db.history(guest.owner).first().also {
                    check(it.size < 20 && initial.queue.none { song -> song.title in it }) {
                        "Need a free guest history slot and new fixture titles"
                    }
                }
            }
        }
        val runner = InstrumentationRegistry.getInstrumentation()
        keyboard = args.getString("titleKeyboard") == "true"
        try {
            runner.setInTouchMode(!keyboard)
            runner.waitForIdleSync()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var activity: MainActivity
                scenario.onActivity { activity = it }
                runBlocking(Dispatchers.Main) {
                    val main = await("music navigation") {
                        any { it.tab("我的音乐") } || any { it.tab("首页") } && any { it.tab("我的") }
                    }
                    val rail = main.singleOrNull { it.tab("我的音乐") }
                    if (rail != null) rail.click() else {
                        main.single { it.tab("我的") }.click()
                        val profile = await("music button") { button("我的音乐") != null }
                        checkNotNull(profile.button("我的音乐")).click()
                    }
                    browser()
                    search(false, baseline, 0, queue) {}
                    checkNotNull(browser().button("展开播放器")).click()
                    search(true, baseline, inspect, queue) { activity.onBackPressedDispatcher.onBackPressed() }
                    if (rail == null) {
                        activity.onBackPressedDispatcher.onBackPressed()
                        await("music returns to its phone parent") {
                            any { it.selected("我的") } && button("我的音乐") != null && none { it.has("返回我的") }
                        }
                    }
                }
            }
        } finally {
            runner.setInTouchMode(true)
        }
        runBlocking(Dispatchers.Main) {
            unchanged()
            check(Catalog.db.history(guest.owner).first() == baseline)
        }
    }
}

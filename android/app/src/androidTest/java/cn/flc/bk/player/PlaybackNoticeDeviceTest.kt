package cn.flc.bk.player

import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.AppPalette
import cn.flc.bk.MainActivity
import cn.flc.bk.palette
import java.util.UUID
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Render real player surfaces without a decoder. Synthetic rows have no media, catalogue
 * or cover identifiers. The preview slot prevents all full-screen lyric subscriptions.
 */
@RunWith(AndroidJUnit4::class)
class PlaybackNoticeDeviceTest {
    private enum class Panel(val width: Int, val height: Int) {
        CAPSULE(390, 128), QUEUE(344, 630), NARROW(284, 630), FULL(440, 720), SHORT(860, 220)
    }
    private data class Frame(val panel: Panel, val state: PlaybackState, val covered: Boolean)
    private var request by mutableStateOf<Frame?>(null)
    private var rendered: Frame? = null
    private var root: RootForTest? = null
    private lateinit var scenario: ActivityScenario<MainActivity>

    private val old = Track("fixture:old", "原曲", "甲署名", album = "测试专辑")
    private val next = Track("fixture:new", "候选", "乙署名")
    private val confirmed = PlaybackState(listOf(old, next), 0, sessionActive = true,
        positionMs = 11_000, durationMs = 79_000, playbackTurn = 41, actualFormat = "MP3 128 kbps")
    private val resolving = confirmed.copy(pending = next, loadStage = PlaybackLoadStage.RESOLVING)
    private val buffering = resolving.copy(loadStage = PlaybackLoadStage.BUFFERING)
    private val failed = confirmed.copy(error = "候选读取失败", failed = next)
    private val success = confirmed.copy(currentIndex = 1, playbackTurn = 42, positionMs = 0, durationMs = 92_000)
    private val quality = resolving.copy(pending = old, changingQuality = true)

    @Composable
    private fun Content(context: Context) {
        val frame = request ?: return
        val panel = frame.panel
        val state = frame.state
        val host = LocalView.current as RootForTest
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val density = minOf(constraints.maxWidth / (panel.width + 8f), constraints.maxHeight / (panel.height + 8f))
            CompositionLocalProvider(
                LocalContext provides context, LocalDensity provides Density(density, 1f),
                LocalPlayerMotion provides false,
                LocalPlayerPreview provides (panel != Panel.CAPSULE && panel != Panel.QUEUE)
            ) {
                AppPalette(palette(false), 1f) {
                    Box(Modifier.size(panel.width.dp, panel.height.dp)) {
                        when (panel) {
                            Panel.CAPSULE -> MiniPlayer(state, {}, {}, controlsEnabled = !frame.covered)
                            Panel.QUEUE -> QueueContent(state, {}, Modifier.fillMaxSize(), onClear = {}) { _, _ ->
                                fail("Loading notices must not issue queue commands")
                            }
                            Panel.NARROW, Panel.FULL, Panel.SHORT -> NowPlaying(state, checkNotNull(state.current), false,
                                {}, {}, {}, {}, {}, queueVisible = frame.covered, queueCoversPlayer = frame.covered)
                        }
                    }
                }
            }
        }
        SideEffect { root = host; rendered = frame }
    }

    private fun isolated(test: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val name = "notice-" + UUID.randomUUID()
        val preferences = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                val context = object : ContextWrapper(activity) {
                    override fun getApplicationContext(): Context = this
                    override fun getSharedPreferences(name: String, mode: Int) =
                        if (name == "lyrics") preferences else super.getSharedPreferences(name, mode)
                }
                activity.setContent { Content(context) }
            }
        }
        instrumentation.setInTouchMode(true)
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                scenario = it
                test()
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
            app.deleteSharedPreferences(name)
        }
    }

    private class Display(host: RootForTest) {
        private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
        private fun SemanticsNode.words() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        private val merged = host.semanticsOwner.rootSemanticsNode.tree()
        private val visible = host.semanticsOwner.unmergedRootSemanticsNode.tree().filterNot { it.boundsInRoot.isEmpty }
        val labels = visible.flatMap { it.words() }

        fun has(label: String) = label in labels
        fun announced(label: String) = merged.any {
            label in it.words() && it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite
        }
        fun selected(index: Int, song: Track) = merged.any {
            it.config.getOrNull(SemanticsProperties.Selected) == true &&
                it.config.getOrNull(SemanticsActions.OnClick)?.label == "播放第 $index 首 ${song.title}"
        }
        fun clock(value: String) = merged.any {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("播放进度") == true &&
                it.config.getOrNull(SemanticsProperties.StateDescription) == value
        }
        fun retry() = merged.any {
            "重试" in it.words() && it.config.getOrNull(SemanticsActions.OnClick)?.action != null
        }
        fun notice(expected: String?, covered: Boolean): Boolean {
            // Require a single visible phase and no stale phase in the merged accessibility tree.
            val wanted = listOfNotNull(expected)
            return labels.filter { it.startsWith("正在") } == wanted &&
                merged.flatMap { it.words() }.filter { it.startsWith("正在") } == wanted &&
                (expected == null || announced(expected) == !covered)
        }
    }

    /** Keep the same composition through stage-only transitions and same-title replacements. */
    private fun show(panel: Panel, state: PlaybackState, notice: String? = null, covered: Boolean = false,
                     check: Display.() -> Boolean) {
        val frame = Frame(panel, state, covered)
        scenario.onActivity { request = frame }
        val until = SystemClock.uptimeMillis() + 6000
        var last = ""
        do {
            var ready = false
            scenario.onActivity {
                if (rendered == frame) {
                    val display = Display(checkNotNull(root))
                    ready = display.notice(notice, covered) && display.check()
                    last = "labels=${display.labels}, announced=${notice?.let(display::announced)}"
                }
            }
            if (ready) return
            SystemClock.sleep(25)
        } while (SystemClock.uptimeMillis() < until)
        fail("$panel notice=$notice covered=$covered turn=${state.playbackTurn} $last")
    }

    @Test fun capsuleUpdatesFirstAttemptSameTitleAndRetryWithoutChangingLayout() = isolated {
        val panel = Panel.CAPSULE
        val initial = PlaybackState(pending = next, loadStage = PlaybackLoadStage.RESOLVING)
        show(panel, initial, "正在获取音源…") { has(next.title) && !has(next.artist) }
        show(panel, initial.copy(loadStage = PlaybackLoadStage.BUFFERING), "正在缓冲音频…") { has(next.title) }
        show(panel, PlaybackState()) { !has(next.title) }
        show(panel, PlaybackState(failed = next, error = "未能准备")) { has("播放失败") && has(next.title) && retry() }

        val same = next.copy(title = old.title)
        val alias = resolving.copy(queue = listOf(old, same), pending = same)
        show(panel, alias, "正在获取音源…") { has(old.title) && !has(old.artist) }
        show(panel, alias.copy(loadStage = PlaybackLoadStage.BUFFERING), "正在缓冲音频…") { has(old.title) }
        show(panel, success.copy(queue = alias.queue)) { has(old.title) && has(same.artist) && !has(old.artist) }
        show(panel, resolving, "正在获取音源…") { has(next.title) && !has(old.title) }
        show(panel, buffering, "正在缓冲音频…", covered = true) { has(next.title) }
        show(panel, confirmed) { has(old.title) && has(old.artist) && !has(next.title) }
        show(panel, quality, "正在切换音质…") { has(old.title) }
        show(panel, failed) { has(old.title) && has("切换失败 · 在队列中重试") }
    }

    @Test fun queueNamesTheProposalButOnlyMovesSelectionAfterConfirmation() = isolated {
        val panel = Panel.QUEUE
        show(panel, resolving, "正在获取音源 · 候选") { selected(1, old) && !selected(2, next) }
        show(panel, buffering, "正在缓冲音频 · 候选") { selected(1, old) }
        show(panel, confirmed) { selected(1, old) && !retry() }
        show(panel, quality, "正在切换音质 · 正在获取音源") { selected(1, old) }
        show(panel, quality.copy(loadStage = PlaybackLoadStage.BUFFERING), "正在切换音质 · 正在缓冲音频") {
            selected(1, old)
        }
        show(panel, failed) { selected(1, old) && announced("候选读取失败") && retry() }
        show(panel, success) { selected(2, next) && !selected(1, old) && !has("候选读取失败") && !retry() }
    }

    @Test fun stalledCurrentSongAnnouncesOnceThenClearsOnResumePauseOrFailure() = isolated {
        val stalled = confirmed.copy(playWhenReady = true, rebuffering = true)
        val resumed = confirmed.copy(playWhenReady = true, playing = true)
        val timeout = confirmed.copy(failed = old, error = "缓冲超时", sessionActive = false)
        val status = "正在缓冲…"
        show(Panel.CAPSULE, stalled, status) { has(old.title) && !has(old.artist) && !has(next.title) }
        show(Panel.CAPSULE, stalled, status, covered = true) { has(old.title) }
        show(Panel.CAPSULE, resumed) { has(old.title) && has(old.artist) }
        show(Panel.CAPSULE, stalled, status) { has(old.title) }
        show(Panel.CAPSULE, confirmed) { has(old.title) && has(old.artist) }
        show(Panel.CAPSULE, timeout) { has(old.title) && has("播放失败 · 在队列中重试") }
        show(Panel.CAPSULE, timeout.copy(sessionActive = true, waitingForStreamRetry = true)) {
            has(old.title) && has("播放失败 · 在队列中重试") && !has("切换失败")
        }
        for (panel in listOf(Panel.NARROW, Panel.FULL, Panel.SHORT)) {
            fun Display.sameSong() = has(old.title) && !has(next.title) &&
                (panel == Panel.SHORT || has(old.artist)) && clock("已播放 00:11，共 01:19")
            show(panel, stalled, status) { sameSong() }
            show(panel, stalled, status, covered = true) { sameSong() }
            show(panel, resumed) { sameSong() }
            if (panel == Panel.FULL) show(panel, timeout) { sameSong() && has("播放失败 · 重试") }
        }
        show(Panel.QUEUE, stalled, status) { selected(1, old) && !retry() }
        show(Panel.QUEUE, timeout) { selected(1, old) && announced("缓冲超时") && retry() }
    }

    @Test fun fullAndNarrowRetainCurrentCreditsAndTimeWhileAnnouncingOnlyTheCandidate() = isolated {
        fun Display.original() = has(old.title) && has(old.artist) && !has(next.title) && !has(next.artist) &&
            clock("已播放 00:11，共 01:19")
        for (panel in listOf(Panel.NARROW, Panel.FULL)) {
            show(panel, resolving, "正在获取音源 · 候选") { original() }
            show(panel, buffering, "正在缓冲音频 · 候选") { original() }
            show(panel, buffering, "正在缓冲音频 · 候选", covered = true) { original() }
            show(panel, confirmed) {
                original() && labels.none { old.album in it || confirmed.actualFormat in it }
            }
            show(panel, quality, "正在切换音质 · 正在获取音源") { original() }
            show(panel, quality.copy(loadStage = PlaybackLoadStage.BUFFERING), "正在切换音质 · 正在缓冲音频") {
                original()
            }
            show(panel, failed) { original() && (panel == Panel.NARROW || has("切换失败 · 重试")) }
            show(panel, success) {
                has(next.title) && has(next.artist) && !has(old.title) && !has(old.artist) &&
                    !has("切换失败 · 重试") && clock("已播放 00:00，共 01:32")
            }
        }
        show(Panel.SHORT, buffering, "正在缓冲音频 · 候选") {
            has(old.title) && !has(next.title) && clock("已播放 00:11，共 01:19")
        }
    }
}

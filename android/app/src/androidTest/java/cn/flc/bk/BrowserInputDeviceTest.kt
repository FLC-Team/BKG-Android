package cn.flc.bk

import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real text fields and focus, independent of IME visibility. No playback, database or account. */
@RunWith(AndroidJUnit4::class)
class BrowserInputDeviceTest {
    private fun SemanticsNode.field(): SemanticsNode? =
        if (config.contains(SemanticsActions.SetText)) this else children.firstNotNullOfOrNull { it.field() }

    @Test fun onlyVisibleFocusedFieldsBlockIdleLyricsAndSelectionsRemainIndependent() {
        val edits = BrowserEdits()
        val input = SongListInput(mutableStateOf("合成筛选"), mutableStateOf(emptySet()))
        val outside = FocusRequester()
        var host: View? = null
        var clipped by mutableStateOf(false)
        var page by mutableIntStateOf(1)
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                host = LocalView.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth / 480f, constraints.maxHeight / 400f)
                    CompositionLocalProvider(LocalDensity provides Density(density),
                        LocalBrowserEdits provides edits) {
                        MaterialTheme {
                            Column(Modifier.fillMaxSize().clipToBounds()) {
                                TextButton({}, Modifier.focusRequester(outside)) { Text("输入框外") }
                                Box(Modifier.height(300.dp).clipToBounds()) {
                                    Column(Modifier.offset { IntOffset(0, if (clipped) 450.dp.roundToPx() else 0) }) {
                                        when (page) {
                                            1 -> SongFilterField(input, 1, 2, false, false)
                                            2 -> OfflineSearch(input, OfflineResult(), signedIn = false)
                                        }
                                    }
                                }
                            }
                            LaunchedEffect(Unit) { outside.requestFocus() }
                        }
                    }
                }
            }
        }
        fun field() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.field()
        fun focused() = field()?.config?.getOrNull(SemanticsProperties.Focused) == true
        fun focus() {
            assertTrue(field()?.config?.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke() == true)
        }
        val runner = InstrumentationRegistry.getInstrumentation()
        runner.setInTouchMode(false)
        runner.waitForIdleSync()
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(reason: String, check: () -> Boolean) {
                    val deadline = SystemClock.elapsedRealtime() + 6_000L
                    do {
                        var done = false
                        scenario.onActivity { done = check() }
                        if (done) return
                        SystemClock.sleep(25)
                    } while (SystemClock.elapsedRealtime() < deadline)
                    fail("$reason, page=$page, clipped=$clipped, blockers=${edits.blockers}")
                }
                await("Existing text without focus") {
                    host?.hasWindowFocus() == true && field() != null && !focused() && edits.blockers == 0
                }
                scenario.onActivity { focus() }
                await("Song filter") { focused() && edits.blockers == 1 }
                scenario.onActivity { clipped = true }
                await("Clipped editor") { edits.blockers == 0 }
                scenario.onActivity { clipped = false }
                await("Visible again") { focused() && edits.blockers == 1 }
                scenario.onActivity {
                    edits.begin() // An independent selection in a second pane.
                    outside.requestFocus()
                }
                await("Blur must leave selection intact") { !focused() && edits.blockers == 1 }
                scenario.onActivity {
                    edits.end()
                    page = 0
                }
                await("No editor") { field() == null && edits.blockers == 0 }
                scenario.onActivity { page = 2 }
                await("Offline directory") { field() != null && !focused() && edits.blockers == 0 }
                scenario.onActivity { focus() }
                await("Focused directory") { focused() && edits.blockers == 1 }
                scenario.onActivity { page = 0 }
                await("Editor disposed while focused") { field() == null && edits.blockers == 0 }
                assertEquals("合成筛选", input.filter.value)
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
            runner.setInTouchMode(true)
        }
    }
}

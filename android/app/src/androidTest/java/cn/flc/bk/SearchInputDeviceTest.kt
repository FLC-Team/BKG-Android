package cn.flc.bk

import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Track
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SearchInputDeviceTest {
    /** Use the production action against a synthetic successful empty search. The next read
     * must replace the same tab, with no extra history write or automatic submission.
     */
    @Test fun tappingRefreshReopensTheEmptyCategoryWithoutResubmitting() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val ready = CountDownLatch(1)
        val replaced = CountDownLatch(1)
        val history = mutableListOf<String>()
        val requests = mutableListOf<Pair<Kind, Int>>()
        lateinit var view: View
        var center = androidx.compose.ui.geometry.Offset.Zero
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                view = LocalView.current
                val scope = rememberCoroutineScope()
                val search = remember {
                    SearchSession(scope, { true }, { history.add(it) }, { _, type, page ->
                        requests.add(type to page)
                        if (requests.size == 1) Results(page = 1)
                        else Results(tracks = listOf(Track("sample", "示例")), page = 1, total = 1)
                    }, { emptyList() }, { "" }, { emptyList() })
                }
                LaunchedEffect(search) { search.submit("示例", Kind.LYRICS) }
                if (search.result.page == 1) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    SearchAction(search, Modifier.onGloballyPositioned {
                        center = it.boundsInRoot().center
                        ready.countDown()
                    }) { search.confirm() }
                    if (search.result.count == 1) SideEffect { replaced.countDown() }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue("Refresh action was not placed", ready.await(5, TimeUnit.SECONDS))
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    assertEquals(listOf(Kind.LYRICS to 1), requests)
                    val start = SystemClock.uptimeMillis()
                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, center.x, center.y, 0)
                        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                }
                assertTrue("Refresh did not replace the empty list", replaced.await(5, TimeUnit.SECONDS))
                scenario.onActivity {
                    assertEquals(listOf(Kind.LYRICS to 1, Kind.LYRICS to 1), requests)
                    assertEquals(listOf("示例"), history)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    /** Use a real single-line Compose field and the first focusable back button, without
     * starting the home page, requesting suggestions or recording actual search history.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun enterReleasesInsideTheFieldAndNeverActivatesBack() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val ready = CountDownLatch(1)
        val selected = CountDownLatch(1)
        val focus = FocusRequester()
        lateinit var view: View
        lateinit var mode: InputModeManager
        val actions = mutableListOf<String>()
        var choice by mutableStateOf<String?>(null)
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                activity.setContent {
                    view = LocalView.current
                    mode = LocalInputModeManager.current
                    val manager = LocalFocusManager.current
                    val scope = rememberCoroutineScope()
                    val search = remember {
                        SearchSession(scope, { true }, { actions.add(it) }, { _, _, _ -> Results(page = 1) },
                            { emptyList() }, { "" }, { emptyList() }).apply { edit(TextFieldValue("Adele")) }
                    }
                    fun submit(word: String?) {
                        val submitted = if (word == null) search.confirm() else search.submit(word)
                        if (submitted) manager.clearFocus()
                    }
                    Row {
                        IconButton({ actions.add("back") }) { Text("返回") }
                        OutlinedTextField(search.draft, search::edit, singleLine = true,
                            modifier = Modifier.focusRequester(focus).searchEnter(search, choice, ::submit)
                                .onGloballyPositioned { ready.countDown() },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { submit(choice) }))
                    }
                    if (choice != null) SideEffect { selected.countDown() }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue("Search field was not placed", ready.await(5, TimeUnit.SECONDS))
                scenario.onActivity { mode.requestInputMode(InputMode.Keyboard) }
                instrumentation.waitForIdleSync()
                for (code in listOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                    if (code == KeyEvent.KEYCODE_NUMPAD_ENTER)
                        assertTrue("Suggestion was not selected", selected.await(5, TimeUnit.SECONDS))
                    val start = SystemClock.uptimeMillis()
                    val count = actions.size
                    scenario.onActivity {
                        focus.requestFocus()
                        for (repeat in 0..1) {
                            assertTrue(view.dispatchKeyEvent(KeyEvent(start, SystemClock.uptimeMillis(),
                                KeyEvent.ACTION_DOWN, code, repeat)))
                        }
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        assertEquals("Focus must stay in the field until release", count, actions.size)
                        assertTrue(view.dispatchKeyEvent(KeyEvent(start, SystemClock.uptimeMillis(),
                            KeyEvent.ACTION_UP, code, 0)))
                        choice = "Adele live"
                    }
                    instrumentation.waitForIdleSync()
                }
                scenario.onActivity { assertEquals(listOf("Adele", "Adele live"), actions) }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            // Keyboard mode survives ActivityScenario.close() and focuses the next test's first editor.
            instrumentation.setInTouchMode(true)
        }
    }
}

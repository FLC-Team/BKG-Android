package cn.flc.bk

import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Use the application dialog with a private, controllable writer. No real cover can be removed. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ArtworkSettingsDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
    private fun node(text: String) = WindowInspector.getGlobalWindowViews()
        .firstOrNull { it.isShown && it.hasWindowFocus() }
        ?.allViews?.filterIsInstance<RootForTest>()
        ?.flatMap { it.semanticsOwner.rootSemanticsNode.tree() }
        ?.firstOrNull { row -> row.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true }

    @Test fun draftSurvivesRecreationAndDoesNotPublishOnCancelOrFailure() {
        val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
        val first = CompletableDeferred<Boolean>()
        val original = ArtworkStoragePolicy()
        val reduced = ArtworkStoragePolicy(enabled = false, limitMiB = 8)
        val messages = mutableListOf<String>()
        val attempts = mutableListOf<Pair<ArtworkStoragePolicy, ArtworkStoragePolicy>>()
        val editor = ArtworkPolicyEditor(scope, { messages.add(it) }) { before, after ->
            attempts.add(before to after)
            if (attempts.size == 1) first.await() else true
        }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                MaterialTheme { ArtworkPolicyDialog(editor, signedIn = false) }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val until = SystemClock.uptimeMillis() + 7000
                    do {
                        var done = false
                        scenario.onActivity { done = condition() }
                        if (done) return
                        SystemClock.sleep(30)
                    } while (SystemClock.uptimeMillis() < until)
                    fail("Missing $label")
                }
                fun press(label: String) {
                    await(label) {
                        val row = node(label) ?: return@await false
                        if (row.config.contains(SemanticsProperties.Disabled)) return@await false
                        row.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true
                    }
                }
                scenario.onActivity { editor.open(original) }
                press("64 MiB")
                press("取消")
                await("closed") { editor.original == null && node("离线封面设置") == null }
                scenario.onActivity {
                    assertTrue(attempts.isEmpty())
                    editor.open(original)
                    assertEquals(original, editor.draft)
                }
                press("保存新封面")
                press("8 MiB")
                scenario.onActivity { assertEquals("Both edits must survive before rotation", reduced, editor.draft) }
                scenario.recreate()
                scenario.onActivity { assertEquals("Recreated dialog must keep both edits", reduced, editor.draft) }
                await("restored selection") {
                    editor.draft == reduced && node("8 MiB")?.config?.getOrNull(SemanticsProperties.Selected) == true
                }
                press("保存并检查容量")
                await("saving") { node("保存中…") != null }
                scenario.onActivity {
                    editor.save()
                    editor.dismiss()
                    assertEquals(original, editor.original)
                    assertEquals(listOf(original to reduced), attempts)
                    first.complete(false)
                }
                await("failed") { editor.failed && !editor.busy && node("保存并检查容量") != null }
                scenario.onActivity {
                    assertTrue(messages.isEmpty())
                    assertEquals(reduced, editor.draft)
                }
                press("保存并检查容量")
                await("applied") { editor.original == null && messages.size == 1 }
                scenario.onActivity {
                    assertEquals(listOf(original to reduced, original to reduced), attempts)
                    val broken = ArtworkStoragePolicy(enabled = false, limitMiB = 64, damaged = true)
                    editor.open(broken)
                    assertFalse(editor.draft.damaged)
                    assertFalse(editor.draft.enabled)
                    assertEquals(broken, editor.original)
                }
                await("repair") { node("原设置已损坏，已暂停新增保存。确认后将使用下方设置。") != null }
                press("取消")
                scenario.onActivity { assertEquals(2, attempts.size) }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            scope.cancel()
        }
    }
}

package cn.flc.bk

import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Exercise the real settings UI without changing app preferences or starting an installer. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class UpdateSettingsDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    private fun nodes() = WindowInspector.getGlobalWindowViews().asSequence()
        .filter { it.isShown && it.hasWindowFocus() }.flatMap { it.allViews }.filterIsInstance<RootForTest>()
        .flatMap { it.semanticsOwner.rootSemanticsNode.tree() }.filter { it.boundsInRoot.height > 0f }.toList()

    private fun SemanticsNode.has(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
            config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true

    private fun List<SemanticsNode>.action(label: String) =
        singleOrNull { it.has(label) && SemanticsActions.OnClick in it.config }

    private fun List<SemanticsNode>.checked(label: String, enabled: Boolean) =
        action(label)?.config?.getOrNull(SemanticsProperties.ToggleableState) ==
            if (enabled) ToggleableState.On else ToggleableState.Off

    private fun ActivityScenario<MainActivity>.await(label: String, ready: List<SemanticsNode>.() -> Boolean) {
        val end = SystemClock.uptimeMillis() + 8000
        do {
            var done = false
            onActivity { done = nodes().ready() }
            if (done) return
            SystemClock.sleep(30)
        } while (SystemClock.uptimeMillis() < end)
        fail("Missing update settings state: $label")
    }

    private fun ActivityScenario<MainActivity>.tap(label: String) = await(label) {
        val row = action(label) ?: return@await false
        SemanticsProperties.Disabled !in row.config &&
            row.config[SemanticsActions.OnClick].action?.invoke() == true
    }

    private fun withSettings(updates: AppUpdates, test: ActivityScenario<MainActivity>.() -> Unit) {
        val menu = RailProfileRequest(RailProfileTarget.Settings)
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                CompositionLocalProvider(LocalWindowMotion provides false) {
                    MaterialTheme {
                        SettingsList(false, true, home = { _, _ -> }, railRequest = menu) { area ->
                            if (area == SettingsArea.Update) UpdateSettings(updates)
                        }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            runBlocking(Dispatchers.Main) { updates.start() }
            ActivityScenario.launch(MainActivity::class.java).use { it.test() }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    @Test fun onlyConfirmedInstallationValidatesTheDownloadedFileAndOpensItOnce() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val release = UpdateRelease(1, "v1.1.0", "测试更新", "", false,
            UpdateAsset(2, "BetterKuGou-Android-1.1.0-x86_64.apk", 42, "a".repeat(64)))
        val file = File("simulated-update.apk")
        val calls = CopyOnWriteArrayList<String>()
        val validated = CompletableDeferred<Unit>()
        val updates = AppUpdates(scope, "1.0.0", { UpdateOptions(autoCheck = false) }, { error("Unexpected write") },
            check = { ReleaseCheck(release, mirror = false, channelEmpty = false) },
            download = { selected, _, _ ->
                assertEquals(release, selected)
                calls.add("download")
                selected to file
            }, validate = { candidate, selected ->
                assertEquals(file, candidate)
                assertEquals(release, selected)
                calls.add("validate")
                validated.await()
            }, open = { activity, candidate ->
                assertTrue(activity is MainActivity && activity.hasWindowFocus())
                assertEquals(file, candidate)
                calls.add("open")
                null
            })
        try {
            withSettings(updates) {
                tap("关于")
                tap("检查更新")
                await("official release") { action("发现新版本 1.1.0") != null && action("安装更新") == null }
                tap("下载更新包")
                await("waiting for manual install") {
                    action("安装更新")?.has("更新包已校验，等待手动安装") == true && action("下载更新包") == null
                }
                assertEquals(listOf("download"), calls)
                tap("安装更新")
                await("confirmation") { action("确认安装") != null }
                tap("取消")
                await("cancelled") { action("安装更新") != null && updates.state.value.operation == null }
                assertEquals(listOf("download"), calls)
                tap("安装更新")
                tap("确认安装")
                await("rechecking before launch") { action("取消校验") != null && "validate" in calls }
                assertEquals(listOf("download", "validate"), calls)
                validated.complete(Unit)
                await("simulated installer") { updates.state.value.operation == null && "open" in calls }
                assertEquals(listOf("download", "validate", "open"), calls)
            }
        } finally {
            runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        }
    }

    @Test fun searchOpensUpdateSettingsAndCommittedChoicesSurviveRecreation() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val network = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        assumeTrue("Requires an offline device", network.activeNetwork == null)
        assertEquals(SettingsGroup.About, SettingsArea.Update.group)
        val name = "update-settings-${UUID.randomUUID()}"
        val prefs = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val updates = createAppUpdates(app, prefs, scope)
        try {
            withSettings(updates) {
                fun verify(auto: Boolean, download: Boolean, beta: Boolean) {
                    val channel = if (beta) "测试版" else "正式版"
                    await("$channel check=$auto download=$download") {
                        val saved = updates.state.value.options ?: return@await false
                        saved.autoCheck == auto && saved.autoDownload == download && saved.beta == beta &&
                            checked("自动检查更新", auto) && checked("自动下载更新包", download) &&
                            action("更新渠道")?.has(channel) == true
                    }
                    val persisted = prefs.updateOptions()
                    assertEquals(auto, persisted.autoCheck)
                    assertEquals(download, persisted.autoDownload)
                    assertEquals(beta, persisted.beta)
                }
                tap("搜索设置")
                await("settings search field") {
                    val field = singleOrNull { SemanticsActions.SetText in it.config } ?: return@await false
                    field.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("检查更新")) == true
                }
                tap("检查更新")
                await("update search anchor") {
                    any { it.config.getOrNull(SemanticsProperties.StateDescription) == "已定位到检查更新" } &&
                        action("检查更新") != null && action("更新加速源") != null
                }
                verify(auto = true, download = false, beta = false)
                tap("自动下载更新包")
                verify(auto = true, download = true, beta = false)
                tap("自动下载更新包")
                verify(auto = true, download = false, beta = false)
                tap("自动检查更新")
                verify(auto = false, download = false, beta = false)
                // Manual checks remain available with scheduling disabled. An offline
                // failure must release the button and cannot publish a successful check.
                tap("检查更新")
                await("offline check completed") {
                    val state = updates.state.value
                    state.operation == null && state.error != null && state.checkedAt == null &&
                        state.result == null && state.file == null && action("检查更新") != null
                }
                tap("更新渠道")
                await("stable channel selected") {
                    action("正式版")?.config?.getOrNull(SemanticsProperties.Selected) == true
                }
                tap("测试版")
                verify(auto = false, download = false, beta = true)
                recreate()
                verify(auto = false, download = false, beta = true)
                tap("返回原位")
                await("back to settings menu") { action("关于") != null && action("更新渠道") == null }
            }
        } finally {
            runBlocking { scope.coroutineContext.job.cancelAndJoin() }
            app.deleteSharedPreferences(name)
        }
    }
}

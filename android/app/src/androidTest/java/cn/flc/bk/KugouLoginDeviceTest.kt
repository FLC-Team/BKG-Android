package cn.flc.bk

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.SystemClock
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.QrCode

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class KugouLoginDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    /** Intercept the outgoing Intent before dispatch. Neither the code nor the account is real. */
    @Test fun secureDialogTargetsOnlyKugouAndPreservesScanOnFailure() {
        val code = QrCode("demo_1", "https://h5.kugou.com/apps/loginQRCode/html/index.html?qrcode=demo_1")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val scan = LoginScan(scope, { code }, { awaitCancellation() }, { fail("unexpected login") },
            SystemClock::elapsedRealtime)
        val launches = mutableListOf<Intent>()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                val capture = object : ContextWrapper(activity) {
                    override fun startActivity(intent: Intent) {
                        launches.add(intent)
                        throw ActivityNotFoundException()
                    }
                }
                scan.start()
                activity.setContent {
                    CompositionLocalProvider(LocalContext provides capture) {
                        MaterialTheme { ScanLogin(scan) }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun awaitButton(press: Boolean) {
                    val end = SystemClock.elapsedRealtime() + 6_000
                    do {
                        var found = false
                        scenario.onActivity {
                            val nodes = WindowInspector.getGlobalWindowViews().filter { view ->
                                val params = view.layoutParams as? WindowManager.LayoutParams
                                view.isShown && view.hasWindowFocus() && params != null &&
                                    params.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
                            }.flatMap { view -> view.allViews.filterIsInstance<RootForTest>().toList() }
                                .flatMap { root -> root.semanticsOwner.rootSemanticsNode.tree() }
                            val button = nodes.firstOrNull { node ->
                                SemanticsActions.OnClick in node.config && node.boundsInWindow.width > 0 &&
                                    node.config.getOrNull(SemanticsProperties.Text)?.any { text ->
                                        text.text == "打开酷狗音乐"
                                    } == true
                            }
                            if (button != null && nodes.any { node ->
                                    node.config.getOrNull(SemanticsProperties.ContentDescription)
                                        ?.contains("酷狗登录二维码") == true
                                }) {
                                found = true
                                if (press) {
                                    assertTrue(launches.isEmpty())
                                    assertTrue(button.config[SemanticsActions.OnClick].action?.invoke() == true)
                                }
                            }
                        }
                        if (found) return
                        SystemClock.sleep(40)
                    } while (SystemClock.elapsedRealtime() < end)
                    fail("Expected secure QR and local login button")
                }
                awaitButton(true)
                scenario.recreate()
                awaitButton(false)
                scenario.onActivity {
                    val intent = launches.single()
                    assertEquals(Intent.ACTION_VIEW, intent.action)
                    assertEquals("com.kugou.android", intent.`package`)
                    assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
                    assertNull(intent.selector)
                    assertNull(intent.extras)
                    val link = requireNotNull(intent.data)
                    assertEquals("kugou", link.scheme)
                    assertEquals("start.weixin", link.host)
                    assertEquals(code.url, JSONObject(link.query!!).getJSONObject("jsonStr").getString("url"))
                    assertEquals(KugouLaunch.UNAVAILABLE.hint, scan.state.value?.message)
                    assertEquals(code.url, scan.state.value?.url)
                    scan.dismiss()
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            scope.cancel()
        }
    }
}

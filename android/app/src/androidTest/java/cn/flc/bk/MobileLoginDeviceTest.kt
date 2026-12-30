package cn.flc.bk

import android.os.SystemClock
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.nio.file.Files
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.ApiException
import uniffi.bk_core.BkClient

@RunWith(AndroidJUnit4::class)
class MobileLoginDeviceTest {
    /** Invalid, nonnumeric inputs stop at the native boundary, before a request can be built. */
    @Test fun invalidMobileInputsReturnTypedErrors() = runBlocking {
        val client = BkClient("isolated-test")
        try {
            try {
                client.sendMobileCode("invalid")
                fail("Accepted invalid phone")
            } catch (_: ApiException.InvalidInput) {
                // Input rejected by the UniFFI guest client.
            }
            try {
                client.loginByMobile("invalid", "invalid")
                fail("Accepted invalid credentials")
            } catch (_: ApiException.InvalidInput) {
                // This call also must not need a session or a network connection.
            }
        } finally {
            client.close()
        }
    }

    /** Exercise the real encrypted-record replacement on private scratch space. No key or
     * active account is read. A failed staging check must leave the last login in place.
     */
    @Test fun truncatedReplacementCannotBecomeTheNextLogin() {
        val directory = Files.createTempDirectory(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "login-check"
        ).toFile()
        val file = directory.resolve("test-login")
        val prior = ByteArray(RECORD_OVERHEAD + 8) { 1 }
        val next = ByteArray(RECORD_OVERHEAD + 12) { 2 }
        try {
            storeSession(file, prior)
            try {
                storeSession(file, byteArrayOf(0))
                fail("Truncated replacement was saved")
            } catch (_: IllegalArgumentException) {
                assertArrayEquals(prior, file.readBytes())
                assertFalse(directory.resolve("test-login.new").exists())
            }
            storeSession(file, next)
            assertArrayEquals(next, android.util.AtomicFile(file).readFully())
        } finally {
            directory.deleteRecursively()
        }
    }

    /** Only a fake transport is present. Inspect the actual window, including Activity
     * recreation, without taking a screenshot, requesting an SMS or supplying a number.
     */
    @Test @SdkSuppress(minSdkVersion = 29)
    fun signInWindowAlwaysSecureAndRecreationDoesNotSubmit() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var calls = 0
        val login = MobileLogin(scope, { calls++ }, { _, _ -> calls++; byteArrayOf(1) }, { calls++ },
            SystemClock::elapsedRealtime, { true })
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                login.start()
                activity.setContent { MaterialTheme { MobileLoginDialog(login) } }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                repeat(2) { round ->
                    if (round == 1) scenario.recreate()
                    var found = false
                    val limit = SystemClock.elapsedRealtime() + 5000
                    while (!found && SystemClock.elapsedRealtime() < limit) {
                        SystemClock.sleep(40)
                        scenario.onActivity { activity ->
                            val decor = activity.window.decorView
                            // Dialog and host have distinct decor window tokens, but share the activity token.
                            found = WindowInspector.getGlobalWindowViews().any { root ->
                                val attrs = root.layoutParams as? WindowManager.LayoutParams
                                root !== decor && root.isShown && root.hasWindowFocus() && attrs != null &&
                                    attrs.type == WindowManager.LayoutParams.TYPE_APPLICATION &&
                                    attrs.token != null && attrs.token == activity.window.attributes.token &&
                                    attrs.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
                            }
                        }
                    }
                    assertTrue("Missing secure sign-in dialog ($round)", found)
                    scenario.onActivity {
                        login.sendCode()
                        login.signIn()
                        assertEquals(0, calls)
                    }
                }
                scenario.onActivity { login.dismiss(); assertNull(login.state.value) }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            scope.cancel()
        }
    }
}

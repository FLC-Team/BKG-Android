package cn.flc.bk

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.core.view.allViews
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Playback
import cn.flc.bk.player.SilentPair
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real phone windows on the offline, disposable silent-pair AVD. Every fresh launch creates
 * a new BrowserHost. Rotation and recreation use Android's actual saved-state path.
 */
@RunWith(AndroidJUnit4::class)
class StartupNavigationDeviceTest {
    private fun requireOffline() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(context.getSystemService(ConnectivityManager::class.java)!!.activeNetwork == null)
    }

    /** Restore even a missing preference and the previously unloaded in-process state. No other
     * setting, media row, playback command or global device orientation is written by this test.
     */
    private fun isolated(block: () -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("startupFixture") == "silent-pair")
        SilentPair.requireEmulator()
        requireOffline()
        val guest = runBlocking {
            withTimeout(10_000) {
                val guest = checkNotNull(Catalog.active.first { it != null })
                check(guest.login == null && guest.owner == "guest" && guest.isCurrentSession())
                Playback.restoredScope.first { it?.matches(guest.owner, guest.login) == true }
                SilentPair.verify(Playback.state.value)
                guest
            }
        }
        val before = Playback.state.value
        val key = StartupPage.PREFERENCE
        val prefs = Catalog.prefs
        val original = prefs.getString(key, null)
        val cached = startupPreference.state.value
        try {
            block()
            requireOffline()
            assertTrue(guest.isCurrentSession())
            val after = Playback.state.value
            assertTrue(before.queue == after.queue && before.currentIndex == after.currentIndex)
            assertEquals(before.playbackTurn, after.playbackTurn)
            assertEquals(before.positionMs, after.positionMs)
            assertFalse(after.playing || after.playWhenReady || after.sessionActive || after.pending != null)
        } finally {
            runBlocking(Dispatchers.IO) {
                importLock.withLock {
                    val edit = prefs.edit()
                    if (original == null) edit.remove(key) else edit.putString(key, original)
                    check(edit.commit())
                    startupPreference.committed(StartupPage.HOME, cached ?: StartupPage.HOME,
                        if (cached == null) RestoreResult.INCOMPLETE else RestoreResult.SAVED)
                    check(prefs.contains(key) == (original != null) && prefs.getString(key, null) == original)
                    check(startupPreference.state.value == cached)
                }
            }
        }
    }

    private fun save(page: StartupPage) {
        requireOffline()
        runBlocking(Dispatchers.IO) {
            assertEquals(RestoreResult.SAVED, startupPreference.save(readStartupPage(), page))
            assertEquals(page.value, Catalog.prefs.getString(StartupPage.PREFERENCE, null))
        }
    }

    private fun SemanticsNode.tree(): Sequence<SemanticsNode> =
        sequenceOf(this) + children.asSequence().flatMap { it.tree() }

    private fun MainActivity.nodes() = window.decorView.allViews.filterIsInstance<RootForTest>()
        .flatMap { it.semanticsOwner.rootSemanticsNode.tree() }
        .filter { it.boundsInRoot.width > 0 && it.boundsInRoot.height > 0 }.toList()

    private fun SemanticsNode.hasText(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text.removeSuffix(".") == label } == true

    private fun SemanticsNode.navigationLabel(label: String) =
        hasText(label) || config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true

    private fun SemanticsNode.tab(label: String) =
        config.getOrNull(SemanticsProperties.Role) == Role.Tab && navigationLabel(label)

    private fun ActivityScenario<MainActivity>.choose(label: String) {
        onActivity { activity ->
            val node = activity.nodes().single { it.tab(label) || label == "首页" && it.tab("主页") }
            assertTrue("Tap $label", node.config[SemanticsActions.OnClick].action!!.invoke())
        }
    }

    /** A rotation can temporarily leave no resumed Activity. Check both the navigation semantics
     * and the mounted page on the UI thread, allowing delayed preference reads to settle.
     */
    private fun awaitPage(shelf: String? = null, orientation: Int? = null, replaced: MainActivity? = null) =
        runBlocking(Dispatchers.Main) {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            val title = if (shelf == null) "今日音乐" else "我的音乐"
            val end = SystemClock.elapsedRealtime() + 10_000
            var candidate: MainActivity? = null
            var since = 0L
            var seen = ""
            do {
                val window = monitor.getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().singleOrNull()
                val actual = window?.resources?.configuration?.orientation
                val nodes = window?.nodes().orEmpty()
                fun selected(label: String) = nodes.any {
                    it.tab(label) && it.config.getOrNull(SemanticsProperties.Selected) == true
                }
                val mounted = nodes.any { it.hasText(title) && it.config.getOrNull(SemanticsProperties.Role) != Role.Tab }
                val rail = nodes.any { it.tab("主页") }
                val navigationReady = when {
                    shelf == null -> selected(if (rail) "主页" else "首页")
                    !rail -> selected("我的")
                    shelf == "本地" -> selected("我的音乐")
                    // A short landscape rail may scroll the shortcut out of view. The library's
                    // own tab must remain selected and no main entry should also be active.
                    else -> !selected("我的音乐") && !selected("主页") && !selected("我的") &&
                        nodes.filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
                            it.navigationLabel(shelf) }.all { it.config.getOrNull(SemanticsProperties.Selected) == true }
                }
                val ready = window != null && window !== replaced && window.hasWindowFocus() &&
                    (orientation == null || actual == orientation) && mounted && navigationReady &&
                    (shelf == null || selected(shelf))
                if (ready && candidate === window) {
                    if (SystemClock.elapsedRealtime() - since >= 250) return@runBlocking checkNotNull(window)
                } else {
                    candidate = if (ready) window else null
                    since = SystemClock.elapsedRealtime()
                }
                seen = "orientation=$actual mounted=$mounted home=${selected(if (rail) "主页" else "首页")} music=${selected("我的音乐")} " +
                    "local=${selected("本地")} likes=${selected("本机喜欢")} recent=${selected("最近播放")}"
                delay(40)
            } while (SystemClock.elapsedRealtime() < end)
            error("Expected $title/$shelf orientation=$orientation, $seen")
        }

    @Test fun defaultAndAccountFavoritesReturnHomeWithoutLogin() = isolated {
        // Leave a stale in-process selection. A new host must consult the missing disk key.
        save(StartupPage.LOCAL_LIKES)
        runBlocking(Dispatchers.IO) {
            importLock.withLock { check(Catalog.prefs.edit().remove(StartupPage.PREFERENCE).commit()) }
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitPage()
            assertFalse(Catalog.prefs.contains(StartupPage.PREFERENCE))
        }
        save(StartupPage.FAVORITES)
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitPage()
            // Guest fallback is a routing decision. Do not overwrite a future signed-in launch.
            assertEquals(StartupPage.FAVORITES.value, Catalog.prefs.getString(StartupPage.PREFERENCE, null))
        }
    }

    @Test fun localDestinationsAndManualNavigationSurviveRotationAndRecreation() = isolated {
        save(StartupPage.LOCAL)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitPage("本地")
            scenario.choose("最近播放")
            awaitPage("最近播放")
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            val first = awaitPage("最近播放")
            var requested = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            var original = Configuration.ORIENTATION_UNDEFINED
            scenario.onActivity {
                requested = it.requestedOrientation
                original = it.resources.configuration.orientation
            }
            val landscape = original == Configuration.ORIENTATION_PORTRAIT
            val target = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
            try {
                scenario.onActivity {
                    it.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                awaitPage("最近播放", target, replaced = first)
            } finally {
                scenario.onActivity { it.requestedOrientation = requested }
            }
            awaitPage("最近播放", original)
            scenario.choose("首页")
            awaitPage()
            save(StartupPage.LOCAL_LIKES)
            val manual = awaitPage()
            lateinit var style: WindowAppearance
            scenario.onActivity {
                style = checkNotNull(ViewModelProvider(it)[BrowserHost::class.java].appearance.value)
                assertTrue(style.choice.archived.isEmpty())
            }
            scenario.recreate()
            awaitPage(replaced = manual)
            scenario.onActivity {
                assertSame(style, ViewModelProvider(it)[BrowserHost::class.java].appearance.value)
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitPage("本机喜欢")
        }
    }
}

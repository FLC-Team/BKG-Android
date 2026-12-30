package cn.flc.bk.player

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import cn.flc.bk.SongArtist
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the real label and gesture boundary without loading a cover, lyrics or audio. */
@RunWith(AndroidJUnit4::class)
class PlayerSongLabelDeviceTest {
    private val credits = listOf(SongArtist("甲", "17"), SongArtist("乙", "19"))
    private val song = Track("kg::314:27", "合成色卡", "甲、乙", audioId = "314", albumId = "27", artists = credits)
    private val normal = PlaybackState(listOf(song, song), currentIndex = 0, playbackTurn = 31L)
    private enum class Mode { PHONE, SHORT, COVERED, PREVIEW, EXIT, PENDING, REPLAY, CLOUD, SMALL, WIDE }

    private var mode by mutableStateOf(Mode.PHONE)
    private var presented: Mode? = null
    private var live = normal
    private var scale = 1f
    private lateinit var view: View
    private lateinit var input: InputModeManager
    private var area = Rect.Zero
    private var opened = 0
    private var details = 0
    private var skips = 0
    private val selected = mutableListOf<Pair<Track, SongArtist>>()

    @Composable
    private fun Content() {
        view = LocalView.current
        input = LocalInputModeManager.current
        val screen = mode
        val state = when (screen) {
            Mode.REPLAY -> normal.copy(playbackTurn = 32)
            Mode.PENDING -> normal.copy(pending = song)
            Mode.CLOUD -> normal.copy(queue = listOf(song.copy(id = "cloud:123")))
            else -> normal
        }
        val capsule = screen == Mode.WIDE || screen == Mode.SMALL
        val layout = when {
            capsule -> null
            screen == Mode.SHORT -> PlayerLayout(900f, 212f, 1f, false)
            else -> PlayerLayout(290f, 640f, 1.8f, false)
        }
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            // The width here is what remains after transport, quality and favorite controls.
            scale = minOf(constraints.maxWidth / 370f, constraints.maxHeight / 340f)
            val width = if (screen == Mode.WIDE || screen == Mode.SHORT) 330.dp else 130.dp
            CompositionLocalProvider(
                LocalDensity provides Density(scale, if (screen == Mode.PHONE) 1.8f else 1f),
                LocalLayoutDirection provides LayoutDirection.Ltr,
                LocalPlayerMotion provides false,
                LocalPlayerPreview provides (screen == Mode.PREVIEW),
                LocalPlayerActive provides (screen != Mode.EXIT)
            ) {
                MaterialTheme {
                    val surface = Modifier.width(width).onGloballyPositioned { area = it.boundsInRoot() }
                    Box(if (!capsule) surface else surface.heightIn(min = 48.dp)
                        .playerSwipe(song.id, 0, up = { opened++ }, previous = { skips++ }, next = { skips++ })
                        .clickable { opened++ }, contentAlignment = Alignment.Center) {
                        PlayerSongLabel(state, checkNotNull(state.current), layout,
                            onArtist = { track, artist -> selected.add(track to artist) },
                            information = { details++ }, covered = screen == Mode.COVERED,
                            capsuleWidth = if (screen == Mode.WIDE) 670.dp else 320.dp, live = { live })
                    }
                }
            }
        }
        if (LocalWindowInfo.current.isWindowFocused) SideEffect { live = state; presented = screen }
    }

    private fun node(label: String, item: SemanticsNode = (view as RootForTest).semanticsOwner.rootSemanticsNode): SemanticsNode? {
        val config = item.config
        if (config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
            config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true) return item
        return item.children.firstNotNullOfOrNull { node(label, it) }
    }

    private fun link() = checkNotNull(node("查看歌手 乙"))
    private fun click() = checkNotNull(link().config[SemanticsActions.OnClick].action)

    private fun withLabel(test: (ActivityScenario<MainActivity>) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent { Content() }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.show(Mode.PHONE)
                test(scenario)
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            instrumentation.setInTouchMode(true)
        }
    }

    private fun ActivityScenario<MainActivity>.show(next: Mode) {
        onActivity { mode = next }
        await("Missing player label for $next") { presented == next && !area.isEmpty }
    }

    private fun ActivityScenario<MainActivity>.await(message: String, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 5000L
        do {
            var displayed = false
            onActivity { displayed = condition() }
            if (displayed) {
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                return
            }
            SystemClock.sleep(20)
        } while (SystemClock.elapsedRealtime() < end)
        fail(message)
    }

    @Test fun narrowTitleAndArtistHaveDistinctTargetsAndRetiredActionsAreInert() = withLabel { scenario ->
        lateinit var stale: () -> Boolean
        scenario.onActivity {
            val title = checkNotNull(node(song.title))
            assertTrue(title.boundsInRoot.height >= 48 * scale - 1)
            assertTrue(link().boundsInRoot.height >= 48 * scale - 1)
            assertTrue(title.boundsInRoot.bottom <= link().boundsInRoot.top + 1)
            assertTrue(checkNotNull(title.config[SemanticsActions.OnClick].action).invoke())
            stale = click()
            assertTrue(stale())
            assertEquals(1, details)
            assertEquals(listOf(song to credits[1]), selected)
            // The service can publish a new turn, row or pending song before recomposition.
            live = normal.copy(playbackTurn = 32)
            stale()
            live = normal.copy(currentIndex = 1)
            stale()
            live = normal.copy(pending = song)
            stale()
            live = normal
            assertEquals(1, selected.size)
        }
        for (blocked in listOf(Mode.COVERED, Mode.PREVIEW, Mode.EXIT, Mode.PENDING)) {
            scenario.show(blocked)
            scenario.onActivity {
                assertTrue(link().config.contains(SemanticsProperties.Disabled))
                stale()
                assertEquals(1, selected.size)
            }
        }
        scenario.show(Mode.PHONE)
        // Clickable song credits participate in keyboard focus only outside touch mode.
        // The window and Compose can observe the mode change on different frames.
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        scenario.await("Keyboard input did not reach the artist links") {
            view.hasWindowFocus() && !view.isInTouchMode && input.inputMode == InputMode.Keyboard &&
                !link().config.contains(SemanticsProperties.Disabled)
        }
        scenario.onActivity {
            stale()
            assertEquals(1, selected.size)
            stale = click()
            assertTrue("Artist rejected keyboard focus", checkNotNull(link().config[SemanticsActions.RequestFocus].action).invoke())
        }
        scenario.await("Second artist did not receive focus") {
            link().config.getOrNull(SemanticsProperties.Focused) == true
        }
        scenario.onActivity {
            assertTrue("Artist did not handle Space", view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE)))
        }
        scenario.show(Mode.REPLAY)
        scenario.onActivity {
            view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE))
            stale()
            assertEquals(1, selected.size)
            assertTrue(click()())
            assertEquals(2, selected.size)
        }
        scenario.show(Mode.SHORT)
        scenario.onActivity {
            assertTrue(node(song.title)!!.boundsInRoot.right <= node("查看歌手 甲")!!.boundsInRoot.left)
            assertTrue(click()())
            assertEquals(3, selected.size)
        }
        scenario.show(Mode.CLOUD)
        scenario.onActivity {
            assertNull(node("查看歌手 乙"))
            assertNotNull(node(song.artist))
        }
    }

    @Test fun capsuleArtistDragDoesNotSkipOrExpandButVerticalAndTitleGesturesStillWork() = withLabel { scenario ->
        scenario.show(Mode.WIDE)
        scenario.onActivity {
            val artist = link().boundsInRoot.center
            val title = Offset(area.left + 24 * scale, area.center.y)
            gesture(artist)
            assertEquals(listOf(song to credits[1]), selected)
            // This list fits in its viewport, so there is no scroll consumption at either end.
            gesture(artist, dx = 65)
            gesture(artist, dx = -65)
            assertEquals(1, selected.size)
            assertEquals(0, opened)
            assertEquals(0, skips)
            gesture(artist, dy = -68)
            assertEquals(1, opened)
            gesture(title)
            assertEquals(2, opened)
            gesture(title, dx = 74)
            assertEquals(1, skips)
            assertEquals(1, selected.size)
        }
        scenario.show(Mode.SMALL)
        scenario.onActivity {
            assertNull(node("查看歌手 甲"))
            assertNotNull(node(song.artist))
            gesture(area.center)
            assertEquals(3, opened)
            gesture(area.center, dx = -55)
            assertEquals(2, skips)
            assertEquals(0, details)
        }
    }

    private fun gesture(from: Offset, dx: Int = 0, dy: Int = 0) {
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, amount: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                from.x + dx * scale * amount, from.y + dy * scale * amount, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, 0f)
        if (dx != 0 || dy != 0) {
            send(MotionEvent.ACTION_MOVE, .4f)
            send(MotionEvent.ACTION_MOVE, 1f)
        }
        send(MotionEvent.ACTION_UP, 1f)
    }
}

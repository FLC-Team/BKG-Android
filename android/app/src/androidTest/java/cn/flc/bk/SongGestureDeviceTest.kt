package cn.flc.bk

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Track
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Both directions only reveal actions. No account, playback or file writes. */
@RunWith(AndroidJUnit4::class)
class SongGestureDeviceTest {
    @Test fun swipeRetractOutsideTapCoverRangeAndThumbStayIndependent() {
        val guest = runBlocking { withTimeout(5000) { Catalog.active.filterNotNull().first() } }
        assumeTrue(guest.login == null)
        val songs = (0 until 100).map { Track("fixture:$it", "样本 $it") }
        val input = SongListInput(mutableStateOf(""), mutableStateOf(emptySet()))
        lateinit var view: View
        lateinit var list: LazyListState
        var host: SongGestures? = null
        var area = Rect.Zero
        var dp = 1f
        var played = 0
        val manager = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                list = rememberLazyListState()
                view = LocalView.current
                dp = LocalDensity.current.density
                val model = viewModel<BrowseModel>()
                val selection = rememberSongSelection(input, songs, songs)
                val prefs = GesturePreferences(swipeRight = SongSwipeAction.Actions, strength = TouchStrength.Off)
                CompositionLocalProvider(LocalWindowMotion provides false, LocalGesturePreferences provides prefs) {
                    MaterialTheme {
                        Box(Modifier.size(350.dp, 430.dp).onGloballyPositioned { area = it.boundsInRoot() }) {
                            SongGestureList(list, selection, songs, 0, null, false, { selection.current }) {
                                host = LocalSongGestures.current
                                LazyColumn(Modifier.fillMaxSize(), state = list,
                                    contentPadding = PaddingValues(horizontal = 20.dp)) {
                                    itemsIndexed(songs) { index, song ->
                                        SongRow(song, model, false, {}, selected = song.id in selection.ids,
                                            select = { selection.toggle(song.id) }, selecting = selection.ids.isNotEmpty(),
                                            slot = index, swipeCurrent = { selection.current }) { played++ }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        manager.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(reason: String, test: () -> Boolean) {
                    val limit = SystemClock.elapsedRealtime() + 5000
                    do {
                        var ok = false
                        scenario.onActivity { ok = test() }
                        if (ok) return
                        SystemClock.sleep(25L)
                    } while (SystemClock.elapsedRealtime() < limit)
                    fail(reason)
                }
                fun center(index: Int): Float {
                    val row = list.layoutInfo.visibleItemsInfo.single { it.index == index }
                    return area.top + row.offset + row.size / 2f
                }
                fun touch(x: Float, y: Float, vararg moves: Pair<Float, Float>) {
                    val start = SystemClock.uptimeMillis()
                    val finger = MotionEvent.PointerProperties().apply {
                        id = 0
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    }
                    fun dispatch(action: Int, px: Float, py: Float) {
                        val coords = MotionEvent.PointerCoords().apply {
                            this.x = px
                            this.y = py
                            pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f
                            size = 1f
                        }
                        val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, 1, arrayOf(finger),
                            arrayOf(coords), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    dispatch(MotionEvent.ACTION_DOWN, x, y)
                    moves.forEach { (mx, my) -> dispatch(MotionEvent.ACTION_MOVE, mx, my) }
                    dispatch(MotionEvent.ACTION_UP, moves.lastOrNull()?.first ?: x, moves.lastOrNull()?.second ?: y)
                }
                await("Phone song list") {
                    host != null && area.width > 0 && view.hasWindowFocus() && list.layoutInfo.visibleItemsInfo.size >= 4
                }
                scenario.onActivity {
                    val x = area.center.x
                    val y = center(1)
                    touch(x, y, x - 90 * dp to y, x - 90 * dp to center(2))
                    assertNull(host?.open)
                    assertEquals(0, played)
                    touch(x, y, x - 90 * dp to y, x - 4 * dp to y)
                    assertNull(host?.open)
                    assertEquals(0, played)
                    touch(x, y, x - 100 * dp to y)
                }
                await("Swipe exposes the shortcut row") { host?.open != null }
                scenario.onActivity {
                    touch(area.center.x, center(2))
                    assertEquals(0, played)
                    assertNull(host?.open)
                    input.selected.value = setOf(songs[0].id)
                }
                await("Cover selection mode") { host?.selecting == true }
                scenario.onActivity {
                    val x = area.left + 46 * dp
                    touch(x, center(1), x to center(3), x to center(2))
                }
                await("Reverse drag restores the fourth song") {
                    input.selected.value == songs.take(3).map { it.id }.toSet()
                }
                scenario.onActivity {
                    val x = area.right - 9 * dp
                    touch(x, area.top + 36 * dp, x to area.center.y)
                }
                await("The thumb scrubs without tapping a song") { list.firstVisibleItemIndex > 25 }
                scenario.onActivity { list.requestScrollToItem(songs.lastIndex) }
                await("Thumb at bottom") { !list.canScrollForward }
                val lastPage = list.firstVisibleItemIndex
                scenario.onActivity {
                    val x = area.right - 9 * dp
                    val y = area.bottom - 36 * dp
                    touch(x, y, x to y - (area.height - 72 * dp) * .04f)
                }
                await("A small reverse drag must leave the last page") {
                    list.canScrollForward && list.firstVisibleItemIndex in (lastPage - 6)..(lastPage - 2)
                }
                scenario.onActivity {
                    assertEquals(0, played)
                    assertEquals(3, input.selected.value.size)
                }
            }
        } finally {
            manager.removeLifecycleCallback(hook)
        }
    }
}

package cn.flc.bk

import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Playback
import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.CollectionInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Compare equal distances and numbers of new rows on the same offline emulator.
 * These are UI frame callback intervals, not panel presentation timestamps.
 */
@RunWith(AndroidJUnit4::class)
class SongScrollCadenceDeviceTest {
    @Test fun fastScrollThroughSyntheticCatalogue() = measure(cards = false)
    @Test fun fastScrollThroughCards() = measure(cards = true)

    private fun measure(cards: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(Build.HARDWARE == "ranchu" &&
            Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1)
        val guest = runBlocking { withTimeout(5_000) { Catalog.active.filterNotNull().first() } }
        assumeTrue(guest.login == null && !Playback.state.value.sessionActive)
        val songs = (1..1001).map { index ->
            Track("kg::$index:7", "合成曲目 $index", "演唱者、合作者", "测试专辑", durationMs = 90_000,
                audioId = index.toString(), albumId = "7", vip = index % 3 == 0)
        }
        val albums = if (cards) songs.map { CollectionInfo(it.id, it.title, "") } else emptyList()
        val finished = CountDownLatch(1)
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                val model = viewModel<BrowseModel>(key = "scroll-cadence")
                val browser = remember(model) { model.also { it.viewModelScope.cancel() } }
                val list = rememberLazyListState()
                val view = LocalView.current
                val step = with(LocalDensity.current) { 60.dp.toPx() }
                MaterialTheme {
                    if (cards) RevealColumn(state = list, contentPadding = PaddingValues(18.dp)) {
                        items(albums.size) { index -> CardRow(albums[index], "测试专辑") {} }
                    } else SongList(browser, songs, emptyList(), {}, "guest:scroll-cadence", list,
                        header = { Text("滚动测试") })
                }
                LaunchedEffect(list) {
                    val count = if (cards) albums.size else songs.size + 3
                    snapshotFlow { list.layoutInfo.totalItemsCount }.first { it == count }
                    delay(600)
                    list.scroll {
                        repeat(80) { withFrameNanos { }; scrollBy(step) }
                        repeat(3) { pass ->
                            val first = list.firstVisibleItemIndex
                            val intervals = LongArray(180)
                            var last = withFrameNanos { it }
                            for (i in intervals.indices) {
                                scrollBy(step)
                                val now = withFrameNanos { it }
                                intervals[i] = now - last
                                last = now
                            }
                            val rows = list.firstVisibleItemIndex - first
                            check(rows > 0 && view.hasWindowFocus())
                            intervals.sort()
                            Log.i("BKScroll", "cards=$cards pass=$pass rows=$rows hz=${view.display.refreshRate} " +
                                "meanUs=${intervals.average().toLong() / 1000} p95Us=${intervals[170] / 1000} " +
                                "over12ms=${intervals.count { it > 12_000_000 }} of ${intervals.size}")
                        }
                    }
                    finished.countDown()
                }
            }
        }
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                assertTrue("No completed scroll sample", finished.await(45, TimeUnit.SECONDS))
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }
}

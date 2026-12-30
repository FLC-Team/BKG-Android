package cn.flc.bk

import android.database.sqlite.SQLiteDiskIOException
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Track
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated Room invalidations drive a real Compose notice. The synthetic read fault
 * occurs after the replacement was committed, before that result reaches the observer.
 */
@RunWith(AndroidJUnit4::class)
class LibraryReadDeviceTest {
    private fun SemanticsNode.find(match: (SemanticsNode) -> Boolean): SemanticsNode? =
        if (match(this)) this else children.firstNotNullOfOrNull { it.find(match) }

    @Test fun failedShelfUpdateRetainsRowsUntilVisibleRetryResubscribes() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, MusicDb::class.java).build()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val shelf = "guest:liked"
        val previous = Track("fixture:1", "原始条目")
        val interrupted = previous.copy(title = "读取中断的版本")
        val latest = previous.copy(title = "重试时的版本")
        val gate = CompletableDeferred<Unit>()
        val subscriptions = AtomicInteger()
        val reports = CopyOnWriteArrayList<Exception>()
        val fault = SQLiteDiskIOException("Synthetic Room read")
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        var root: RootForTest? = null
        try {
            val dao = db.library()
            dao.save(listOf(Entry(shelf, 1, previous)))
            val read = observeLibrary(scope, "本机喜欢", current = { true }, report = { reports.add(it) }) {
                val attempt = subscriptions.incrementAndGet()
                dao.shelf(shelf).onEach { rows ->
                    if (attempt == 1 && rows == listOf(interrupted)) throw fault
                    // Make the interim state observable even on a very fast in-memory query.
                    if (attempt == 2) gate.await()
                }
            }
            val created = ActivityLifecycleCallback { activity, stage ->
                if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                    root = LocalView.current as RootForTest
                    val result by read.collectAsStateWithLifecycle()
                    MaterialTheme {
                        Column(Modifier.width(280.dp).windowInsetsPadding(WindowInsets.safeDrawing)) {
                            result.issue?.let { LibraryReadNotice(it) }
                            result.value?.forEach { Text(it.title) }
                        }
                    }
                }
            }
            monitor.addLifecycleCallback(created)
            try {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    fun tree() = root?.semanticsOwner?.rootSemanticsNode
                    fun text(label: String) = tree()?.find { item ->
                        item.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
                    }
                    suspend fun await(label: String, condition: () -> Boolean) {
                        val ok = withTimeoutOrNull(5_000) {
                            var ready = false
                            while (!ready) {
                                scenario.onActivity { ready = condition() }
                                if (!ready) delay(20)
                            }
                            true
                        }
                        assertTrue("$label: subscriptions=${subscriptions.get()}, reports=${reports.size}", ok == true)
                    }
                    await("initial read") { read.value.available && text(previous.title) != null }
                    dao.save(listOf(Entry(shelf, 2, interrupted)))
                    await("retained failure") {
                        text("“本机喜欢”更新失败，仍显示上次读取的内容") != null &&
                            text("重试") != null && text(previous.title) != null &&
                            text(interrupted.title) == null && tree()?.find {
                                it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite
                            } != null
                    }
                    assertEquals(listOf(previous), read.value.value)
                    assertTrue(read.value.issue?.retained == true)
                    assertTrue(reports.singleOrNull() is SQLiteDiskIOException)
                    // A retry must query the current database, even if another write happened
                    // while the failed observer was waiting for a deliberate user action.
                    dao.save(listOf(Entry(shelf, 3, latest)))
                    scenario.onActivity {
                        assertEquals(1, subscriptions.get())
                        val button = checkNotNull(text("重试"))
                        assertTrue(button.config[SemanticsActions.OnClick].action?.invoke() == true)
                    }
                    await("retry in progress") {
                        subscriptions.get() == 2 && text("正在重新读取本机喜欢…") != null &&
                            text("重试") == null && text(previous.title) != null && text(latest.title) == null
                    }
                    gate.complete(Unit)
                    await("fresh rows") {
                        read.value.available && text(latest.title) != null && text(previous.title) == null &&
                            text("重试") == null && text("正在重新读取本机喜欢…") == null
                    }
                    assertEquals(listOf(latest), read.value.value)
                    dao.deleteShelf(shelf)
                    await("confirmed empty result on the same subscription") {
                        read.value.available && read.value.value?.isEmpty() == true && text(latest.title) == null
                    }
                    assertEquals(2, subscriptions.get())
                    assertEquals(1, reports.size)
                }
            } finally {
                monitor.removeLifecycleCallback(created)
            }
        } finally {
            job.cancelAndJoin()
            db.close()
        }
    }
}

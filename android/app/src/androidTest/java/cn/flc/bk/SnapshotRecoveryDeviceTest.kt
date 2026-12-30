package cn.flc.bk

import android.database.sqlite.SQLiteFullException
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.CollectionInfo

/** Fail at the second Room transaction guard, after rows and header were staged.
 * No real disk is filled, and all metadata and playback IDs are synthetic.
 */
@RunWith(AndroidJUnit4::class)
class SnapshotRecoveryDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    /** Simulate a clock adjustment and two concurrent readers against isolated Room storage. */
    @Test fun aLaterWindowWinsEvenWhenTheWallClockMovesBack() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, MusicDb::class.java).build()
        try {
            withTimeout(5000) { Catalog.active.filterNotNull().first() }
            val db = database.library()
            val sheet = Sheet(Kind.ALBUM, CollectionInfo("70001", "合成专辑", ""))
            val old = Results(listOf(Track("kg:a:1:1", "首版")), total = 1, page = 1)
            val fresh = Results(listOf(Track("kg:b:2:1", "新版")), total = 1, page = 1)
            val future = System.currentTimeMillis() + 86_400_000L
            db.snapshot(sheet, old.tracks)
            db.saveSheet(SavedSheet(sheet.key, sheet.item.title, "", future))
            suspend fun version() = checkNotNull(SnapshotVersion.capture(sheet.key, { throw it }) {
                db.savedAt(sheet.key)
            })
            val first = SnapshotRecovery { _, e -> throw e }
            val second = SnapshotRecovery { _, e -> throw e }
            val delayed = version()
            assertTrue(second.save(fresh, false, { true }, { db.savedAt(sheet.key) }, version()) {
                db.snapshot(sheet, it)
            })
            assertTrue(checkNotNull(db.savedAt(sheet.key)) > future)
            assertFalse(first.save(old, false, { true }, { db.savedAt(sheet.key) }, delayed) {
                db.snapshot(sheet, it)
            })
            assertEquals(fresh.tracks, db.shelf(sheet.key).first())
            val beforeCleanup = version()
            PlaylistSync.withSnapshotLock {
                val selected = db.snapshotSummaries(sheet.owner, emptyList())
                assertEquals(1, selected.size)
                db.removeSnapshots(sheet.owner, selected, emptyList()) { true }
            }
            assertFalse(first.save(old, false, { true }, { db.savedAt(sheet.key) }, beforeCleanup) {
                db.snapshot(sheet, it)
            })
            assertNull(db.savedAt(sheet.key))
            assertTrue(db.shelf(sheet.key).first().isEmpty())
        } finally {
            database.close()
        }
    }

    @Test fun rollbackKeepsTheOldListUntilTheVisibleRetryCommits() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, MusicDb::class.java).build()
        try {
            withTimeout(5000) { Catalog.active.filterNotNull().first() }
            val db = database.library()
            val sheet = Sheet(Kind.PLAYLIST, CollectionInfo("g_101", "合成歌单", ""))
            val before = listOf(Track("kg:old:1:1", "旧条目"))
            val fresh = Results(List(3) { Track("kg:new:$it:2", "新条目 $it") }, total = 3, page = 1)
            db.snapshot(sheet, before)
            val version = checkNotNull(db.savedAt(sheet.key))
            val issues = mutableListOf<String>()
            val state = SnapshotRecovery { stage, _ -> issues.add(stage) }
            val initial = checkNotNull(SnapshotVersion.capture(sheet.key, { throw it }) { db.savedAt(sheet.key) })
            var checks = 0
            suspend fun save(retry: Boolean) = state.save(fresh, retry, { true }, { db.savedAt(sheet.key) }, initial) {
                db.snapshot(sheet, it) {
                    if (!retry && ++checks == 2) throw SQLiteFullException("Synthetic transaction failure")
                    true
                }
            }
            assertFalse(save(false))
            assertEquals(2, checks)
            assertEquals(listOf("save"), issues)
            assertEquals(before, db.shelf(sheet.key).first())
            assertEquals(version, db.savedAt(sheet.key))
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            var root: RootForTest? = null
            val result = CompletableDeferred<Boolean>()
            val created = ActivityLifecycleCallback { activity, stage ->
                if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                    root = LocalView.current as RootForTest
                    val scope = rememberCoroutineScope()
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.4f)) {
                        MaterialTheme {
                            Column(Modifier.width(290.dp).windowInsetsPadding(WindowInsets.safeDrawing)) {
                                SnapshotNotice(state, fresh) { scope.launch { result.complete(save(true)) } }
                                Text(fresh.tracks.first().title)
                            }
                        }
                    }
                }
            }
            monitor.addLifecycleCallback(created)
            try {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    fun find(text: String) = root?.semanticsOwner?.rootSemanticsNode?.tree()?.firstOrNull {
                        it.config.getOrNull(SemanticsProperties.Text)?.any { body -> body.text.contains(text) } == true
                    }
                    suspend fun await(condition: () -> Boolean) = withTimeout(5000) {
                        while (true) {
                            var ready = false
                            scenario.onActivity { ready = condition() }
                            if (ready) break
                            delay(20)
                        }
                    }
                    await { find("未能保存") != null && find("重试保存") != null && find("新条目 0") != null }
                    scenario.onActivity {
                        val button = checkNotNull(find("重试保存"))
                        assertTrue(button.config[SemanticsActions.OnClick].action?.invoke() == true)
                    }
                    assertTrue(withTimeout(5000) { result.await() })
                    await { find("未能保存") == null && find("重试保存") == null && find("新条目 0") != null }
                    assertEquals(fresh.tracks, db.shelf(sheet.key).first())
                    assertTrue(checkNotNull(db.savedAt(sheet.key)) > version)
                }
            } finally {
                monitor.removeLifecycleCallback(created)
            }
        } finally {
            database.close()
        }
    }
}

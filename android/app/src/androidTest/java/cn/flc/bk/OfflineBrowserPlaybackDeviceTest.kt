package cn.flc.bk

import android.net.ConnectivityManager
import android.provider.Settings
import android.view.inspector.WindowInspector
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.SilentPair
import cn.flc.bk.player.Track
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt in on a disposable, offline, silent-pair guest only. Drive the real window, Room
 * directory, file verifier and playback service. Do not replace the activity content.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class OfflineBrowserPlaybackDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun offline() {
        check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(app.getSystemService(ConnectivityManager::class.java)!!.activeNetwork == null)
    }

    private fun SemanticsNode.tree(): Sequence<SemanticsNode> =
        sequenceOf(this) + children.asSequence().flatMap { it.tree() }

    private fun nodes() = WindowInspector.getGlobalWindowViews().asSequence()
        .filter { it.isShown && it.hasWindowFocus() }.flatMap { it.allViews }
        .filterIsInstance<RootForTest>().flatMap { it.semanticsOwner.rootSemanticsNode.tree() }

    private fun SemanticsNode.has(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
            config.getOrNull(SemanticsActions.OnClick)?.label == label

    private fun SemanticsNode.tab(label: String) =
        config.getOrNull(SemanticsProperties.Role) == Role.Tab &&
            (has(label) || config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true)

    private suspend fun waitFor(label: String, ready: () -> Boolean) {
        check(withTimeoutOrNull(10_000) {
            while (!ready()) delay(40)
            true
        } == true) { "Offline browser timed out at $label" }
    }

    /** Ignore unrelated side shortcuts when targeting a tab. */
    private suspend fun click(label: String, tab: Boolean = false) {
        waitFor(label) {
            val node = nodes().singleOrNull {
                (if (tab) it.tab(label) else it.has(label)) &&
                    !it.config.contains(SemanticsProperties.Disabled) &&
                    it.config.getOrNull(SemanticsActions.OnClick)?.action != null
            } ?: return@waitFor false
            assertTrue(label, node.config[SemanticsActions.OnClick].action!!.invoke())
            true
        }
    }

    private data class Fixture(val header: SavedSheet, val rows: List<Track>)

    /** First occurrence comes from the newest sheet. Two of ten entries are shared, each
     * with a different playlist occurrence ID. All eight recordings use only verified silence.
     */
    private fun shelves(hash: String): List<Fixture> {
        val seed = Random.nextInt(1_000_000_000, 1_999_999_000)
        val now = System.currentTimeMillis()
        val titles = listOf("风从松林来", "山间薄雾", "潮汐手札", "小径回声", "一树晴空", "蓝色港湾", "午后航线", "灯塔晚风")
        val names = listOf("云屿", "青苔", "纸鸢", "南桥")
        fun shelf(number: Int, title: String, indices: List<Int>) = Fixture(
            SavedSheet("guest:sheet:PLAYLIST:${seed + number}", title, "", now + number),
            indices.map { i ->
                val audio = (seed + 100 + i).toString()
                val album = (seed + 200 + i / 4).toString()
                Track("kg:$hash:$audio:$album", titles[i], names[i % names.size],
                    if (i < 4) "林间光影" else "远方蓝调", durationMs = 90_000L,
                    hash = hash, albumId = album, audioId = audio, fileId = (seed + number * 10 + i).toString())
                    .asPlaylistRow()
            }
        )
        return listOf(shelf(1, "沿海漫步", listOf(0, 2, 5, 6, 7)), shelf(2, "松间手记", (0..4).toList()))
    }

    /** Caller holds the snapshot lock. Only clean up verified test keys, including a failed
     * insert where the entries committed but the header was never installed.
     */
    private suspend fun Library.removeFixtures(added: List<Fixture>) {
        for ((header, rows) in added) {
            val live = offlineSongHeader("guest", header.shelf)
            check(live == null || live == OfflineList(header, rows.size))
            val songs = storedSheetTracks(header.shelf)
            check(songs.isEmpty() || songs == rows)
            if (songs.isNotEmpty()) drop(header.shelf)
            if (live != null) forgetSheet(header.shelf)
            check(savedAt(header.shelf) == null && storedSheetTracks(header.shelf).isEmpty())
        }
    }

    private suspend fun playing(label: String, ready: (PlaybackState) -> Boolean) =
        withTimeoutOrNull(10_000) { Playback.state.first(ready) } ?: error("Timed out at $label")

    private suspend fun restore(initial: PlaybackState) {
        try {
            Playback.playAll(initial.queue, initial.currentIndex)
            playing("restore files") {
                it.playing && it.pending == null && it.currentIndex == initial.currentIndex &&
                    it.queue == initial.queue && !it.localOnly && !it.localMatch
            }
            Playback.toggle()
            playing("pause files") { !it.playing && !it.playWhenReady }
            Playback.seek(initial.positionMs)
            playing("restore position") { it.positionMs == initial.positionMs }
        } finally {
            Playback.exitPlayback()
            delay(500)
        }
        val end = Playback.state.value
        check(end.queue == initial.queue && end.currentIndex == initial.currentIndex)
        check(end.positionMs == initial.positionMs && end.mode == initial.mode && end.upcoming == initial.upcoming)
        check(!end.sessionActive && !end.playWhenReady && !end.playing && !end.localOnly && end.pending == null)
    }

    @Test fun mergedOfflineShelvesOpenExactlyOneLocalRecording() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("indexFixture") == "silent-pair")
        SilentPair.requireEmulator()
        val inspect = args.getString("inspectOfflineSeconds")?.toIntOrNull()?.coerceIn(0, 15) ?: 0
        offline()
        val session = runBlocking(Dispatchers.Main) {
            withTimeout(10_000) {
                val guest = checkNotNull(Catalog.active.first { it != null })
                check(guest.owner == "guest" && guest.login == null && guest.isCurrentSession())
                Playback.restoredScope.first { it?.matches(guest.owner, guest.login) == true }
                SilentPair.verify(Playback.state.value)
                guest
            }
        }
        val initial = Playback.state.value
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.Main) {
                fun isolated() {
                    offline()
                    check(session.isCurrentSession())
                }
                isolated()
                check(initial == Playback.state.value)
                val db = Catalog.db
                val files = db.localTracks()
                check(files.size == 2 && files.all { file ->
                    initial.queue.any { it.id == file.id && it.uri == file.uri }
                })
                val audio = checkNotNull(app.localFingerprint(files.first()))
                val expected = files.map { LocalIndexEntry("guest", it.id, audio.hash, audio.digest, audio.bytes) }.toSet()
                val index = session.localAudio
                val fixtures = shelves(audio.hash)
                val song = fixtures.last().rows.first()
                PlaylistSync.withSnapshotLock {
                    val original = db.offlineRows("guest").first()
                    check(db.storedLocalIndex("guest").first().isEmpty())
                    val added = mutableListOf<Fixture>()
                    var selected = false
                    try {
                        // Direct test-only inserts avoid the normal 10-list eviction policy.
                        for (fixture in fixtures) {
                            val (header, rows) = fixture
                            isolated()
                            check(db.savedAt(header.shelf) == null && db.storedSheetTracks(header.shelf).isEmpty())
                            added += fixture
                            db.save(rows.mapIndexed { i, row -> Entry(header.shelf, header.added - i, row) })
                            db.saveSheet(header)
                        }
                        isolated()
                        assertEquals(LocalIndexResult(2, 0), index.update(false) {})
                        withTimeout(5_000) { index.candidates.first { it?.files == 2 && it.recordings == 1 } }
                        check(db.storedLocalIndex("guest").first().toSet() == expected)
                        waitFor("main navigation") { nodes().any { it.tab("首页") || it.tab("主页") } }
                        if (nodes().any { it.tab("主页") }) {
                            click("我的音乐", tab = true)
                        } else {
                            click("我的", tab = true)
                            click("我的音乐")
                        }
                        click("离线歌单", tab = true)
                        click("查看匹配歌曲")
                        val pick = "本机播放第 1 首 ${song.title}"
                        waitFor("merged song and both sources") {
                            val displayed = nodes().toList()
                            displayed.any { it.has("8 首") } && displayed.any {
                                it.has(pick) && it.has("来自 松间手记、沿海漫步")
                            }
                        }
                        if (inspect > 0) delay(inspect * 1_000L)
                        isolated()
                        check(Playback.state.value == initial)
                        selected = true
                        click(pick)
                        val live = playing("local-only browser playback") {
                            it.pending == null && it.current == song && it.playing && it.localOnly && it.localMatch
                        }
                        assertNull(live.current?.uri)
                        assertEquals(initial.currentIndex + 1, live.currentIndex)
                        check(live.queue == initial.queue.toMutableList().apply { add(live.currentIndex, song) })
                        waitFor("dialog dismissal") { nodes().any { it.has("查看匹配歌曲") } }
                    } finally {
                        withContext(NonCancellable) {
                            check(session.isCurrentSession())
                            try {
                                if (selected) restore(initial)
                            } finally {
                                try {
                                    val owned = db.storedLocalIndex("guest").first()
                                    if (owned.isNotEmpty()) {
                                        check(owned.toSet() == expected)
                                        index.update(true) {}
                                    }
                                    check(db.storedLocalIndex("guest").first().isEmpty())
                                } finally {
                                    db.removeFixtures(added)
                                    check(db.offlineRows("guest").first() == original)
                                    check(db.localTracks() == files)
                                }
                            }
                        }
                    }
                    isolated()
                }
            }
        }
    }
}

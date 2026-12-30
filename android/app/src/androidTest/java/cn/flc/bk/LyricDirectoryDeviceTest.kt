package cn.flc.bk

import android.net.ConnectivityManager
import android.os.SystemClock
import android.provider.Settings
import android.view.inspector.WindowInspector
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.allViews
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.lyrics.AUTOMATIC_LYRIC
import cn.flc.bk.lyrics.LibrarySession
import cn.flc.bk.lyrics.LyricStore
import cn.flc.bk.lyrics.LyricTarget
import cn.flc.bk.lyrics.readLyricSettings
import cn.flc.bk.lyrics.supportedLyricScripts
import cn.flc.bk.player.Playback
import cn.flc.bk.player.SilentPair
import cn.flc.bk.player.Track
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real account-owned browser and dialogs on the offline silent-pair emulator. The third
 * recording is only an editor target. Never insert it into the library or player queue.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class LyricDirectoryDeviceTest {
    private fun offline() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(context.getSystemService(ConnectivityManager::class.java)!!.activeNetwork == null)
    }

    private fun SemanticsNode.tree(): Sequence<SemanticsNode> =
        sequenceOf(this) + children.asSequence().flatMap { it.tree() }

    private fun nodes() = WindowInspector.getGlobalWindowViews().firstOrNull { it.isShown && it.hasWindowFocus() }
        ?.allViews?.filterIsInstance<RootForTest>()?.flatMap { it.semanticsOwner.rootSemanticsNode.tree() }
        ?.toList().orEmpty()

    private fun SemanticsNode.matches(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
            config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true

    private fun List<SemanticsNode>.button(label: String) = singleOrNull {
        it.matches(label) && !it.config.contains(SemanticsProperties.Disabled) &&
            it.config.getOrNull(SemanticsActions.OnClick)?.action != null
    }

    @Test fun editAnotherRecordingFromTheDirectoryLeavesPausedPlaybackUntouched() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("lyricFixture") == "silent-pair")
        SilentPair.requireEmulator()
        offline()
        val guest = runBlocking {
            withTimeout(10_000) {
                val owner = checkNotNull(Catalog.active.first { it != null })
                check(owner.owner == "guest" && owner.login == null && owner.isCurrentSession())
                Playback.restoredScope.first { it?.matches(owner.owner, owner.login) == true }
                SilentPair.verify(Playback.state.value)
                owner
            }
        }
        val before = Playback.state.value
        val revision = Catalog.lyricRevision.value
        val id = UUID.randomUUID().toString()
        val song = Track("local:$id", "合成目录 $id", "合成署名", "合成专辑")
        val label = "合成版本 " + id.take(8)
        val source = "[00:01.00]测试标记甲\n[00:04.00]测试标记乙"
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val store = LyricStore(app.noBackupFilesDir, guest.owner, song.recordingId)
        val file = File(app.noBackupFilesDir, "lyric-library/${store.key}.bkl").toPath()
        val shelf = "${guest.owner}:lyrics"
        fun credit() = runBlocking { Catalog.db.storedTracks(shelf).first().singleOrNull { it.id == song.id } }
        fun unchanged() {
            check(guest.isCurrentSession())
            val state = Playback.state.value
            assertEquals(before.current?.title, state.current?.title)
            assertTrue(before.queue == state.queue && before.currentIndex == state.currentIndex)
            assertEquals(before.playbackTurn, state.playbackTurn)
            assertEquals(before.seekRevision, state.seekRevision)
            assertEquals(before.positionMs, state.positionMs)
            assertFalse(state.playing || state.playWhenReady || state.sessionActive || state.pending != null)
            assertEquals(revision, Catalog.lyricRevision.value)
        }
        check(before.queue.none { it.id == song.id } && Files.notExists(file))
        check(credit() == null && Catalog.linkedLyric(guest.owner, song) == null)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var model: BrowseModel
                scenario.onActivity {
                    unchanged()
                    model = ViewModelProvider(it)[BrowserHost::class.java].browser(guest)
                    check(model.lyricLibrary == null && !model.savedLyricsOpen)
                    model.openLyrics(LyricTarget.fixed(song))
                }

                // Poll the focused window only. During dialog transitions the activity
                // underneath may briefly have focus and contain unrelated search fields.
                fun await(step: String, ready: List<SemanticsNode>.() -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 8_000
                    do {
                        var found = false
                        scenario.onActivity {
                            unchanged()
                            found = nodes().ready()
                        }
                        if (found) return
                        SystemClock.sleep(30)
                    } while (SystemClock.uptimeMillis() < end)
                    fail("Lyric dialog did not reach $step")
                }
                fun visible(text: String) = await(text) { any { it.matches(text) } }
                fun press(text: String) {
                    await(text) { button(text) != null }
                    scenario.onActivity {
                        model.lyricLibrary?.let { target -> check(target.track == song && !target.followsPlayback) }
                        val node = checkNotNull(nodes().button(text))
                        assertTrue(node.config[SemanticsActions.OnClick].action?.invoke() == true)
                    }
                }
                fun fill(previous: String, value: String) {
                    fun field() = nodes().singleOrNull {
                        it.config.contains(SemanticsActions.SetText) &&
                            it.config.getOrNull(SemanticsProperties.EditableText)?.text == previous
                    }
                    await("editable field") { field() != null }
                    scenario.onActivity {
                        val set = checkNotNull(field()).config[SemanticsActions.SetText]
                        assertTrue(set.action?.invoke(AnnotatedString(value)) == true)
                    }
                    await("changed text") { any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == value } }
                }
                fun visit(previous: LibrarySession? = null): LibrarySession {
                    await("fixed recording") { any { it.matches(song.title) } && button("新建文本") != null }
                    lateinit var current: LibrarySession
                    scenario.onActivity {
                        val target = checkNotNull(model.lyricLibrary)
                        check(target.track == song && !target.followsPlayback)
                        current = model.lyricDrafts.bind(it, target) { model.lyricLibrary }
                        assertTrue(current.library.current())
                        if (previous != null) {
                            assertNotSame(previous, current)
                            assertNotSame(previous.library.target, target)
                            assertFalse(previous.library.current())
                            assertFalse(previous.beginPick())
                        }
                    }
                    if (previous != null) {
                        val retired = runCatching { runBlocking { previous.library.read() } }.exceptionOrNull()
                        assertTrue("A retired editor still has access", retired is CancellationException)
                    }
                    return current
                }

                val first = visit()
                press("新建文本")
                visible("另存歌词版本")
                fill("手写歌词", label)
                fill("", source)
                press("另存并使用")
                visible("已另存并使用新版本，原版本不变。")
                val saved = store.read(false)
                assertEquals(label, saved.versions.single().label)
                assertEquals(source, saved.version(saved.selected)?.text())
                check(credit() == song)
                press("完成")
                await("first editor dismissed") { none { it.matches(song.title) } }
                // Simulate a missing secondary index after successful book publication.
                runBlocking { Catalog.db.deleteEntry(shelf, song.id) }
                check(credit() == null)
                scenario.onActivity {
                    check(model.lyricLibrary == null && !first.library.current())
                    model.openLyrics(LyricTarget.fixed(song))
                }
                val repaired = visit(first)
                visible(label)
                check(credit() == song)
                assertTrue(store.read(false).matches(saved))
                press("完成")
                scenario.onActivity {
                    check(model.lyricLibrary == null && !repaired.library.current())
                    model.savedLyricsOpen = true
                }
                visible("关闭歌词库")
                fill("", song.title + "不匹配")
                visible("没有找到匹配的曲目。")
                fill(song.title + "不匹配", song.title)
                visible("1 个版本 · 手动选择")
                press(song.title)
                val second = visit(repaired)
                press(label)
                visible("版本预览")
                // Check display text independently of the source. ICU word breaks vary with
                // the device dictionary, but spacing never changes the underlying characters.
                val style = readLyricSettings(app, null)
                val marker = if (style.script == "traditional" && "traditional" in runBlocking { supportedLyricScripts() })
                    "測試標記" else "测试标记"
                for (suffix in listOf("甲", "乙")) {
                    await("preview of $marker$suffix") {
                        any { node ->
                            node.config.getOrNull(SemanticsProperties.Text)?.any {
                                val text = if (style.segmentLyrics) it.text.replace(" ", "") else it.text
                                text == marker + suffix
                            } == true
                        }
                    }
                }
                assertEquals(source, store.read(false).version(saved.selected)?.text())
                press("返回列表")
                press("完成")
                await("preserved directory filter") {
                    model.savedLyricsQuery == song.title && button(song.title) != null
                }
                assertTrue(store.read(false).matches(saved))
                press(song.title)
                val third = visit(second)
                press("移除 $label")
                visible("删除歌词副本？")
                press("删除副本")
                visible("已移除，恢复自动匹配")
                val empty = store.read(false)
                assertTrue(empty.versions.isEmpty() && !empty.linked && empty.selected == AUTOMATIC_LYRIC)
                check(credit() == null)
                press("完成")
                visible("没有找到匹配的曲目。")
                scenario.onActivity {
                    assertEquals(song.title, model.savedLyricsQuery)
                    assertFalse(third.library.current())
                }
                press("关闭歌词库")
                scenario.onActivity { check(!model.savedLyricsOpen && model.savedLyricsQuery.isEmpty()) }
            }
            offline()
            unchanged()
        } finally {
            // Removing the last version leaves an empty revision file. Only this UUID's
            // credit and private file were absent at entry, even on an assertion failure.
            if (credit() == song) runBlocking { Catalog.db.deleteEntry(shelf, song.id) }
            if (Files.exists(file)) {
                val book = store.read(false)
                check(!book.linked && book.versions.all { it.label == label && it.text() == source })
                Files.delete(file)
            }
            check(Files.notExists(file) && credit() == null)
        }
    }
}

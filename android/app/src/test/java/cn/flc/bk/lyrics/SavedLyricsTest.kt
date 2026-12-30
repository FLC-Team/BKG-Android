package cn.flc.bk.lyrics

import cn.flc.bk.LyricCreditRow
import cn.flc.bk.OfflineCredit
import cn.flc.bk.SongArtist
import cn.flc.bk.player.Track
import cn.flc.bk.recordingId
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SavedLyricsTest {
    @get:Rule val folder = TemporaryFolder()
    private val song = Track("kg:sample:1:2:entry:7", "相同标题", "一号歌手", "一号专辑",
        artists = listOf(SongArtist("合唱成员")))
    private val second = Track("local:synthetic", song.title, "另一位歌手")
    private val text = "[00:01]合成测试甲\n[00:04]合成测试乙"

    private fun save(owner: String, track: Track): LyricBook {
        val store = LyricStore(folder.root, owner, track.recordingId)
        val next = store.read(false).add("合成", text)
        return store.write(next) {}
    }

    private fun row(cursor: Long, track: Track) = LyricCreditRow(cursor,
        OfflineCredit(track.id, track.title, track.artist, track.album, track.artists))

    @Test fun oldKeysAndLinkedRecordsMatchAcrossPagesAndQueueEntriesWithoutProviderAccess() = runBlocking {
        val book = save("guest", song)
        fun oldDigest(key: String) = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertEquals(oldDigest("5:guestkg:sample:1:2"), book.key)
        val calls = mutableListOf<Long>()
        val result = discoverLyrics(folder.root, "guest", setOf(oldDigest(second.id)), listOf(song, second)) { cursor ->
            calls += cursor
            when (cursor) {
                Long.MAX_VALUE -> listOf(row(5, song))
                5L -> listOf(row(4, song.copy(id = "kg:sample:1:2:entry:88")))
                else -> emptyList()
            }
        }
        assertEquals(listOf(Long.MAX_VALUE, 5L, 4L), calls)
        assertEquals(2, result.filter(song.title).size)
        assertEquals(song.recordingId, result.filter("合唱成员").single().song.id)
        assertEquals(1, result.filter("一号专辑").single().count)
        assertEquals(second.id, result.filter("另一位").single().song.id)
        assertTrue(result.filter("sample:1").isEmpty())
        assertTrue(result.filter("合成测试").isEmpty())
        assertFalse(result.rows.any { it.automatic })
    }

    @Test fun replacementRemovalAndDamageAreRecheckedAgainstBooksNotStaleCredits() = runBlocking {
        val original = save("alpha", song)
        val fresh = save("alpha", second)
        val store = LyricStore(folder.root, "alpha", second.id)
        val saved = store.write(fresh.add("另存", text, editing = true).select(AUTOMATIC_LYRIC)) {}
        File(folder.root, "lyric-library/${original.key}.bkl").writeText("corrupt")
        suspend fun scan() = discoverLyrics(folder.root, "alpha", emptySet(), listOf(song, second)) { emptyList() }
        val list = scan()
        assertEquals(1, list.unreadable)
        assertEquals(2, list.rows.single().count)
        assertTrue(list.rows.single().automatic)
        store.write(saved.versions.fold(saved) { book, item -> book.remove(item.id) }) {}
        assertTrue(scan().rows.isEmpty())
        assertEquals("corrupt", File(folder.root, "lyric-library/${original.key}.bkl").readText())
    }

    @Test fun foreignFilesAndCloudOrRestrictedEntriesCannotLeakThroughQueueFallback() = runBlocking {
        save("alpha", song)
        val cloud = Track("cloud:alpha:1:2:3", "其他账号")
        val locked = Track("restricted:1:2", "占位")
        val empty = Track("", "无身份")
        listOf(cloud, locked, empty).forEach { save("beta", it) }
        val list = discoverLyrics(folder.root, "beta", emptySet(), listOf(song, cloud, locked, empty)) { emptyList() }
        assertTrue(list.rows.isEmpty())
        assertEquals(0, list.unreadable)
    }

    @Test fun noFilesSkipsDatabaseAndNoMetadataScanCanContinueAfterCancellation() = runBlocking {
        assertTrue(discoverLyrics(folder.root, "guest", emptySet(), listOf(song)) {
            error("No directory")
        }.rows.isEmpty())
        save("guest", song)
        var calls = 0
        val task = launch {
            discoverLyrics(folder.root, "guest", emptySet(), emptyList()) {
                calls++
                cancel()
                listOf(row(1, song))
            }
            fail("Cancelled lookup was published")
        }
        task.join()
        assertTrue(task.isCancelled)
        assertEquals(1, calls)
    }
}

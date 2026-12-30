package cn.flc.bk.lyrics

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.Entry
import cn.flc.bk.MusicDb
import cn.flc.bk.player.Track
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SavedLyricsRoomTest {
    @Test fun localLookupPaginatesAndOnlyExplicitBooksHaveAnAccountCredit() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, MusicDb::class.java).build()
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "lyric-index-").toFile()
        val owner = "guest"
        val track = Track("kg:test:1:4:entry:9", "合成测试曲", "测试歌手", "测试专辑",
            artwork = "https://fixture.invalid/cover", fileId = "9")
        val old = Track("local:sample", "旧本机条目")
        val foreign = Track("local:other", "其他账号条目")
        val store = LyricStore(root, owner, "kg:test:1:4")
        fun version(file: LyricStore) = file.write(file.read(false).add("测试", "[00:00]合成样本")) {}
        val library = db.library()
        suspend fun listing() = discoverLyrics(root, owner, emptySet(), emptyList()) { library.lyricCredits(owner, it) }
        try {
            library.save(listOf(Entry("local", 1, old),
                Entry("guest2:lyrics", 2, foreign), Entry("guest2:sheet:PLAYLIST:5", 3, foreign)))
            version(LyricStore(root, owner, old.id))
            // Even an owner-local copy must not reveal a title known only to the other account.
            version(LyricStore(root, owner, foreign.id))
            library.save((1..300).map { Entry("guest:sheet:PLAYLIST:4", it.toLong(), Track("row:$it", "分页")) })
            val book = version(store)
            library.storeLyricCredit(owner, track, book)
            library.storeLyricCredit(owner, track.copy(title = "重复记录"), book, repair = true)
            val stored = library.storedTracks("guest:lyrics").first().single()
            assertEquals(Track("kg:test:1:4", track.title, track.artist, track.album), stored)
            assertEquals(256, library.lyricCredits(owner, Long.MAX_VALUE).size)
            assertEquals(listOf(stored, old), listing().rows.map { it.song })
            library.deleteEntry("guest:lyrics", stored.id)
            assertEquals(listOf(old), listing().rows.map { it.song })
            library.storeLyricCredit(owner, track, book, repair = true)
            assertEquals(listOf(stored, old), listing().rows.map { it.song })
            val removed = store.write(book.remove(book.selected)) {}
            library.storeLyricCredit(owner, track, removed)
            assertTrue(library.storedTracks("guest:lyrics").first().isEmpty())
            assertEquals(listOf(old), listing().rows.map { it.song })
            assertEquals(foreign, library.storedTracks("guest2:lyrics").first().single())
        } finally {
            db.close()
            check(root.deleteRecursively())
        }
    }
}

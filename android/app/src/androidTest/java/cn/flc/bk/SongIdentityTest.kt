package cn.flc.bk

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.player.Track
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SongIdentityTest {
    /** Recreate the 0.4 database shape in an isolated file. Verify migration using the actual DAO. */
    @Test fun migrateV3ThenReadOldAndNewCredits() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "sample-${UUID.randomUUID()}.db"
        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
                old.execSQL("""CREATE TABLE Entry (shelf TEXT NOT NULL, added INTEGER NOT NULL,
                    id TEXT NOT NULL, title TEXT NOT NULL, artist TEXT NOT NULL, album TEXT NOT NULL,
                    artwork TEXT NOT NULL, durationMs INTEGER NOT NULL, uri TEXT, hash TEXT, albumId TEXT NOT NULL,
                    audioId TEXT NOT NULL, privilege INTEGER NOT NULL, fileId TEXT NOT NULL, cloudAudioId TEXT NOT NULL,
                    cloudName TEXT NOT NULL, PRIMARY KEY (shelf, id))""")
                old.execSQL("CREATE TABLE Keyword (owner TEXT NOT NULL, query TEXT NOT NULL, lastUse INTEGER NOT NULL, PRIMARY KEY (owner, query))")
                old.execSQL("CREATE TABLE SavedSheet (shelf TEXT NOT NULL, title TEXT NOT NULL, cover TEXT NOT NULL, added INTEGER NOT NULL, PRIMARY KEY (shelf))")
                old.execSQL("""INSERT INTO Entry VALUES ('sample', 1, 'kg:old', '场次', '甲、乙', '', '', 90123,
                    NULL, NULL, '2', '21', 8, '12', '', '')""")
                old.version = 3
            }
            val db = Room.databaseBuilder(context, MusicDb::class.java, name)
                .addMigrations(artistMigration, localIndexMigration, songPageMigration).build()
            try {
                val library = db.library()
                val legacy = library.shelf("sample").first().single()
                assertEquals("", legacy.officialPage)
                assertEquals(90123L, legacy.durationMs)
                assertTrue(legacy.artists.isEmpty())
                assertTrue(legacy.vipBadge)
                assertEquals(listOf("甲", "乙"), legacy.performers().map { it.name })
                val artists = listOf(SongArtist("甲 & 乙", "16"), SongArtist("甲 & 乙", "17"))
                val song = Track("kg::21:2", "测试", artists = artists, vip = true, audioId = "21",
                    albumId = "2", officialPage = "https://www.kugou.com/song/example.html")
                library.save(listOf(Entry("sample", 2, song)))
                assertEquals(listOf(song, legacy), library.shelf("sample").first())
                val unsafe = song.copy(officialPage = song.officialPage + "?token=fixture")
                library.save(listOf(Entry("sample", 3, unsafe)))
                assertEquals("", library.storedTracks("sample").first().first().officialPage)
                library.insertEntries(listOf(Entry("sample", 4, unsafe)))
                assertEquals("", library.shelf("sample").first().first().officialPage)
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    private fun online() = assumeTrue(InstrumentationRegistry.getArguments().getString("online") == "true")

    /** Metadata only. Do not play or follow a returned resource. */
    @Test fun guestVersionListAndCredits() = runBlocking {
        online()
        val client = Catalog.guest
        val songs = client.search("晴天", 1, 20).tracks.map { it.toSong() }
        val source = songs.first { safeId(it.audioId) }
        val artists = songs.flatMap { it.artists }.filter { it.id.isNotBlank() }
        assertTrue(artists.isNotEmpty())
        assertTrue(artists.all { safeId(it.id) && it.name.isNotBlank() })
        val related = client.audioRelated(source.audioId, 1, 30)
        assertTrue(related.tracks.all { it.toSong().canOpenCatalogue() })
        assertTrue(related.total >= 0)
        android.util.Log.i("BKTest", "credited=${artists.size} versions=${related.tracks.size}")
        Unit
    }

    @Test fun guestPublicDiscussions() = runBlocking {
        online()
        val client = Catalog.guest
        val source = client.search("晴天", 1, 20).tracks.first { safeId(it.albumAudioId) && safeId(it.albumId) }
        val id = source.albumAudioId
        val comments = client.resourceComments("song", id, "", "", 1, 30)
        assertTrue(comments.items.isNotEmpty())
        val category = comments.categories.firstOrNull { safeId(it.id) }
        val word = comments.hotWords.firstOrNull { it.isNotBlank() }
        val thread = comments.items.firstOrNull {
            it.tid.isNotEmpty() && it.specialId.ifBlank { comments.specialId }.isNotEmpty() && it.replyCount > 0
        }
        val categoryPage = category?.let { client.resourceComments("song", id, it.id, "", 1, 30) }
        val wordPage = word?.let { client.resourceComments("song", id, "", it, 1, 30) }
        val replies = thread?.let { client.replies(id, it.tid, it.specialId.ifBlank { comments.specialId }, 1, 30) }
        val album = client.resourceComments("album", source.albumId, "", "", 1, 30)
        val list = client.searchPlaylists("轻音乐", 1, 10).items.first()
        val playlist = client.resourceComments("playlist", list.id, "", "", 1, 30)
        assertTrue(album.total >= 0 && playlist.total >= 0)
        // Never log comment text, author, hotwords, user or discussion IDs.
        android.util.Log.i("BKTest", "comment rows song=${comments.items.size} album=${album.items.size} " +
            "playlist=${playlist.items.size} category=${categoryPage?.items?.size} word=${wordPage?.items?.size} " +
            "replies=${replies?.items?.size}")
        Unit
    }
}

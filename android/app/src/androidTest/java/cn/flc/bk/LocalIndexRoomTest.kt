package cn.flc.bk

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.player.Track
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic identifiers only. No grants, providers, media or account services are involved. */
@RunWith(AndroidJUnit4::class)
class LocalIndexRoomTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val owner = "ab".repeat(32)
    private val hash = "cd".repeat(16)
    private val first = song("content://media/external/audio/media/1")
    private val second = song("content://media/external/audio/media/2")
    private val one = LocalIndexEntry(owner, first.id, hash, "ef".repeat(32), 4_294_967_297L)
    private val two = one.copy(localId = second.id, digest = "91".repeat(32), bytes = 598L)
    private val guest = one.copy(owner = "guest")

    private fun song(uri: String) = Track("local:$uri", "本机样本", uri = uri)

    private fun isolated(block: suspend Library.() -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, MusicDb::class.java).build()
        try {
            val dao = db.library()
            dao.save(listOf(Entry("local", 2, first), Entry("local", 1, second)))
            dao.block()
        } finally { db.close() }
    }

    @Test fun localCountsPageAcrossOccurrencesAndIntersectWithTheCreditMatch() = isolated {
        val records = (1..1001).map { n ->
            val upper = hash.uppercase()
            Track("kg:$upper:1:8:entry:$n", if (n % 100 == 0) "山海" else "样本",
                hash = upper, audioId = "1", albumId = "8", fileId = n.toString())
        }
        val invalid = records.first().copy(id = "cloud:private", title = "山海", cloudAudioId = "15")
        saveAccountSheet(owner, "8", "合辑", "", false, records + invalid)
        saveAccountSheet("guest", "8", "另一个", "", false, records.take(1))
        replaceLocalIndex(owner, listOf(one, one.copy(localId = second.id))) { true }
        val index = LocalCandidates(localIndex(owner).first())
        val all = offlineLists(owner, offlineDirectory(owner).first())
        assertEquals(1001, withLocalCounts(owner, all, index).single().local)
        val hits = findOffline(owner, all, "山海", ::offlineCredits)
        assertEquals(11, hits.single().matches)
        assertEquals(10, withLocalCounts(owner, hits, index).single().local)
        assertTrue(offlineCandidates("guest", all.single().link.key, all.single().saved, "").isEmpty())
        assertTrue(withLocalCounts("guest", offlineLists("guest", offlineDirectory("guest").first()),
            index).single().local == 0)
        replaceLocalIndex(owner, listOf(one, two)) { true }
        assertEquals(0, withLocalCounts(owner, all, LocalCandidates(localIndex(owner).first())).single().local)
        saveAccountSheet(owner, "8", "变更", "", false, records.take(1))
        try {
            withLocalCounts(owner, all, index)
            fail("stale counts")
        } catch (_: SnapshotChanged) {
            assertEquals(1, offlineDirectory(owner).first().single().entries)
        }
    }

    /** Upgrade an independent v4 database and reopen it after a complete scan. */
    @Test fun upgradePreservesShelvesSearchAndCreditsWithoutIndexingAnyFile() = runBlocking {
        val name = "local-index-${UUID.randomUUID()}.db"
        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
                old.execSQL("""CREATE TABLE Entry (shelf TEXT NOT NULL, added INTEGER NOT NULL,
                    id TEXT NOT NULL, title TEXT NOT NULL, artist TEXT NOT NULL, album TEXT NOT NULL,
                    artwork TEXT NOT NULL, durationMs INTEGER NOT NULL, uri TEXT, hash TEXT, albumId TEXT NOT NULL,
                    audioId TEXT NOT NULL, privilege INTEGER NOT NULL, fileId TEXT NOT NULL,
                    cloudAudioId TEXT NOT NULL, cloudName TEXT NOT NULL, artists TEXT NOT NULL, vip INTEGER NOT NULL,
                    PRIMARY KEY (shelf, id))""")
                old.execSQL("CREATE TABLE Keyword (owner TEXT NOT NULL, query TEXT NOT NULL, lastUse INTEGER NOT NULL, PRIMARY KEY(owner, query))")
                old.execSQL("CREATE TABLE SavedSheet (shelf TEXT NOT NULL, title TEXT NOT NULL, cover TEXT NOT NULL, added INTEGER NOT NULL, PRIMARY KEY (shelf))")
                old.execSQL("""INSERT INTO Entry VALUES ('local', 7, ?, '本机样本', '', '', '', 0,
                    ?, NULL, '', '', 0, '', '', '', '[]', 0)""", arrayOf(first.id, first.uri))
                old.execSQL("""INSERT INTO Entry VALUES ('guest:liked', 8, 'kg:old', '原曲', '歌手', '', '', 41100,
                    NULL, NULL, '', '21', 0, '', '', '', '[["歌手","91"]]', 1)""")
                old.execSQL("INSERT INTO Keyword VALUES ('guest', '旧搜索', 9)")
                old.execSQL("INSERT INTO SavedSheet VALUES ('guest:sheet:PLAYLIST:7', '旧快照', '', 10)")
                old.version = 4
            }
            repeat(2) { attempt ->
                val db = Room.databaseBuilder(context, MusicDb::class.java, name)
                    .addMigrations(localIndexMigration, songPageMigration).build()
                try {
                    val dao = db.library()
                    assertEquals(first, dao.localTrack(first.id))
                    assertEquals(listOf(first), dao.localTracks())
                    assertEquals(listOf("旧搜索"), dao.history("guest").first())
                    assertEquals("旧快照", dao.savedSheets("guest").first().single().title)
                    val legacy = dao.shelf("guest:liked").first().single()
                    assertTrue(legacy.vip)
                    assertEquals(listOf(SongArtist("歌手", "91")), legacy.artists)
                    assertTrue(dao.localIndex("guest").first().isEmpty())
                    if (attempt == 0) {
                        assertTrue(dao.localIndex(owner).first().isEmpty())
                        dao.replaceLocalIndex(owner, listOf(one)) { true }
                    } else assertEquals(listOf(one), dao.indexedLocal(owner, hash))
                } finally { db.close() }
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun exactMatchesStaySeparatedAndClearingOneAccountPreservesTheOthers() = isolated {
        replaceLocalIndex(owner, listOf(two, one)) { true }
        replaceLocalIndex("guest", listOf(guest)) { true }
        assertEquals(listOf(one, two), indexedLocal(owner, hash))
        assertEquals(listOf(one, two), localIndex(owner).first())
        assertEquals(listOf(guest), indexedLocal("guest", hash))
        assertTrue(indexedLocal(owner, hash.uppercase()).isEmpty())
        assertTrue(indexedLocal(owner, hash.dropLast(1)).isEmpty())
        assertTrue(indexedLocal(owner, "1".repeat(32)).isEmpty())
        assertTrue(indexedLocal("unknown", hash).isEmpty())
        replaceLocalIndex(owner, listOf(two)) { true }
        assertEquals(listOf(two), indexedLocal(owner, hash))
        replaceLocalIndex(owner, emptyList()) { true }
        assertTrue(localIndex(owner).first().isEmpty())
        assertEquals(listOf(guest), localIndex("guest").first())
        assertEquals(listOf(first, second), localTracks())
    }

    @Test fun badRowsAndLoginChangesCannotPublishOrClearEvenAfterWriting() = isolated {
        replaceLocalIndex(owner, listOf(one)) { true }
        for (invalid in listOf(guest, two.copy(bytes = 0), two.copy(hash = "1"), two.copy(digest = ""))) {
            try {
                replaceLocalIndex(owner, listOf(invalid)) { true }
                fail("Invalid row accepted")
            } catch (_: IllegalArgumentException) {
                assertEquals(listOf(one), localIndex(owner).first())
            }
        }
        for (rows in listOf(listOf(two), emptyList())) for (allowed in 0..1) {
            var checks = 0
            try {
                replaceLocalIndex(owner, rows) { ++checks <= allowed }
                fail("A stale session must not commit")
            } catch (_: CancellationException) {
                assertEquals(allowed + 1, checks)
                assertEquals(listOf(one), indexedLocal(owner, hash))
            }
        }
    }

    @Test fun removalInvalidatesAllLocalMatchesButNotHistoryOrOtherFiles() = isolated {
        save(listOf(Entry("guest:recent", 3, first), Entry("guest:liked", 4, first)))
        replaceLocalIndex(owner, listOf(one, two)) { true }
        replaceLocalIndex("guest", listOf(guest)) { true }
        forget("guest:liked", first.id)
        assertEquals(listOf(guest), localIndex("guest").first())
        forget("local", first.id)
        assertTrue(localIndex("guest").first().isEmpty())
        assertEquals(listOf(two), localIndex(owner).first())
        try {
            replaceLocalIndex(owner, listOf(one)) { true }
            fail("An obsolete scan restored a removed reference")
        } catch (_: CancellationException) {
            assertEquals(listOf(two), localIndex(owner).first())
        }
        save(listOf(Entry("local", 5, first)))
        assertEquals(listOf(two), indexedLocal(owner, hash))
        drop("local")
        assertTrue(localIndex(owner).first().isEmpty())
        assertEquals(listOf(first), shelf("guest:recent").first())
    }

    @Test fun changedLinksInvalidateEveryOwnerAndCancellationPreservesTheOldBindings() = isolated {
        val original = first.copy(artist = "样本", durationMs = 43_000)
        val other = original.copy(id = "local:content://sample/3", uri = "content://sample/3")
        save(listOf(Entry("local", 1, original)))
        replaceLocalIndex(owner, listOf(one)) { true }
        replaceLocalIndex("guest", listOf(guest)) { true }
        var checks = 0
        try {
            relinkLocal(owner, original, other, emptyMap()) { ++checks == 1 }
            fail("Stale link accepted")
        } catch (_: CancellationException) {
            assertEquals(original, localTrack(first.id))
            assertEquals(listOf(one), localIndex(owner).first())
            assertEquals(listOf(guest), localIndex("guest").first())
        }
        relinkLocal(owner, original, other, emptyMap()) { true }
        assertTrue(localIndex(owner).first().isEmpty())
        assertTrue(localIndex("guest").first().isEmpty())
        assertEquals(other.uri, localTrack(first.id)?.uri)
        replaceLocalIndex(owner, listOf(one)) { true }
        assertEquals(listOf(one), indexedLocal(owner, hash))
    }

    @Test fun rescansKeepUnchangedFilesAndRetireBothCollapsedAndRedirectedIds() = isolated {
        val alias = song("content://com.android.providers.media.documents/document/audio%3A1")
        save(listOf(Entry("local", 3, alias)))
        replaceLocalIndex(owner, listOf(one, two, one.copy(localId = alias.id))) { true }
        replaceLocalIndex("guest", listOf(guest)) { true }
        mergeLocal(listOf(first, second), emptyMap(), setOf(checkNotNull(alias.uri)), owner)
        assertEquals(alias.uri, localTrack(first.id)?.uri)
        assertNull(localTrack(alias.id))
        assertTrue(localIndex("guest").first().isEmpty())
        assertEquals(listOf(two), localIndex(owner).first())
    }
}

package cn.flc.bk

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.player.Track
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise Room's own upgrade transaction in a disposable file. None of the synthetic
 * references are opened, and neither the application database nor a login is consulted.
 */
@RunWith(AndroidJUnit4::class)
class LibraryMigrationDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val migrations = listOf(guestHistoryMigration, cloudMigration, artistMigration,
        localIndexMigration, songPageMigration)
    private val owner = "ab".repeat(32)
    private val stamp = 1_700_000_000_000L
    private val searches = listOf(Keyword("guest", "方格 2", stamp + 7), Keyword("guest", "方格 9", stamp))
    private val sheet = SavedSheet("guest:sheet:PLAYLIST:g_7", "合成列表", "", stamp)
    private val empty = SavedSheet("guest:sheet:PLAYLIST:g_8", "空列表", "", stamp - 100)
    private val separate = SavedSheet("$owner:sheet:PLAYLIST:g_7", "独立列表", "", stamp + 100)
    private val digest = "ca".repeat(16)
    private val first = Track("kg:$digest:81:7:entry:9", "图形", "甲、乙", "色块",
        durationMs = 90_123, hash = digest, albumId = "7", audioId = "81", privilege = 8, fileId = "9")
    private val second = first.copy(id = "kg:$digest:81:7:entry:2", fileId = "2")
    private val local = Track("local:content://fixture.invalid/files/91", "本机条目",
        durationMs = 80_012, uri = "content://fixture.invalid/files/91")

    /** Version 1 had the pre-cloud Entry columns and a single anonymous search history.
     * Use raw DDL independent of today's generated entities and leave an old Room identity.
     */
    private fun seed(name: String) {
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("""CREATE TABLE Entry (shelf TEXT NOT NULL, added INTEGER NOT NULL,
                id TEXT NOT NULL, title TEXT NOT NULL, artist TEXT NOT NULL, album TEXT NOT NULL,
                artwork TEXT NOT NULL, durationMs INTEGER NOT NULL, uri TEXT, hash TEXT,
                albumId TEXT NOT NULL, audioId TEXT NOT NULL, privilege INTEGER NOT NULL,
                fileId TEXT NOT NULL, PRIMARY KEY(shelf, id))""")
            db.execSQL("CREATE TABLE Keyword (query TEXT NOT NULL PRIMARY KEY, lastUse INTEGER NOT NULL)")
            db.execSQL("""CREATE TABLE SavedSheet (shelf TEXT NOT NULL PRIMARY KEY,
                title TEXT NOT NULL, cover TEXT NOT NULL, added INTEGER NOT NULL)""")
            db.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            db.execSQL("INSERT INTO room_master_table VALUES (42, 'fixture-v1')")
            for (keyword in searches.reversed()) {
                db.execSQL("INSERT INTO Keyword VALUES (?, ?)", arrayOf(keyword.query, keyword.lastUse))
            }
            for (header in listOf(sheet, empty, separate)) {
                db.execSQL("INSERT INTO SavedSheet VALUES (?, ?, ?, ?)",
                    arrayOf(header.shelf, header.title, header.cover, header.added))
            }
            // File IDs, insertion order and playback order deliberately disagree.
            for (entry in listOf(Entry(sheet.shelf, stamp - 1, second), Entry(sheet.shelf, stamp, first),
                Entry(separate.shelf, stamp, second), Entry("local", stamp, local))) {
                val row = entry.track
                db.execSQL("INSERT INTO Entry VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    arrayOf(entry.shelf, entry.added, row.id, row.title, row.artist, row.album, row.artwork,
                        row.durationMs, row.uri, row.hash, row.albumId, row.audioId, row.privilege, row.fileId))
            }
            db.version = 1
        }
    }

    /** Open read-only so a deleted database cannot be mistaken for a rolled-back one. Compare
     * original column definitions, table/index names, rowids, SQL NULLs and the identity row.
     */
    private fun legacyImage(name: String): Map<String, List<List<String?>>> {
        val file = context.getDatabasePath(name)
        assertTrue("Upgrade removed the original file", file.isFile)
        return SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            assertEquals(1, db.version)
            fun rows(sql: String): List<List<String?>> = db.rawQuery(sql, null).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(List(cursor.columnCount) {
                        if (cursor.isNull(it)) null else cursor.getString(it)
                    })
                }
            }
            val schema = rows("""SELECT type, name, sql FROM sqlite_master WHERE name != 'android_metadata'
                ORDER BY type, name""")
            listOf("Entry", "Keyword", "SavedSheet", "room_master_table").associateWith {
                rows("SELECT rowid, * FROM $it ORDER BY rowid")
            } + ("schema" to schema)
        }
    }

    /** Run the production migration before throwing. Keep failing on automatic open retries
     * so only the subsequent clean Room instance can finish the upgrade.
     */
    private fun interrupt(name: String, step: Migration, fault: () -> SQLiteException) {
        val injected = mutableListOf<SQLiteException>()
        val failing = object : Migration(step.startVersion, step.endVersion) {
            override fun migrate(db: SupportSQLiteDatabase) {
                step.migrate(db)
                check(db.inTransaction())
                throw fault().also { injected.add(it) }
            }
        }
        val path = migrations.map { if (it === step) failing else it }.toTypedArray()
        val db = Room.databaseBuilder(context, MusicDb::class.java, name).addMigrations(*path).build()
        val failure = try {
            runCatching { db.openHelper.writableDatabase }.exceptionOrNull()
        } finally {
            db.close()
        }
        assertTrue("Did not reach the intended migration", injected.isNotEmpty())
        assertTrue("Unexpected upgrade result: ${failure?.javaClass?.simpleName}",
            generateSequence(failure) { it.cause }.any { cause -> injected.any { it === cause } })
    }

    /** Check raw values as well as DAO results. Sanitizers and converters must not mask a
     * missing default, a stale owner, a collapsed playlist occurrence or an unexpected index.
     */
    private suspend fun verifyCurrent(name: String) {
        val db = Room.databaseBuilder(context, MusicDb::class.java, name)
            .addMigrations(*migrations.toTypedArray()).build()
        try {
            val sql = db.openHelper.writableDatabase
            assertEquals(6, sql.version)
            sql.query("SELECT owner, query, lastUse FROM Keyword ORDER BY lastUse DESC").use { rows ->
                assertEquals(searches.size, rows.count)
                for (expected in searches) {
                    assertTrue(rows.moveToNext())
                    assertEquals(expected, Keyword(rows.getString(0), rows.getString(1), rows.getLong(2)))
                }
            }
            sql.query("SELECT cloudAudioId, cloudName, artists, vip, officialPage FROM Entry").use { rows ->
                assertEquals(4, rows.count)
                while (rows.moveToNext()) {
                    assertEquals(listOf("", "", "[]", "0", ""), List(5) { rows.getString(it) })
                }
            }
            sql.query("SELECT COUNT(*) FROM LocalIndexEntry").use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals(0, rows.getInt(0))
            }
            val dao = db.library()
            assertEquals(searches.map { it.query }, dao.history("guest").first())
            assertTrue(dao.history(owner).first().isEmpty())
            assertEquals(listOf(OfflineList(empty, 0), OfflineList(sheet, 2)), dao.offlineDirectory("guest").first())
            assertEquals(listOf(separate), dao.savedSheets(owner).first())
            assertEquals(SheetRows(listOf(first, second), true), dao.readSheet(sheet.shelf))
            assertEquals(SheetRows(listOf(second), true), dao.readSheet(separate.shelf))
            assertEquals(SheetRows(hasHeader = true), dao.readSheet(empty.shelf))
            assertEquals(listOf(local), dao.localTracks())
        } finally {
            db.close()
        }
    }

    private fun recover(step: Migration, fault: () -> SQLiteException) = runBlocking {
        val name = "library-migration-${UUID.randomUUID()}.db"
        try {
            seed(name)
            val before = legacyImage(name)
            interrupt(name, step, fault)
            assertEquals(before, legacyImage(name))
            verifyCurrent(name)
            verifyCurrent(name) // Reopen using the identity recorded by Room, without upgrading again.
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun fullAfterReplacingAnonymousHistoryPreservesV1AndRetries() =
        recover(guestHistoryMigration) { SQLiteFullException("Synthetic history migration failure") }

    @Test fun ioFailureAfterLastAlterRollsBackTheWholeChainAndRetries() =
        recover(songPageMigration) { SQLiteDiskIOException("Synthetic final migration failure") }
}

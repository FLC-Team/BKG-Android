package cn.flc.bk

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.room.*
import cn.flc.bk.player.Playback
import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock

// A song can belong to several shelves without conflating local files with cloud resources.
@Entity(primaryKeys = ["shelf", "id"])
data class Entry(val shelf: String, val added: Long, @Embedded val track: Track)

/** A bounded credit page for matching legacy lyrics. No URI, artwork or network fields. */
data class LyricCreditRow(val cursor: Long, @Embedded val credit: OfflineCredit)

@Entity(primaryKeys = ["owner", "query"])
data class Keyword(val owner: String, val query: String, val lastUse: Long = System.currentTimeMillis())

@Entity
data class SavedSheet(@PrimaryKey val shelf: String, val title: String, val cover: String, val added: Long)

data class OfflineList(@Embedded val saved: SavedSheet, val entries: Int)

/** Read just the selected occurrences and their owning headers in a single transaction. */
data class OfflineSelection(val sheets: List<OfflineList>, val hearts: Int?, val entries: List<Entry>)

/** An empty public list has a header. A never-saved list has neither a header nor rows. */
data class SheetRows(val tracks: List<Track> = emptyList(), val hasHeader: Boolean = false) {
    internal fun toResults(kind: Kind, loading: Boolean) = Results(
        tracks, total = tracks.size, loading = loading,
        fromSnapshot = tracks.isNotEmpty() || kind == Kind.PLAYLIST && hasHeader
    )
}

internal data class HomeRotation(val tracks: List<Track> = emptyList(), val recent: Boolean = false)

data class RecentEntry(@Embedded val entry: Entry, val historySize: Int)
internal data class RecentPreview(val tracks: List<Track>, val count: Int)

/** Read the count and the visible covers from the same history snapshot, without loading the full shelf. */
internal fun Library.recentPreview(owner: String): Flow<RecentPreview> =
    recentEntries("$owner:recent").map { rows ->
        RecentPreview(rows.map { it.entry.track.stableMetadata() }, rows.firstOrNull()?.historySize ?: 0)
    }.flowOn(Dispatchers.Default)

/** IDs are unique within each shelf. The first six rows in each are therefore sufficient
 * even if every recent play is also in the local library. Publish both shelves together.
 */
internal fun Library.homeRotation(owner: String): Flow<HomeRotation> =
    combine(shelf("$owner:recent", 6), shelf("local", 6)) { history, local ->
        HomeRotation((history + local).distinctBy { it.id }.take(6), history.isNotEmpty())
    }

internal fun Track.stableMetadata(): Track {
    val image = stableCover(artwork)
    val page = publicSongPage()
    return if (image == artwork && page == officialPage) this else copy(artwork = image, officialPage = page)
}

private fun SavedSheet.stableMetadata(): SavedSheet {
    val image = stableCover(cover)
    return if (image == cover) this else copy(cover = image)
}

@Dao
interface Library {
    @Query("SELECT rowid AS cursor, id, title, artist, album, artists FROM Entry " +
        "WHERE rowid < :before AND (shelf = 'local' OR shelf IN (:owner || ':liked', :owner || ':recent', " +
        ":owner || ':hearts', :owner || ':lyrics') OR substr(shelf, 1, length(:owner) + 7) = :owner || ':sheet:') " +
        "ORDER BY rowid DESC LIMIT 256")
    suspend fun lyricCredits(owner: String, before: Long): List<LyricCreditRow>

    /** Repair a missing metadata hint without replacing an existing editor's credit. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addMissingCredit(row: Entry)

    @RewriteQueriesToDropUnusedColumns
    @Query("SELECT * FROM Entry WHERE shelf = :shelf ORDER BY added DESC, id LIMIT :limit")
    fun storedTracks(shelf: String, limit: Int = -1): Flow<List<Track>>

    @Query("SELECT e.*, (SELECT COUNT(*) FROM Entry WHERE shelf = :shelf) AS historySize " +
        "FROM Entry AS e WHERE e.shelf = :shelf ORDER BY e.added DESC, e.id LIMIT 12")
    fun recentEntries(shelf: String): Flow<List<RecentEntry>>

    /** Suppress legacy temporary artwork on read without rewriting or purging existing rows. */
    fun shelf(shelf: String, limit: Int = -1): Flow<List<Track>> = storedTracks(shelf, limit)
        .map { rows -> rows.map { it.stableMetadata() } }.flowOn(Dispatchers.Default)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEntries(rows: List<Entry>)

    /** Keep live artwork available to its caller while omitting unsafe links from storage. */
    suspend fun save(rows: List<Entry>) {
        val clean = withContext(Dispatchers.Default) {
            rows.map {
                val track = it.track.stableMetadata()
                if (track === it.track) it else it.copy(track = track)
            }
        }
        insertEntries(clean)
    }

    @Query("DELETE FROM Entry WHERE shelf = :shelf AND id = :id")
    suspend fun deleteEntry(shelf: String, id: String)

    /** Local IDs belong to the device. Removing one invalidates every account's candidate
     * for that ID, even if the same provider ID is imported again later.
     */
    @Transaction
    suspend fun forget(shelf: String, id: String) {
        deleteEntry(shelf, id)
        if (shelf == "local") invalidateLocalId(id)
    }

    @Query("DELETE FROM Entry WHERE shelf = :shelf")
    suspend fun deleteShelf(shelf: String)

    @Transaction
    suspend fun drop(shelf: String) {
        deleteShelf(shelf)
        if (shelf == "local") removeOrphanIndexes()
    }

    @Query("SELECT id, uri FROM Entry WHERE shelf = 'local' AND uri IS NOT NULL AND uri NOT LIKE 'content://media/%'")
    suspend fun audioDocuments(): List<LocalDocument>

    suspend fun localDocuments(): List<String> = audioDocuments().map { it.uri }.distinct()

    @RewriteQueriesToDropUnusedColumns
    @Query("SELECT * FROM Entry WHERE shelf = 'local' ORDER BY added DESC, id")
    suspend fun storedLocalTracks(): List<Track>

    suspend fun localTracks(): List<Track> = storedLocalTracks().map { it.stableMetadata() }

    @RewriteQueriesToDropUnusedColumns
    @Query("SELECT * FROM Entry WHERE shelf = 'local' AND id = :id LIMIT 1")
    suspend fun localTrack(id: String): Track?

    @Query("SELECT * FROM LocalIndexEntry WHERE owner = :owner AND hash = :hash ORDER BY localId")
    suspend fun storedLocalMatches(owner: String, hash: String): List<LocalIndexEntry>

    /** A malformed lookup cannot fall through to a different account or a partial match. */
    suspend fun indexedLocal(owner: String, hash: String): List<LocalIndexEntry> {
        if (!localIndexOwner(owner) || !localIndexHash(hash)) return emptyList()
        return storedLocalMatches(owner, hash).filter { it.validForOwner(owner) }
    }

    @Query("SELECT * FROM LocalIndexEntry WHERE owner = :owner ORDER BY localId")
    fun storedLocalIndex(owner: String): Flow<List<LocalIndexEntry>>

    fun localIndex(owner: String): Flow<List<LocalIndexEntry>> =
        if (!localIndexOwner(owner)) flowOf(emptyList())
        else storedLocalIndex(owner).map { rows -> rows.filter { it.validForOwner(owner) } }.flowOn(Dispatchers.Default)

    @Query("DELETE FROM LocalIndexEntry WHERE localId = :localId")
    suspend fun invalidateLocalId(localId: String)

    @Query("DELETE FROM LocalIndexEntry WHERE localId NOT IN (SELECT id FROM Entry WHERE shelf = 'local')")
    suspend fun removeOrphanIndexes()

    @Query("DELETE FROM LocalIndexEntry WHERE owner = :owner")
    suspend fun deleteLocalIndex(owner: String)

    @Insert
    suspend fun insertLocalIndex(rows: List<LocalIndexEntry>)

    @Query("SELECT COUNT(*) FROM LocalIndexEntry i INNER JOIN Entry e ON e.shelf = 'local' AND e.id = i.localId " +
        "WHERE i.owner = :owner AND e.uri IS NOT NULL AND e.hash IS NULL AND e.audioId = '' AND e.cloudAudioId = ''")
    suspend fun linkedLocalCount(owner: String): Int

    /** Replace one complete, owner-specific scan. A concurrent removal, invalid row, cancellation
     * or even a re-login to the same account leaves the old index intact.
     */
    @Transaction
    suspend fun replaceLocalIndex(owner: String, rows: List<LocalIndexEntry>, stillCurrent: () -> Boolean) {
        if (!stillCurrent()) throw CancellationException("Account changed")
        val snapshot = rows.toList()
        validateLocalIndex(owner, snapshot)
        deleteLocalIndex(owner)
        if (snapshot.isNotEmpty()) {
            insertLocalIndex(snapshot)
            if (linkedLocalCount(owner) != snapshot.size) throw CancellationException("Local selection changed")
        }
        currentCoroutineContext().ensureActive()
        if (!stillCurrent()) throw CancellationException("Account changed")
    }

    /** A restored queue can predate explicit relinking. Never follow links across recordings
     * or fall through to a different account's favorites, play history or cloud storage.
     */
    suspend fun currentLocalUri(track: Track): String? {
        if (!track.localReference()) return null
        val stored = localTrack(track.id) ?: return null
        return stored.uri?.takeIf { it != track.uri && stored.localReference() && !stored.conflictsWith(track) }
    }

    @Query("UPDATE Entry SET uri = :next, artwork = :artwork WHERE shelf IN (:shelves) " +
        "AND id = :id AND uri = :previous AND hash IS NULL AND cloudAudioId = '' AND audioId = ''")
    suspend fun updateLocalLink(shelves: List<String>, id: String, previous: String, next: String, artwork: String): Int

    /** Recheck the reviewed row and collisions inside the transaction. Only redirect matching
     * local references. Preserve timestamps, the recording ID, lyrics and other accounts.
     */
    @Transaction
    suspend fun relinkLocal(
        owner: String, original: Track, candidate: Track, aliases: Map<String, String>, stillCurrent: () -> Boolean
    ) {
        if (!stillCurrent()) throw CancellationException("Account changed")
        validateLocalTarget(localTracks(), original, candidate, aliases)
        val shelves = listOf("local", "$owner:liked", "$owner:recent")
        val count = updateLocalLink(shelves, original.id, checkNotNull(original.uri), checkNotNull(candidate.uri), "")
        if (original.uri != candidate.uri) invalidateLocalId(original.id)
        if (count == 0 || !stillCurrent()) throw CancellationException("Local selection changed")
    }

    /** Collapse known legacy aliases only on the local shelf. No file or unrelated entry is removed. */
    @Transaction
    suspend fun mergeLocal(tracks: List<Track>, aliases: Map<String, String>, grants: Set<String>,
                           owner: String? = null, stillCurrent: () -> Boolean = { true }): LocalUpdate {
        if (!stillCurrent()) throw CancellationException("Account changed")
        val existing = localTracks()
        val update = localUpdate(existing, tracks, aliases, grants)
        val now = System.currentTimeMillis()
        update.obsolete.forEach { forget("local", it) }
        save(update.tracks.mapIndexed { index, song -> Entry("local", now - index, song) })
        val prior = existing.associateBy { it.id }
        val shelves = owner?.let { listOf("$it:liked", "$it:recent") }
        for (song in update.tracks) {
            val old = prior[song.id] ?: continue
            if (old.uri == song.uri) continue
            invalidateLocalId(song.id)
            if (shelves != null && old.localReference() && song.localReference()) {
                updateLocalLink(shelves, song.id, checkNotNull(old.uri), checkNotNull(song.uri), song.artwork)
            }
        }
        if (!stillCurrent()) throw CancellationException("Account changed")
        return update
    }

    // Row order is recency, including offline visits. The content revision (added) stays independent.
    @Query("SELECT shelf FROM SavedSheet WHERE substr(shelf, 1, length(:owner) + 7) = :owner || ':sheet:' ORDER BY rowid DESC")
    suspend fun sheets(owner: String): List<String>

    @Query("SELECT * FROM SavedSheet WHERE substr(shelf, 1, length(:owner) + 7) = :owner || ':sheet:' ORDER BY rowid DESC")
    fun storedSheets(owner: String): Flow<List<SavedSheet>>

    fun savedSheets(owner: String): Flow<List<SavedSheet>> = storedSheets(owner)
        .map { rows -> rows.map { it.stableMetadata() } }.flowOn(Dispatchers.Default)

    @Query("SELECT s.*, (SELECT COUNT(*) FROM Entry WHERE shelf = s.shelf) AS entries FROM SavedSheet AS s " +
        "WHERE substr(s.shelf, 1, length(:owner) + 7) = :owner || ':sheet:' ORDER BY s.rowid DESC")
    fun offlineRows(owner: String): Flow<List<OfflineList>>

    fun offlineDirectory(owner: String): Flow<List<OfflineList>> = offlineRows(owner)
        .map { rows -> rows.map { it.copy(saved = it.saved.stableMetadata()) } }.flowOn(Dispatchers.Default)

    /** The entry primary key lets the offline search continue without offsets or file metadata. */
    @Query("SELECT e.id, e.title, e.artist, e.album, e.artists FROM Entry e " +
        "JOIN SavedSheet s ON e.shelf = s.shelf WHERE s.shelf = :key AND s.added = :revision " +
        "AND e.id > :after ORDER BY e.id LIMIT 256")
    suspend fun offlineCredits(key: String, revision: Long, after: String): List<OfflineCredit>

    /** Preselect by this owner's index without multiplying a song for duplicate local files.
     * The caller still validates canonical recording identity and ambiguous fingerprints.
     */
    @Query("SELECT e.* FROM Entry e WHERE e.shelf = :key AND e.id > :after " +
        "AND ((:revision IS NULL AND :key = :owner || ':hearts') OR " +
        "(substr(:key, 1, length(:owner) + 7) = :owner || ':sheet:' " +
        "AND EXISTS (SELECT 1 FROM SavedSheet s WHERE s.shelf = :key AND s.added = :revision))) " +
        "AND EXISTS (SELECT 1 FROM LocalIndexEntry i WHERE i.owner = :owner AND i.hash = lower(e.hash)) " +
        "ORDER BY e.id LIMIT 256")
    suspend fun offlineSongBatch(owner: String, key: String, revision: Long?, after: String): List<Entry>

    suspend fun offlineCandidates(owner: String, key: String, revision: Long, after: String): List<Track> =
        offlineSongBatch(owner, key, revision, after).map { it.track }

    @Query("SELECT s.*, (SELECT COUNT(*) FROM Entry WHERE shelf = s.shelf) AS entries " +
        "FROM SavedSheet s WHERE s.shelf = :key AND substr(s.shelf, 1, length(:owner) + 7) = :owner || ':sheet:'")
    suspend fun offlineSongHeader(owner: String, key: String): OfflineList?

    @Query("SELECT COUNT(*) FROM Entry WHERE shelf = :owner || ':hearts'")
    suspend fun offlineHeartCount(owner: String): Int

    @Query("SELECT e.* FROM Entry e WHERE e.shelf = :key AND e.id IN (:ids) AND " +
        "(:key = :owner || ':hearts' OR substr(:key, 1, length(:owner) + 7) = :owner || ':sheet:') " +
        "AND EXISTS (SELECT 1 FROM LocalIndexEntry i JOIN Entry l ON l.shelf = 'local' AND l.id = i.localId " +
        "WHERE i.owner = :owner AND i.hash = lower(e.hash) AND l.uri IS NOT NULL)")
    suspend fun selectedOfflineEntries(owner: String, key: String, ids: List<String>): List<Entry>

    /** Validate counts and content revisions after the cancellable scan. A click only supplies
     * the shelves containing that recording, each with a single primary key.
     */
    @Transaction
    suspend fun offlineSelection(owner: String, selected: Map<String, List<String>>): OfflineSelection {
        val headers = mutableListOf<OfflineList>()
        val entries = mutableListOf<Entry>()
        var hearts: Int? = null
        for ((key, ids) in selected) {
            currentCoroutineContext().ensureActive()
            if (key == "$owner:hearts" && owner != "guest") hearts = offlineHeartCount(owner)
            else headers += offlineSongHeader(owner, key) ?: throw SnapshotChanged()
            if (ids.isNotEmpty()) {
                require(ids.size <= OFFLINE_SONGS_PAGE_SIZE)
                entries += selectedOfflineEntries(owner, key, ids)
            }
        }
        return OfflineSelection(headers, hearts, entries)
    }

    /** Only an actual visit advances LRU. No replacement of entries, no clock dependency and no
     * resurrection after cleanup. Skip a write if this is already the most recent list for its owner.
     */
    @Query("UPDATE SavedSheet SET rowid = (SELECT MAX(rowid) + 1 FROM SavedSheet) " +
        "WHERE shelf = :key AND substr(shelf, 1, length(:owner) + 7) = :owner || ':sheet:' " +
        "AND rowid < (SELECT MAX(rowid) FROM SavedSheet WHERE substr(shelf, 1, length(:owner) + 7) = :owner || ':sheet:')")
    suspend fun visitSnapshot(owner: String, key: String): Int

    @Update
    suspend fun updateSheet(sheet: SavedSheet): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSheet(sheet: SavedSheet)

    suspend fun saveSheet(sheet: SavedSheet) = insertSheet(sheet.stableMetadata())

    @Query("DELETE FROM SavedSheet WHERE shelf = :shelf")
    suspend fun forgetSheet(shelf: String)

    @Query(SNAPSHOT_SUMMARY_SQL)
    fun watchSnapshots(owner: String, recordings: List<String>): Flow<List<SnapshotSummary>>

    @Query(SNAPSHOT_SUMMARY_SQL)
    suspend fun snapshotSummaries(owner: String, recordings: List<String>): List<SnapshotSummary>

    @Query("SELECT added FROM SavedSheet WHERE shelf = :shelf")
    suspend fun savedAt(shelf: String): Long?

    @RewriteQueriesToDropUnusedColumns
    @Query("SELECT * FROM Entry WHERE shelf = :shelf ORDER BY added DESC, id")
    suspend fun storedSheetTracks(shelf: String): List<Track>

    /** Read header and rows in the same transaction. Deletion between two separate queries
     * must never manufacture an empty snapshot or obscure a confirmed empty list.
     */
    @Transaction
    suspend fun readSheet(shelf: String): SheetRows {
        val rows = storedSheetTracks(shelf)
        return SheetRows(rows.map { it.stableMetadata() }, hasHeader = savedAt(shelf) != null)
    }

    /** Remove only confirmed ordinary snapshots. A late account or player change rolls back
     * both the list headers and their entries, even during a multi-list removal.
     */
    @Transaction
    suspend fun removeSnapshots(
        owner: String,
        selected: List<SnapshotSummary>,
        recordings: List<String>,
        stillSafe: () -> Boolean
    ) {
        if (!stillSafe() || !canRemoveSnapshots(owner, selected, snapshotSummaries(owner, recordings))) {
            throw SnapshotChanged()
        }
        for (sheet in selected) {
            drop(sheet.shelf)
            forgetSheet(sheet.shelf)
        }
        if (!stillSafe()) throw SnapshotChanged()
    }

    /** Replace only a complete public list, and evict whole older snapshots atomically. */
    @Transaction
    suspend fun snapshot(
        value: Sheet, tracks: List<Track>, emptyPlaylistId: String? = null, stillSafe: () -> Boolean = { true }
    ) {
        if (tracks.isEmpty()) {
            if (value.kind != Kind.PLAYLIST || value.period.isNotEmpty() || value.item.id != emptyPlaylistId ||
                !publicPlaylistId(value.item.id)) return
        } else if (emptyPlaylistId != null || tracks.any { it.unavailable }) return
        checkSnapshotIds(tracks)
        if (!stillSafe()) throw SnapshotChanged()
        val shelf = value.key
        // The timestamp doubles as a revision for open cleanup dialogs.
        val now = maxOf(System.currentTimeMillis(), (savedAt(shelf) ?: 0L) + 1L)
        drop(shelf)
        if (tracks.isNotEmpty()) save(tracks.mapIndexed { index, track -> Entry(shelf, now - index, track) })
        saveSheet(SavedSheet(shelf, value.item.title, value.item.cover, now))
        trimSnapshots(value.owner, shelf)
        // Roll back replacement and eviction together if midnight or a session switch intervened.
        if (!stillSafe()) throw SnapshotChanged()
    }

    @Query("SELECT query FROM Keyword WHERE owner = :owner ORDER BY lastUse DESC, rowid DESC LIMIT 20")
    fun history(owner: String): Flow<List<String>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertKeyword(keyword: Keyword)

    @Query("DELETE FROM Keyword WHERE owner = :owner AND query NOT IN " +
        "(SELECT query FROM Keyword WHERE owner = :owner ORDER BY lastUse DESC, rowid DESC LIMIT 20)")
    suspend fun trimHistory(owner: String)

    @Query("DELETE FROM Keyword WHERE owner = :owner AND query = :word")
    suspend fun removeKeyword(owner: String, word: String)

    /** Limit stored rows, not just the visible list. rowid breaks ties after rapid submissions. */
    @Transaction
    suspend fun remember(keyword: Keyword) {
        insertKeyword(keyword)
        trimHistory(keyword.owner)
    }

    /** Older builds only limited SELECT. Do not reveal their hidden rows on a single delete. */
    @Transaction
    suspend fun forgetSearch(owner: String, word: String) {
        trimHistory(owner)
        removeKeyword(owner, word)
    }

    @Query("DELETE FROM Keyword WHERE owner = :owner")
    suspend fun clearHistory(owner: String)

    /** The pinned favorite does not evict a normal sheet. A confirmed empty list replaces stale rows. */
    @Transaction
    suspend fun saveAccountSheet(owner: String, id: String, title: String, cover: String,
                                 pinned: Boolean, tracks: List<Track>, visited: Boolean = true,
                                 current: () -> Boolean = { true }) {
        if (!current()) throw CancellationException("Account changed")
        val normal = "$owner:sheet:USER:$id"
        val key = if (pinned) "$owner:hearts" else normal
        val previous = if (pinned) null else savedAt(key)
        // A write verification updates an existing copy in place. It is not a visit and
        // must never evict another list just because this was the target of an edit.
        if (!pinned && !visited && previous == null) return
        checkSnapshotIds(tracks)
        drop(key)
        val now = if (pinned) System.currentTimeMillis()
            else maxOf(System.currentTimeMillis(), (previous ?: 0L) + 1L)
        save(tracks.mapIndexed { index, song -> Entry(key, now - index, song) })
        if (pinned) {
            drop(normal)
            forgetSheet(normal)
        } else if (!visited) {
            if (updateSheet(SavedSheet(key, title, stableCover(cover), now)) != 1) throw SnapshotChanged()
        } else {
            saveSheet(SavedSheet(key, title, cover, now))
            trimSnapshots(owner, key)
        }
        if (!current()) throw CancellationException("Account changed")
    }

    @Transaction
    suspend fun removeAccountSheet(owner: String, id: String) {
        val key = "$owner:sheet:USER:$id"
        drop(key)
        forgetSheet(key)
    }
}

/** REPLACE would silently shorten a snapshot if two distinct occurrences shared a primary key. */
private fun checkSnapshotIds(tracks: List<Track>) {
    val ids = HashSet<String>(tracks.size)
    check(tracks.all { it.id.isNotBlank() && ids.add(it.id) }) { "歌单条目标识缺失或重复，保留上次完整列表" }
}

/** Called only inside the publishing transaction. Query track membership only if a list
 * actually needs eviction. A player change during removal invalidates the transaction.
 */
private suspend fun Library.trimSnapshots(owner: String, published: String) {
    val newestFirst = sheets(owner)
    if (newestFirst.size <= SNAPSHOT_LIMIT) return
    fun playing() = if (Catalog.owner == owner) Playback.state.value.protectedRecordings() else emptyList()
    val recordings = playing()
    val protected = if (recordings.isEmpty()) emptySet() else snapshotSummaries(owner, recordings)
        .filter { it.protectedByPlayer }.mapTo(mutableSetOf()) { it.shelf }
    val victims = snapshotVictims(owner, published, newestFirst, protected)
    if (victims.isEmpty() || recordings != playing()) return
    for (key in victims) {
        drop(key)
        forgetSheet(key)
    }
    if (recordings != playing()) throw SnapshotChanged()
}

/** Retain the anonymous search log of the initial guest build without assigning it to a signed-in user. */
val guestHistoryMigration = object : androidx.room.migration.Migration(1, 2) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE Keyword RENAME TO OldKeyword")
        db.execSQL("CREATE TABLE Keyword (owner TEXT NOT NULL, query TEXT NOT NULL, lastUse INTEGER NOT NULL, PRIMARY KEY(owner, query))")
        db.execSQL("INSERT INTO Keyword SELECT 'guest', query, lastUse FROM OldKeyword")
        db.execSQL("DROP TABLE OldKeyword")
    }
}

val cloudMigration = object : androidx.room.migration.Migration(2, 3) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE Entry ADD COLUMN cloudAudioId TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE Entry ADD COLUMN cloudName TEXT NOT NULL DEFAULT ''")
    }
}

/** Preserve the old display label. Artist navigation falls back to that label for v3 entries. */
val artistMigration = object : androidx.room.migration.Migration(3, 4) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE Entry ADD COLUMN artists TEXT NOT NULL DEFAULT '[]'")
        db.execSQL("ALTER TABLE Entry ADD COLUMN vip INTEGER NOT NULL DEFAULT 0")
    }
}

/** Older rows share text only. A subsequent catalogue refresh can provide an explicit page. */
val songPageMigration = object : androidx.room.migration.Migration(5, 6) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE Entry ADD COLUMN officialPage TEXT NOT NULL DEFAULT ''")
    }
}

@TypeConverters(ArtistStorage::class)
@Database(entities = [Entry::class, Keyword::class, SavedSheet::class, LocalIndexEntry::class], version = 6, exportSchema = false)
abstract class MusicDb : RoomDatabase() {
    abstract fun library(): Library
}

private fun String.cleanTag() = takeUnless { isBlank() || this == "<unknown>" }.orEmpty()

/** A selected file remains a content URI. Never copy, overwrite or delete the user's audio. */
fun Context.persistRead(uri: Uri) {
    require(uri.scheme == "content" && !uri.authority.isNullOrBlank())
    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

/** Capture both metadata and, for a user-initiated relink, the version of the very same
 * descriptor. Scans use MediaStore columns and never invoke the metadata retriever.
 */
internal fun Context.inspectAudio(uri: Uri, verifyVersion: Boolean): InspectedAudio {
    require(localContentUri(uri.toString()))
    val reader = MediaMetadataRetriever()
    return try {
        // Never let the retriever fall back to interpreting a provider URI as a URL.
        val file = contentResolver.openAssetFileDescriptor(uri, "r") ?: throw java.io.FileNotFoundException()
        file.use {
            val before = if (verifyVersion) it.audioVersion() else null
            if (it.declaredLength < 0L) reader.setDataSource(it.fileDescriptor)
            else reader.setDataSource(it.fileDescriptor, it.startOffset, it.declaredLength)
            fun field(key: Int) = reader.extractMetadata(key).orEmpty().cleanTag()
            require(field(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes" &&
                (field(MediaMetadataRetriever.METADATA_KEY_MIMETYPE).startsWith("audio/") ||
                    field(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"))
            val song = Track("local:$uri", field(MediaMetadataRetriever.METADATA_KEY_TITLE)
                .ifBlank { displayName(uri) },
                field(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                field(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                durationMs = field(MediaMetadataRetriever.METADATA_KEY_DURATION).toLongOrNull()?.coerceAtLeast(0) ?: 0,
                uri = uri.toString())
            if (verifyVersion && before != it.audioVersion())
                throw LocalSelectionError("读取时文件已变化，请重新选择并核对")
            InspectedAudio(song, before)
        }
    } finally {
        reader.release()
    }
}

private fun Context.displayName(uri: Uri): String {
    val name = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (e: RuntimeException) {
        if (e is SecurityException || e is CancellationException) throw e
        // An optional display name is not available from every readable document provider.
        android.util.Log.w("Library", "display name: ${e.javaClass.simpleName}")
        null
    }
    return name?.substringBeforeLast('.')?.cleanTag().orEmpty().ifBlank { "本地音乐" }
}

/** Validate audio before retaining any grant, and never request write access to read-only providers. */
internal suspend fun Context.importAudio(uris: List<Uri>): LocalImport = withContext(Dispatchers.IO) {
    var denied = 0
    var failed = 0
    val tracks = uris.distinct().mapNotNull { uri ->
        ensureActive()
        try {
            inspectAudio(uri, verifyVersion = false).song
        } catch (_: SecurityException) {
            denied++
            null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            failed++
            android.util.Log.w("Library", "import: ${e.javaClass.simpleName}")
            null
        }
    }
    LocalImport(tracks, denied, failed, picked = true)
}

/** Use a system mapping only for identity. The player keeps the original, explicitly granted URI. */
internal fun Context.mappedDocument(raw: String): String? {
    if (!canMapAudioDocument(raw, Build.VERSION.SDK_INT)) return null
    val uri = Uri.parse(raw)
    if (Build.VERSION.SDK_INT < 29) return null
    return try {
        MediaStore.getMediaUri(this, uri)?.let { mediaAlias(it.toString()) }
    } catch (e: RuntimeException) {
        if (e is CancellationException) throw e
        // An unindexed or revoked document remains a distinct reference, never matched by title.
        android.util.Log.w("Library", "media mapping: ${e.javaClass.simpleName}")
        null
    }
}

/** Keep provider calls outside the SQLite transaction. Preserve a valid explicit grant across rescans. */
internal suspend fun Context.mergeAudio(db: Library, batch: LocalImport, session: ActiveScope): String = withContext(Dispatchers.IO) {
    fun checkSession() {
        ensureActive()
        if (!session.isCurrentSession()) throw CancellationException("Account changed")
    }
    checkSession()
    if (batch.tracks.isEmpty()) return@withContext batch.message(0, 0)
    audioLinkWrites.withLock {
        checkSession()
        val before = audioGrants()
        val acquired = mutableSetOf<String>()
        try {
            val broad = checkSelfPermission(audioPermission) == PackageManager.PERMISSION_GRANTED
            if (!batch.picked && !broad) throw SecurityException()
            val docs = db.audioDocuments().associate { it.uri to it.id }
            val aliases = audioAliases(docs.keys + batch.tracks.mapNotNull { it.uri })
            val selection = if (batch.picked) selectAudioGrants(batch.tracks, aliases, before, broad) { raw ->
                checkSession()
                tryPersistAudio(raw).also { if (it) acquired += raw }
            } else AudioSelection(batch.tracks)
            // A large selection can evict older grants even if each take call succeeded.
            val grants = if (batch.picked) audioGrants() else before
            val allowed = if (batch.picked) selection.tracks.filter { song ->
                val raw = checkNotNull(song.uri)
                canReadImportedAudio(raw, grants, broad)
            } else batch.tracks
            val report = batch.copy(denied = batch.denied + selection.denied + selection.tracks.size - allowed.size)
            if (allowed.isEmpty()) return@withLock report.message(0, 0, selection.conflicts)
            val incoming = allowed.mapNotNullTo(hashSetOf()) { it.uri }
            val incomingMedia = incoming.mapNotNull { raw -> (aliases[raw] ?: mediaAlias(raw))?.let { it to raw } }.toMap()
            val uncertain = mutableSetOf<String>()
            // A permanent grant may outlive its file. A dead document must not win over
            // a usable MediaStore row just because its permission is still listed.
            val usable = grants.filterTo(hashSetOf()) { raw ->
                checkSession()
                if (raw in incoming) return@filterTo true
                val id = docs[raw] ?: return@filterTo false
                val alias = aliases[raw] ?: mediaAlias(raw) ?: mediaAlias(id.removePrefix("local:")) ?: return@filterTo false
                val next = incomingMedia[alias] ?: return@filterTo false
                when (compareAudioGrant(raw, next)) {
                    GrantMatch.SAME -> true
                    GrantMatch.MISSING -> false
                    GrantMatch.REVIEW -> {
                        uncertain.add(alias)
                        false
                    }
                }
            }
            val checked = if (uncertain.isEmpty()) allowed else allowed.filterNot { song ->
                val raw = checkNotNull(song.uri)
                (aliases[raw] ?: mediaAlias(raw)) in uncertain
            }
            checkSession()
            val conflicts = selection.conflicts + uncertain.size
            if (checked.isEmpty()) return@withLock report.message(0, 0, conflicts)
            withContext(NonCancellable) {
                val update = db.mergeLocal(checked, aliases, usable, session.owner, session::isCurrentSession)
                acquired.removeAll(update.tracks.mapNotNull { it.uri }.toSet())
                refreshLocalArtwork()
                report.message(update.tracks.size, update.added, update.conflicts + conflicts)
            }
        } finally {
            acquired.forEach { releaseAudioGrant(it) }
        }
    }
}

/** Read the device index in one pass. Stale entries remain available for manual reselection. */
suspend fun Context.scanAudio(): List<Track> = withContext(Dispatchers.IO) {
    if (checkSelfPermission(audioPermission) != PackageManager.PERMISSION_GRANTED) throw SecurityException()
    val media = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    val columns = arrayOf("_id", "title", "artist", "album", "duration", "album_id", "_display_name")
    val rows = mutableListOf<Track>()
    val selection = buildString {
        append("is_music != 0")
        if (Build.VERSION.SDK_INT >= 29) append(" AND is_pending = 0")
        if (Build.VERSION.SDK_INT >= 30) append(" AND is_trashed = 0")
    }
    val result = contentResolver.query(media, columns, selection, null, "title ASC, _id ASC")
        ?: error("无法读取系统媒体库")
    result.use { cursor ->
        while (cursor.moveToNext()) {
            ensureActive()
            val id = cursor.getLong(0)
            if (id <= 0) continue
            val uri = ContentUris.withAppendedId(media, id).toString()
            val albumId = cursor.getLong(5)
            val art = if (albumId > 0) ContentUris.withAppendedId(
                Uri.parse("content://media/external/audio/albumart"), albumId).toString() else ""
            val title = cursor.getString(1).orEmpty().cleanTag().ifBlank {
                cursor.getString(6).orEmpty().substringBeforeLast('.').cleanTag().ifBlank { "本地音乐" }
            }
            rows += Track("local:$uri", title,
                cursor.getString(2).orEmpty().cleanTag(), cursor.getString(3).orEmpty().cleanTag(),
                art, cursor.getLong(4).coerceAtLeast(0), uri)
        }
    }
    rows
}

val audioPermission: String get() = if (Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_AUDIO
    else android.Manifest.permission.READ_EXTERNAL_STORAGE

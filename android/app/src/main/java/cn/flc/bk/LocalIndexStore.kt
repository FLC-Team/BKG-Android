package cn.flc.bk

import androidx.room.Entity
import androidx.room.Index
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** A private lookup hint, never a grant. The existing ID may contain a historical document
 * path. Resolve the current URI from the local shelf and verify the bytes before playback.
 */
@Entity(
    primaryKeys = ["owner", "localId"],
    indices = [Index(value = ["owner", "hash"]), Index(value = ["localId"])]
)
data class LocalIndexEntry(
    val owner: String,
    val localId: String,
    val hash: String,
    val digest: String,
    val bytes: Long
) {
    override fun toString() = "LocalIndexEntry(redacted)"
}

private val fingerprint = Regex("[0-9a-f]{64}")
private val recordingHash = Regex("[0-9a-f]{32}")

internal fun localIndexOwner(owner: String) = owner == "guest" || fingerprint.matches(owner)
internal fun localIndexHash(hash: String) = recordingHash.matches(hash)

internal fun LocalIndexEntry.validForOwner(expected: String) =
    owner == expected && localId.startsWith("local:") && localContentUri(localId.removePrefix("local:")) &&
        localIndexHash(hash) && fingerprint.matches(digest) && bytes > 0

/** Reject partial or ambiguous input before touching the previous index. Two distinct files
 * with the same recording hash are valid candidates, but each file can occur only once.
 */
internal fun validateLocalIndex(owner: String, rows: List<LocalIndexEntry>) {
    require(localIndexOwner(owner))
    val ids = HashSet<String>(rows.size)
    require(rows.all { it.validForOwner(owner) && ids.add(it.localId) })
}

/** No existing file is opted in by upgrading. Keep every shelf and search record intact. */
val localIndexMigration = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE LocalIndexEntry (
            owner TEXT NOT NULL, localId TEXT NOT NULL, hash TEXT NOT NULL,
            digest TEXT NOT NULL, bytes INTEGER NOT NULL, PRIMARY KEY(owner, localId))""")
        db.execSQL("CREATE INDEX index_LocalIndexEntry_owner_hash ON LocalIndexEntry(owner, hash)")
        db.execSQL("CREATE INDEX index_LocalIndexEntry_localId ON LocalIndexEntry(localId)")
    }
}

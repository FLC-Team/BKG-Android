package cn.flc.bk

import cn.flc.bk.player.PlaybackState

/** Only indices backed by SavedSheet records are eligible. Favorites, queue data and files
 * live separately. Count every occurrence, including snapshots of confirmed empty playlists.
 */
data class SnapshotSummary(
    val shelf: String,
    val title: String,
    val added: Long,
    val entries: Int,
    val protectedByPlayer: Boolean
)

// Account rows can append ":entry:<fileId>" to a recording. Compare the same ID as Track.recordingId.
internal const val SNAPSHOT_SUMMARY_SQL = """
    SELECT s.shelf, s.title, s.added, COUNT(e.id) AS entries,
        MAX(CASE WHEN
            (CASE WHEN e.id LIKE 'kg:%' AND instr(e.id, ':entry:') > 0
                  THEN substr(e.id, 1, instr(e.id, ':entry:') - 1)
                  ELSE e.id END) IN (:recordings)
            THEN 1 ELSE 0 END) AS protectedByPlayer
    FROM SavedSheet AS s LEFT JOIN Entry AS e ON e.shelf = s.shelf
    WHERE substr(s.shelf, 1, length(:owner) + 7) = :owner || ':sheet:'
    GROUP BY s.shelf, s.title, s.added
    ORDER BY s.rowid DESC
"""

private val storedKinds = listOf(Kind.USER, Kind.PLAYLIST, Kind.ALBUM, Kind.ARTIST, Kind.RANK, Kind.DAILY)

/** Treat unknown and malformed keys as unavailable, including those from newer versions. */
internal fun String.snapshotKindFor(owner: String): Kind? {
    if (owner.isBlank() || ':' in owner || !startsWith("$owner:sheet:")) return null
    val key = removePrefix("$owner:sheet:")
    val id = key.substringAfter(':', "")
    if (id.isBlank() || ':' in id) return null
    return storedKinds.firstOrNull { it.name == key.substringBefore(':') }
}

internal fun SnapshotSummary.kindFor(owner: String) = shelf.snapshotKindFor(owner)

internal const val SNAPSHOT_LIMIT = 10

/** Prefer the oldest inactive ordinary list. A protected set may temporarily exceed the
 * budget. Reconsider it on the next publication without evicting that publication itself.
 */
internal fun snapshotVictims(
    owner: String, published: String, newestFirst: List<String>, protected: Set<String>
): List<String> {
    val ordinary = newestFirst.filter { it.snapshotKindFor(owner) != null }
    if (ordinary.size <= SNAPSHOT_LIMIT || published !in ordinary) return emptyList()
    return ordinary.asReversed().filterNot { it == published || it in protected }
        .take(ordinary.size - SNAPSHOT_LIMIT)
}

internal fun PlaybackState.protectedRecordings() =
    listOfNotNull(current, pending, failed, upcoming.firstOrNull()).map { it.recordingId }.distinct()

internal class SnapshotChanged : IllegalStateException()

/** Compare the exact preview inside the write transaction. All selected snapshots must still
 * exist and be unchanged. An unrelated new snapshot is never included in a previous confirmation.
 */
internal fun canRemoveSnapshots(owner: String, selected: List<SnapshotSummary>, current: List<SnapshotSummary>) =
    selected.isNotEmpty() && selected.distinctBy { it.shelf }.size == selected.size &&
        selected.all { it.kindFor(owner) != null && !it.protectedByPlayer && it in current }

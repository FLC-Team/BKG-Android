package cn.flc.bk

import cn.flc.bk.player.Track
import java.net.URI
import kotlin.math.abs

private val mediaAudio = Regex("""content://media/(?:external|external_primary)/(?:audio/media|file)/([1-9][0-9]*)""")
private val audioDocument = Regex(
    """content://com\.android\.providers\.media\.documents/document/audio(?::|%3[Aa])([1-9][0-9]*)"""
)

/** Match only platform media IDs. A title, duration, file name or third-party document ID is insufficient. */
internal fun mediaAlias(uri: String): String? {
    val match = mediaAudio.matchEntire(uri) ?: audioDocument.matchEntire(uri) ?: return null
    val id = match.groupValues[1].toLongOrNull() ?: return null
    return "content://media/external/audio/media/$id"
}

/** Downloads IDs are provider-specific. Ask the platform for a MediaStore URI when supported,
 * never interpret the numeric suffix of an arbitrary document as an audio ID.
 */
internal fun canMapAudioDocument(raw: String, api: Int): Boolean = api >= 29 &&
    (raw.startsWith("content://com.android.externalstorage.documents/document/") ||
        api >= 30 && raw.startsWith("content://com.android.providers.downloads.documents/document/")) &&
    localContentUri(raw)

/** A media-library permission only covers a direct MediaStore row. A document provider
 * always needs its own retained grant, even if a corresponding media ID is known.
 */
internal fun canReadImportedAudio(raw: String, grants: Set<String>, broad: Boolean): Boolean =
    localContentUri(raw) && (raw in grants || broad && raw.startsWith("content://media/") && mediaAlias(raw) != null)

/** Accept provider paths only. A URL, a user-qualified authority or a signed query must not
 * become a replacement for a local queue entry. Document IDs can contain encoded slashes.
 */
internal fun localContentUri(value: String?): Boolean {
    if (value == null || !value.startsWith("content://") || value.length > 8192) return false
    val parsed = try { URI(value) } catch (_: java.net.URISyntaxException) { return false }
    return parsed.rawAuthority?.matches(providerName) == true &&
        !parsed.rawPath.isNullOrBlank() && parsed.rawPath != "/" &&
        parsed.rawQuery == null && parsed.rawFragment == null &&
        parsed.path.none { it.isISOControl() || it == '\\' }
}

private val providerName = Regex("[a-zA-Z0-9_][a-zA-Z0-9._-]*")

internal fun Track.localReference() = id.startsWith("local:content://") && localContentUri(uri) &&
    hash == null && cloudAudioId.isEmpty() && audioId.isEmpty()

private fun String.knownTag() = trim().takeUnless { it.isEmpty() || it == "本地音乐" || it == "<unknown>" }

/** The system sometimes rounds scanner durations. Explicitly conflicting tags or length
 * must veto an automatic alias merge, even when an old MediaStore number has been reused.
 */
internal fun Track.conflictsWith(candidate: Track): Boolean {
    fun different(a: String, b: String) =
        a.knownTag() != null && b.knownTag() != null && !a.trim().equals(b.trim(), ignoreCase = true)
    return different(title, candidate.title) || different(artist, candidate.artist) ||
        different(album, candidate.album) || durationMs > 0 && candidate.durationMs > 0 &&
        abs(durationMs - candidate.durationMs) > 1_000L
}

internal class LocalSelectionError(val reason: String) : Exception(reason)

/** Explicitly moving a link to another URI requires comparable metadata in addition to
 * user confirmation. This is never used to discover duplicates during a library scan.
 */
internal fun validateLocalSelection(original: Track, candidate: Track, aliases: Map<String, String>) {
    if (!original.localReference() || !candidate.localReference())
        throw LocalSelectionError("只能关联本地音频文件")
    if (original.conflictsWith(candidate))
        throw LocalSelectionError("歌名、歌手、专辑或时长与原记录不符，请选择原曲")
    val source = checkNotNull(original.uri)
    val next = checkNotNull(candidate.uri)
    val identity = aliases[source] ?: mediaAlias(source)
    if (source == next || identity != null && identity == (aliases[next] ?: mediaAlias(next))) return
    if (original.title.knownTag() == null || candidate.title.knownTag() == null ||
        original.durationMs <= 0L || candidate.durationMs <= 0L ||
        original.artist.knownTag() != null && candidate.artist.knownTag() == null)
        throw LocalSelectionError("缺少核对原曲所需的标签或时长，可用“选择文件”另行导入")
}

internal fun validateLocalTarget(
    rows: List<Track>, original: Track, candidate: Track, aliases: Map<String, String>
) {
    validateLocalSelection(original, candidate, aliases)
    if (rows.singleOrNull { it.id == original.id } != original)
        throw LocalSelectionError("本地列表已变化，请重新选择")
    val selected = checkNotNull(candidate.uri)
    val alias = aliases[selected] ?: mediaAlias(selected)
    if (rows.any { row ->
            row.id != original.id && (row.uri == selected || row.id == candidate.id ||
                alias != null && (alias == row.uri?.let { aliases[it] ?: mediaAlias(it) } ||
                    row.id == "local:$alias"))
        }) throw LocalSelectionError("文件已在本地列表中。请先核对重复条目，原记录已保留")
}

data class LocalDocument(val id: String, val uri: String)
data class LocalUpdate(val tracks: List<Track>, val obsolete: List<String>, val added: Int, val conflicts: Int = 0)

/** Missing tags cannot prove or disprove a match. Compare every known tag with the first
 * available one, and the longest duration with the shortest, even in a batch of aliases.
 */
private fun List<Track>.metadataEvidence(): Track {
    val first = first()
    return first.copy(
        title = firstNotNullOfOrNull { it.title.knownTag() } ?: first.title,
        artist = firstNotNullOfOrNull { it.artist.knownTag() } ?: first.artist,
        album = firstNotNullOfOrNull { it.album.knownTag() } ?: first.album,
        durationMs = minOf { it.durationMs.takeIf { ms -> ms > 0 } ?: Long.MAX_VALUE }
            .takeUnless { it == Long.MAX_VALUE } ?: 0L
    )
}

private fun Track.completeFrom(known: Track, stableId: String = id) = copy(
    id = stableId,
    title = title.takeIf { it.knownTag() != null } ?: known.title,
    artist = artist.takeIf { it.knownTag() != null } ?: known.artist,
    album = album.takeIf { it.knownTag() != null } ?: known.album,
    durationMs = durationMs.takeIf { it > 0 } ?: known.durationMs
)

internal data class AudioSelection(val tracks: List<Track>, val denied: Int = 0, val conflicts: Int = 0)

/** Android limits persistent document grants. Resolve aliases before taking any, reject
 * conflicting groups, then reuse a retained permission or acquire just one per recording.
 */
internal fun selectAudioGrants(
    tracks: List<Track>, aliases: Map<String, String>, before: Set<String>, broad: Boolean,
    take: (String) -> Boolean
): AudioSelection {
    val groups = tracks.groupBy {
        val raw = checkNotNull(it.uri)
        aliases[raw] ?: mediaAlias(raw) ?: raw
    }
    var denied = 0
    var conflicts = 0
    val accepted = groups.values.mapNotNull { rows ->
        val known = if (rows.size > 1) rows.metadataEvidence() else rows.first()
        if (rows.any { !it.localReference() || known.conflictsWith(it) }) {
            conflicts++
            return@mapNotNull null
        }
        val retained = rows.firstOrNull { it.uri in before }
            ?: rows.firstOrNull { take(checkNotNull(it.uri)) }
            ?: rows.firstOrNull { canReadImportedAudio(checkNotNull(it.uri), before, broad) }
        if (retained == null) denied++
        retained?.completeFrom(known)
    }
    return AudioSelection(accepted, denied, conflicts)
}

/** Combine only touched entries. Retain existing IDs used by favorites, queue snapshots and manual lyrics. */
internal fun localUpdate(
    existing: List<Track>,
    incoming: List<Track>,
    aliases: Map<String, String>,
    grants: Set<String>
): LocalUpdate {
    val byUri = existing.associateBy { it.uri }
    val byId = existing.associateBy { it.id }
    fun key(track: Track): String {
        val uri = checkNotNull(track.uri)
        val prior = byUri[uri] ?: byId[track.id]
        val alias = aliases[uri] ?: mediaAlias(uri) ?: mediaAlias((prior?.id ?: track.id).removePrefix("local:"))
            ?: prior?.uri?.let(::mediaAlias)
        return if (alias != null) "local:$alias" else byUri[uri]?.id ?: track.id
    }
    val saved = existing.filter { it.uri != null }.groupBy(::key)
    val obsolete = mutableListOf<String>()
    var added = 0
    val grouped = incoming.groupBy(::key)
    val evidence = mutableMapOf<String, Track>()
    val blocked = mutableSetOf<String>()
    for ((id, batch) in grouped) {
        val old = saved[id].orEmpty()
        if (batch.size == 1 && old.isEmpty()) continue
        val records = batch + old
        val known = records.metadataEvidence()
        if (records.any { known.conflictsWith(it) }) blocked.add(id)
        else evidence[id] = known
    }
    // A reselected document can own its historical ID while now mapping to another media
    // row. Never give that ID away on a partial rescan or when its new group cannot commit.
    for ((id, batch) in grouped) {
        val occupied = byId[id] ?: continue
        val raw = occupied.uri
        val historical = id.removePrefix("local:")
        // A stable ID may name an obsolete third-party document after a manual move.
        // It cannot reconnect the old URI based on matching tags alone.
        if (raw == null || raw != historical && aliases[raw] == null && mediaAlias(raw) == null &&
            mediaAlias(historical) == null && batch.none { it.uri == raw } && batch.any { it.uri == historical }) {
            blocked.add(id)
            continue
        }
        val current = key(occupied)
        if (current != id && (current !in grouped || current in blocked || current in byId ||
                batch.any { occupied.conflictsWith(it) })) blocked.add(id)
    }
    val tracks = grouped.mapNotNull { (id, batch) ->
        if (id in blocked) return@mapNotNull null
        val old = saved[id].orEmpty()
        // A document may have been reindexed. Never reuse its previous MediaStore ID for another row.
        val retained = old.firstOrNull { it.id == id } ?: old.firstOrNull {
            val original = mediaAlias(it.id.removePrefix("local:"))
            original == null || "local:$original" == id || it.id !in grouped || it.id in blocked
        }
        if (old.isEmpty()) added++
        old.filterNot { it.id == retained?.id }.forEach { obsolete.add(it.id) }
        // Prefer a durable SAF grant to a broad library permission that the user may later revoke.
        val document = batch.firstOrNull { it.uri == retained?.uri && it.uri in grants }
            ?: batch.firstOrNull { it.uri in grants } ?: old.firstOrNull { it.uri in grants }
        val song = document ?: batch.first()
        song.completeFrom(evidence[id] ?: song, retained?.id ?: id)
    }
    return LocalUpdate(tracks, obsolete, added, blocked.size)
}

internal data class LocalImport(
    val tracks: List<Track>, val denied: Int = 0, val failed: Int = 0, val picked: Boolean = false
) {
    fun message(count: Int, added: Int, conflicts: Int = 0): String = buildString {
        if (count > 0 || denied + failed + conflicts == 0) append("已读取 ${count} 首，新增 ${added} 首")
        if (conflicts > 0) {
            if (isNotEmpty()) append("，")
            append("${conflicts} 组来源或信息不符，已保留原记录，请重新选择核对")
        }
        if (denied > 0) {
            if (isNotEmpty()) append("，")
            append("${denied} 个文件没有长期读取权限，请重新选择")
        }
        if (failed > 0) {
            if (isNotEmpty()) append("，")
            append("${failed} 个文件无法读取或格式不支持")
        }
    }
}

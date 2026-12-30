package cn.flc.bk

import cn.flc.bk.player.Track
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import uniffi.bk_core.AccountPlaylist
import uniffi.bk_core.CollectionInfo

private val mediaHash = Regex("[0-9a-f]{32}")
private val publicId = Regex("[a-zA-Z0-9_-]{1,128}")
internal fun publicPlaylistId(id: String) = publicId.matches(id) && id.any { it != '0' } &&
    id.lowercase() !in setOf("null", "undefined", "nan", "-1")
internal fun safeId(id: String) = !id.startsWith('0') && id.all { it in '0'..'9' } &&
    (id.toLongOrNull() ?: 0L) in 1..9_007_199_254_740_991L

internal val Track.libraryHash: String?
    get() = hash?.lowercase()?.takeIf { mediaHash.matches(it) && id.startsWith("kg:") && uri == null }

internal val CollectionInfo.originId get() = sourceGid.ifBlank { id }

/** Keep system favorites recognizable even when an older server omits the explicit marker. */
internal fun reservedPlaylistName(name: String) = name.trim() in setOf("我喜欢", "我喜欢的音乐")

internal fun AccountPlaylist.asCard() = CollectionInfo(listId, title, cover)

/** Retain the verified creator's list ID for retries when public details omit it.
 * Only the separate account target supplies the list ID for writes.
 */
internal fun AccountPlaylist.collectionSource() =
    CollectionInfo(globalId, title, cover, ownerId = ownerId, sourceListId = copySourceListId)

internal val AccountPlaylist.editable get() = canEdit && kind in setOf("created", "favorite")
internal val AccountPlaylist.deletable get() =
    canDelete && !favoriteCandidate && kind in setOf("created", "collected")

/** Confirm the source independently of the display name and reject competing account entries. */
internal fun List<AccountPlaylist>.collectedCopy(source: CollectionInfo): AccountPlaylist? {
    val matches = filter { it.globalId == source.originId || it.globalId == source.id }
    if (matches.isEmpty()) return null
    val row = matches.singleOrNull()
    check(row != null && row.kind == "collected" && row.globalId == source.originId &&
        safeId(row.listId) && row.ownerId == source.ownerId && row.ownerId != row.accountId) {
        "收藏来源或目标存在冲突，请刷新账号歌单"
    }
    return row
}

/** A collected list is never a general editing destination. Only a distinct, linked account
 * copy can receive missing source songs, and the native write path repeats these checks.
 */
internal fun AccountPlaylist.acceptsCopy(source: CollectionInfo) =
    kind == "collected" && !favoriteCandidate && safeId(listId) && safeId(accountId) &&
        safeId(ownerId) && ownerId != accountId && ownerId == source.ownerId &&
        publicPlaylistId(copyGlobalId) && copyGlobalId != source.id && copyGlobalId != source.originId &&
        globalId == source.originId && safeId(copySourceListId) &&
        copySourceListId == source.sourceListId && copySourceListId != listId

internal enum class ChangeType(val text: String) {
    CREATE("新建歌单"), COLLECT("收藏歌单"), DELETE("移除歌单"), ADD("添加歌曲"), REMOVE("移除歌曲")
}

/** Capture the exact rows on which the user acted. Never substitute a recording ID for a file ID. */
internal sealed interface PlaylistChange {
    data class Create(val name: String, val privateList: Boolean) : PlaylistChange
    data class Collect(val source: CollectionInfo, val target: AccountPlaylist? = null) : PlaylistChange
    data class Delete(val target: AccountPlaylist) : PlaylistChange
    data class Edit(
        val target: AccountPlaylist, val tracks: List<Track>, val remove: Boolean,
        val copyFrom: CollectionInfo? = null
    ) : PlaylistChange
}

internal fun fingerprint(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

/** Persist evidence for a read-only check after loss of connectivity or process death.
 * No write body, private playlist name, login data, URL or replay token is stored.
 */
internal data class PlaylistCheck(
    val type: ChangeType,
    val target: String,
    val expected: Set<String> = emptySet(),
    val returnedId: String = "",
    val operationId: String = java.util.UUID.randomUUID().toString()
) {
    val needsRows get() = type == ChangeType.ADD || type == ChangeType.REMOVE

    fun encode(): String = JSONObject().put("version", 1).put("type", type.name)
        .put("target", target).put("expected", JSONArray(expected.toList()))
        .put("returnedId", returnedId).put("operationId", operationId).toString()

    fun matches(lists: List<AccountPlaylist>, rows: List<Track>? = null): Boolean = when (type) {
        ChangeType.CREATE -> lists.count {
            it.kind == "created" && safeId(it.listId) && it.listId !in expected && fingerprint(it.title.trim()) == target &&
                (returnedId.isEmpty() || it.listId == returnedId)
        } == 1
        ChangeType.COLLECT -> lists.singleOrNull { it.globalId == target }?.let {
            it.kind == "collected" && safeId(it.listId) && (returnedId.isEmpty() || it.listId == returnedId)
        } == true
        ChangeType.DELETE -> lists.none { it.listId == target }
        ChangeType.ADD -> rows != null && rows.mapNotNull { it.libraryHash }.toSet().containsAll(expected)
        ChangeType.REMOVE -> rows != null && rows.all { safeId(it.fileId) && it.fileId !in expected }
    }

    companion object {
        fun decode(raw: String): PlaylistCheck {
            // Both v1 layouts contain one object and one flat array of IDs. No field can
            // contain brackets. Reject excessive nesting before the recursive platform parser.
            require(raw.trim().let { it.startsWith('{') && it.endsWith('}') } &&
                raw.count { it == '{' } == 1 && raw.count { it == '[' } == 1)
            val json = JSONObject(raw)
            require(json.opt("version") == 1)
            val array = json.getJSONArray("expected")
            val check = PlaylistCheck(ChangeType.valueOf(json.getString("type")), json.getString("target"),
                List(array.length()) { array.getString(it) }.toSet(), json.getString("returnedId"),
                json.optString("operationId", ""))
            require(check.operationId.isEmpty() || java.util.UUID.fromString(check.operationId).toString() == check.operationId)
            require(check.returnedId.isEmpty() || safeId(check.returnedId))
            require(check.expected.size == array.length())
            require(when (check.type) {
                ChangeType.CREATE -> check.target.matches(Regex("[0-9a-f]{64}")) && check.expected.all(::safeId)
                ChangeType.COLLECT -> publicId.matches(check.target) && check.target != "0" && check.expected.isEmpty()
                ChangeType.DELETE -> safeId(check.target) && check.expected.isEmpty()
                ChangeType.ADD -> safeId(check.target) && check.expected.size in 1..1000 && check.expected.all(mediaHash::matches)
                ChangeType.REMOVE -> safeId(check.target) && check.expected.size in 1..1000 && check.expected.all(::safeId)
            })
            return check
        }
    }
}

/** Revalidate the captured destination against a complete, fresh directory before any mutation. */
internal fun PlaylistChange.prepare(
    lists: List<AccountPlaylist>,
    rows: List<Track> = emptyList(),
    indexed: Map<String, List<Track>>? = null
): PlaylistCheck {
    fun verify(target: AccountPlaylist) {
        check(safeId(target.listId)) { "无效的账号歌单编号" }
        val fresh = lists.singleOrNull { it.listId == target.listId }
        check(fresh != null && fresh.copy(cover = target.cover) == target) { "歌单已变化，请刷新后重新选择" }
    }
    return when (this) {
        is PlaylistChange.Create -> {
            check(name.isNotBlank() && name.length <= 200) { "请输入 1–200 字的歌单名称" }
            check(!reservedPlaylistName(name)) { "名称与系统收藏歌单相同，请换一个名称" }
            val key = fingerprint(name.trim())
            PlaylistCheck(ChangeType.CREATE, key, lists.filter { it.title.trim() == name.trim() &&
                safeId(it.listId) }.map { it.listId }.toSet())
        }
        is PlaylistChange.Collect -> {
            check(publicPlaylistId(source.originId)) { "缺少原始歌单编号" }
            check(target == null && lists.none { it.globalId == source.originId || it.globalId == source.id }) {
                "账号中已有此歌单"
            }
            PlaylistCheck(ChangeType.COLLECT, source.originId)
        }
        is PlaylistChange.Delete -> {
            verify(target)
            check(target.deletable) { "系统歌单或来源不明确的歌单不能删除" }
            PlaylistCheck(ChangeType.DELETE, target.listId)
        }
        is PlaylistChange.Edit -> {
            verify(target)
            val allowed = if (copyFrom == null) target.editable else
                !remove && target.acceptsCopy(copyFrom) && lists.collectedCopy(copyFrom)?.listId == target.listId &&
                    lists.none { it.listId != target.listId &&
                        (it.globalId == target.copyGlobalId || it.copyGlobalId == target.copyGlobalId) }
            check(allowed && tracks.size in 1..1000) { "歌单不可编辑或选择数量无效" }
            if (remove) {
                val byFile = indexed ?: rows.groupBy { it.fileId }
                val files = tracks.map { song ->
                    val id = song.fileId
                    val current = byFile[id]?.singleOrNull()
                    check(safeId(id) && current != null &&
                        current.recordingId == song.recordingId && current.libraryHash == song.libraryHash) {
                        "曲目条目已变化或缺少编号，请刷新后重选"
                    }
                    id
                }.toSet()
                check(files.size == tracks.size) { "曲目条目重复，请重新选择" }
                PlaylistCheck(ChangeType.REMOVE, target.listId, files)
            } else {
                val hashes = tracks.map { song ->
                    check(song.title.isNotBlank() && song.title.length <= 1000) { "歌曲名称为空或过长" }
                    check(listOf(song.albumId, song.audioId).all { it.isEmpty() || it == "0" || safeId(it) }) {
                        "曲库或专辑编号无效，请刷新后重选"
                    }
                    checkNotNull(song.libraryHash) { "仅支持添加曲库歌曲" }
                }.toSet()
                PlaylistCheck(ChangeType.ADD, target.listId, hashes)
            }
        }
    }
}

/** Respect the service's 1000-row limit without silently changing the selection or replaying a batch. */
internal fun PlaylistChange.batches(current: List<Track>): List<PlaylistChange> {
    if (this !is PlaylistChange.Edit) return listOf(this)
    val chosen = if (remove) {
        check(tracks.distinctBy { it.fileId }.size == tracks.size) { "曲目条目重复，请重新选择" }
        tracks
    } else {
        val already = current.mapNotNull { it.libraryHash }.toSet()
        tracks.distinctBy { it.libraryHash }.filter { it.libraryHash !in already }
    }
    check(chosen.isNotEmpty()) { if (remove) "请选择要移除的歌曲" else "歌曲已在此歌单中" }
    return chosen.chunked(1000).map { copy(tracks = it) }
}

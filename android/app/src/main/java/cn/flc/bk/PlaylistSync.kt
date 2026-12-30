package cn.flc.bk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.flc.bk.player.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.bk_core.AccountPlaylist
import uniffi.bk_core.CollectionInfo

internal interface PlaylistPort {
    val userId: String
    fun current(): Boolean
    suspend fun binding(): String
    suspend fun bind(id: String)
    suspend fun journal(): PlaylistCheck?
    suspend fun journal(check: PlaylistCheck?)
    suspend fun cachedHearts(): List<Track>
    suspend fun directory(binding: String): List<AccountPlaylist>
    suspend fun source(card: CollectionInfo): CollectionInfo
    suspend fun sourceSongs(id: String): List<Track>
    suspend fun songs(id: String): List<Track>
    suspend fun publish(list: AccountPlaylist, tracks: List<Track>, visited: Boolean)
    suspend fun drop(id: String)
    suspend fun send(change: PlaylistChange): String
}

internal class DefiniteRejection(message: String) : IllegalStateException(message)

internal data class AccountMusic(
    val lists: List<AccountPlaylist> = emptyList(),
    val hearts: List<Track> = emptyList(),
    private val hashes: Set<String> = emptySet(),
    val heartId: String? = null,
    val loaded: Boolean = false,
    val busy: Boolean = false,
    val pending: PlaylistCheck? = null,
    val inspected: Boolean = false,
    val message: String? = null
) {
    val favorite get() = lists.singleOrNull { it.kind == "favorite" }
    val verified get() = loaded && heartId != null && heartId == favorite?.listId
    val editable get() = loaded && !busy && pending == null
    fun contains(song: Track) = song.libraryHash in hashes
}

/** Serialize reads and mutations across activity and session replacements. A journal can only cause
 * a read, never another mutation. All published states originate from complete account-scoped reads.
 */
internal class PlaylistSync(
    private val port: PlaylistPort,
    private val announce: (String) -> Unit,
    private val changed: (String, List<Track>?) -> Unit,
    private val waitingForOpen: (String) -> Boolean = { false }
) {
    companion object {
        private val gate = Mutex()

        /** Coordinate snapshot cleanup with account mutations, publication and recovery. */
        internal suspend fun <T> withSnapshotLock(block: suspend () -> T): T = gate.withLock { block() }
    }

    var state by mutableStateOf(AccountMusic())
        private set
    private var hydrated = false

    private suspend fun guard() {
        currentCoroutineContext().ensureActive()
        if (!port.current()) throw CancellationException("Account changed")
    }

    /** Rebuild only on a full replacement, never for busy flags or progress messages. */
    private suspend fun setHearts(rows: List<Track>, id: String?) {
        val index = withContext(Dispatchers.Default) { rows.mapNotNullTo(HashSet()) { it.libraryHash } }
        guard()
        state = state.copy(heartId = id, hearts = rows, hashes = index)
    }

    private suspend fun directory(binding: String? = null): List<AccountPlaylist> {
        val rows = port.directory(binding ?: port.binding())
        guard()
        check(rows.all { it.accountId == port.userId && it.listId.isNotBlank() } &&
            rows.distinctBy { it.listId }.size == rows.size) { "无法确认歌单归属，请重新读取" }
        return rows
    }

    /** The local copy belongs to this login's owner, but cannot prove a cloud list ID or edit rights. */
    private suspend fun restoreHearts() {
        if (hydrated) return
        guard()
        val saved = port.cachedHearts()
        guard()
        setHearts(saved, null)
        hydrated = true
    }

    /** A refresh error invalidates edit rights, while keeping the last successfully displayed rows. */
    private suspend fun perform(action: suspend () -> Unit) {
        if (state.busy) {
            announce("正在核对账号歌单，请稍候")
            return
        }
        state = state.copy(busy = true, message = null)
        try {
            gate.withLock {
                guard()
                val receipt = try {
                    port.journal()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A damaged receipt is not an empty receipt. Keep any outstanding check intact
                    // and allow only the independent, read-only favorite snapshot to be restored.
                    restoreHearts()
                    throw IllegalStateException("无法读取歌单操作记录，已暂停修改。请点“刷新”重试。", e)
                }
                guard()
                state = state.copy(pending = receipt, inspected = state.inspected && state.pending == receipt)
                restoreHearts()
                action()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            guard()
            val reason = e.message?.takeIf {
                e is IllegalStateException && it.length <= 100 && "://" !in it && it.any { c -> c in '一'..'龥' }
            } ?: "读取失败，请检查网络和可用空间"
            state = state.copy(loaded = false, inspected = false, message = reason)
            announce(reason)
        } finally {
            state = state.copy(busy = false)
        }
    }

    private suspend fun publish(list: AccountPlaylist, rows: List<Track>, visited: Boolean = false) {
        guard()
        // A confirmed read-back can fulfil an open queued behind our gate. The screen
        // callback cancels that queued read, so count the visit here, even if it arrived
        // while an in-place update was suspended. Do not send a second network request.
        fun viewing() = list.kind != "favorite" && waitingForOpen(list.listId)
        val accessed = visited || viewing()
        port.publish(list, rows, accessed)
        guard()
        if (!accessed && viewing()) {
            port.publish(list, rows, visited = true)
            guard()
        }
        if (list.kind == "favorite") setHearts(rows, list.listId)
        if (!visited) changed(list.listId, rows)
    }

    /** Manual binding is only possible after a complete directory supplied a genuine candidate. */
    suspend fun refresh(binding: String? = null) = perform {
        if (binding != null) check(state.pending == null && state.lists.any {
            it.listId == binding && it.favoriteCandidate
        }) { "请重新确认收藏歌单" }
        val lists = directory(binding ?: port.binding())
        val favorite = lists.singleOrNull { it.kind == "favorite" }
        if (binding != null) {
            check(favorite?.listId == binding) { "此歌单不可绑定，请刷新" }
            port.bind(binding)
            guard()
        }
        // Reconfirming the directory after a failure leaves cached songs available for display.
        // Only a successful publication can reactivate them as recommendation seeds.
        val confirmed = state.heartId?.takeIf { state.verified && it == favorite?.listId }
        state = state.copy(lists = lists, loaded = true, inspected = false, heartId = confirmed)
        val check = state.pending
        if (check != null) reconcile(check, lists)
        if (favorite != null && (check?.needsRows != true || check.target != favorite.listId)) {
            publish(favorite, port.songs(favorite.listId))
        }
    }

    /** Opening the same private list during an update waits for the confirmed server snapshot. */
    suspend fun open(id: String): List<Track> = gate.withLock {
        guard()
        val rows = port.songs(id)
        guard()
        val list = state.lists.singleOrNull { it.listId == id }
        if (list != null) publish(list, rows, visited = true)
        rows
    }

    private suspend fun remember(value: PlaylistCheck?) {
        guard()
        port.journal(value)
        guard()
        state = state.copy(pending = value, inspected = false)
    }

    private data class Reconciled(val accepted: Boolean, val tracks: List<Track>?)

    /** Never infer success from a transport error. Re-read the affected resource including empty lists. */
    private suspend fun reconcile(check: PlaylistCheck, lists: List<AccountPlaylist>): Reconciled {
        guard()
        val target = lists.singleOrNull { it.listId == check.target }
        val rows = if (check.needsRows && target != null) port.songs(target.listId) else null
        guard()
        if (rows != null && target != null) publish(target, rows)
        if (check.type == ChangeType.DELETE && target == null) {
            port.drop(check.target)
            guard()
            changed(check.target, null)
        }
        state = state.copy(lists = lists, loaded = true)
        val matched = withContext(Dispatchers.Default) { check.matches(lists, rows) }
        guard()
        if (!matched) {
            state = state.copy(inspected = true, message = "云端列表与预期不一致，已保留实际结果。请核对后再操作")
            return Reconciled(false, rows)
        }
        remember(null)
        return Reconciled(true, rows)
    }

    /** Explicit dismissal is offered only after a successful read showing a conflicting outcome. */
    suspend fun acknowledge() = perform {
        check(state.inspected && state.pending != null) { "请先读取当前云端状态" }
        remember(null)
        announce("已保留云端现状，没有重发操作")
    }

    suspend fun edit(change: PlaylistChange) = perform {
        check(state.loaded && state.pending == null) { "请先核对云端歌单" }
        val lists = directory()
        if (change is PlaylistChange.Collect) {
            collect(change, lists)
            return@perform
        }
        val before = if (change is PlaylistChange.Edit) {
            val target = change.target
            check(change.copyFrom == null && lists.any { it.listId == target.listId && it.editable }) { "此歌单不可编辑" }
            port.songs(target.listId)
        } else emptyList()
        guard()
        val result = submit(change, lists, before) ?: return@perform
        announce(if (result.completed > 0) "云端已确认 ${result.completed} 首歌曲" else "云端歌单已更新")
    }

    private fun warn(message: String) {
        state = state.copy(message = message)
        announce(message)
    }

    /** Re-resolve public provenance for every explicit attempt. Retrying a captured copy
     * must never create a replacement, even if the original was removed on another device.
     */
    private suspend fun collect(change: PlaylistChange.Collect, lists: List<AccountPlaylist>) {
        val card = change.source
        val detail = port.source(card)
        guard()
        val origin = detail.sourceGid.takeUnless { it.isEmpty() || it == detail.id } ?: card.originId
        val source = detail.copy(
            title = detail.title.ifBlank { card.title },
            ownerId = detail.ownerId.ifBlank { card.ownerId },
            sourceListId = detail.sourceListId.ifBlank { card.sourceListId },
            sourceGid = origin
        )
        check(source.id == card.id && publicPlaylistId(source.id) && publicPlaylistId(origin) &&
            (card.originId == card.id || card.originId == origin) &&
            safeId(source.ownerId) && source.ownerId != port.userId && safeId(source.sourceListId) &&
            (card.ownerId.isEmpty() || card.ownerId == source.ownerId) &&
            (card.sourceListId.isEmpty() || card.sourceListId == source.sourceListId)) {
            "无法确认公开歌单来源，请刷新"
        }
        val existing = lists.collectedCopy(source)
        val selected = change.target
        check(selected == null || existing?.copy(cover = selected.cover) == selected) { "收藏副本已变化，请重新选择" }
        state = state.copy(lists = lists)
        val target = existing ?: run {
            val receipt = submit(PlaylistChange.Collect(source), lists, emptyList()) ?: return
            if (receipt.unknown) {
                warn("收藏目录已确认，提交回执丢失。请点“核对并补齐”检查歌曲")
                return
            }
            checkNotNull(state.lists.collectedCopy(source)) { "无法确认收藏副本，请刷新" }
        }
        try {
            checkCollection(source, target)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DefiniteRejection) {
            guard()
            warn("已收藏，云端拒绝向收藏副本添加歌曲，未再次提交")
        } catch (e: Exception) {
            throw IllegalStateException("已收藏，曲目未核对完成。请刷新账号歌单后点“核对并补齐”", e)
        }
    }

    /** Compare complete lists by recording hash. Only the acknowledged cloud read-back can
     * prove completion, including songs already present before the first addition.
     */
    private suspend fun checkCollection(source: CollectionInfo, target: AccountPlaylist) {
        val original = port.sourceSongs(source.originId)
        guard()
        val lists = directory()
        check(lists.collectedCopy(source)?.copy(cover = target.cover) == target) { "收藏副本已变化" }
        state = state.copy(lists = lists)
        val before = port.songs(target.listId)
        publish(target, before)
        val (songs, skipped) = withContext(Dispatchers.Default) {
            val available = original.playableRows()
            check(available.all { it.libraryHash != null } && before.all { it.libraryHash != null }) {
                "歌单中有无法核对的歌曲"
            }
            available.distinctBy { it.libraryHash } to (original.size - available.size)
        }
        suspend fun missing(rows: List<Track>) = withContext(Dispatchers.Default) {
            val hashes = rows.mapNotNullTo(HashSet()) { it.libraryHash }
            songs.filter { it.libraryHash !in hashes }
        }
        val needed = missing(before)
        guard()
        if (needed.isNotEmpty()) {
            if (!target.acceptsCopy(source)) {
                warn("已收藏，缺少 ${needed.size} 首。无法确认当前账号有可写副本，未添加歌曲")
                return
            }
            val result = submit(PlaylistChange.Edit(target, needed, false, source), lists, before) ?: return
            check(state.lists.collectedCopy(source)?.copy(cover = target.cover) == target) { "收藏副本已变化" }
            val left = missing(result.observed)
            guard()
            if (left.isNotEmpty()) {
                warn("已收藏，仍缺少 ${left.size} 首。请点“核对并补齐”重试")
                return
            }
        }
        val note = if (skipped == 0) "" else "，跳过 $skipped 个受限条目"
        announce("已收藏，云端已核对 ${songs.size} 首歌曲$note")
    }

    private data class Submitted(val completed: Int, val observed: List<Track>, val unknown: Boolean)

    /** Share one journal, one-shot dispatch and read-back policy with ordinary song edits. */
    private suspend fun submit(
        verified: PlaylistChange, initial: List<AccountPlaylist>, before: List<Track>
    ): Submitted? {
        var lists = initial
        val target = (verified as? PlaylistChange.Edit)?.target
        // Validate the whole selection before sending its first batch. Index file IDs only once.
        val (batches, first) = withContext(Dispatchers.Default) {
            val all = verified.batches(before)
            val byFile = if (verified is PlaylistChange.Edit && verified.remove) before.groupBy { it.fileId } else emptyMap()
            all to all.map { it.prepare(lists, before, byFile) }.first()
        }
        guard()
        if (target != null && target.kind == "favorite") publish(target, before)
        var completed = 0
        var observed = before
        var unknown = false
        for ((index, selection) in batches.withIndex()) {
            // A concurrent editor may have added a later song or reassigned its file ID.
            val batch = if (index > 0 && selection is PlaylistChange.Edit && !selection.remove) {
                val present = withContext(Dispatchers.Default) { observed.mapNotNullTo(HashSet()) { it.libraryHash } }
                val rest = selection.tracks.filter { it.libraryHash !in present }
                if (rest.isEmpty()) continue
                selection.copy(tracks = rest)
            } else selection
            var proof = if (index == 0) first else try {
                withContext(Dispatchers.Default) { batch.prepare(lists, observed) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                throw IllegalStateException("已核对 $completed 首，歌单已变化，其余曲目尚未提交", e)
            }
            remember(proof)
            val returned = try {
                guard()
                port.send(batch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: DefiniteRejection) {
                remember(null)
                throw e
            } catch (_: Exception) {
                // A disconnect, malformed response or timeout may occur after the server committed.
                unknown = true
                ""
            }
            guard()
            if (returned.isNotBlank()) {
                proof = proof.copy(returnedId = returned)
                remember(proof)
            }
            lists = directory()
            val result = reconcile(proof, lists)
            if (!result.accepted) {
                announce("结果未确认，请到账号歌单核对，未自动重发")
                return null
            }
            if (batch is PlaylistChange.Edit) {
                observed = checkNotNull(result.tracks)
                completed += batch.tracks.size
            }
            if (unknown && index < batches.lastIndex) {
                announce("已核对 $completed 首，其余曲目尚未提交")
                return null
            }
        }
        return Submitted(completed, observed, unknown)
    }
}

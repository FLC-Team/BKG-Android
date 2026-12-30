package cn.flc.bk

import android.app.Application
import android.util.AtomicFile
import cn.flc.bk.player.Track
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import uniffi.bk_core.AccountPlaylist
import uniffi.bk_core.ApiException
import uniffi.bk_core.BkClient

// The largest evidence set can name up to 1,000 pages of 30 existing 16-digit list IDs.
private const val JOURNAL_LIMIT = 1024 * 1024

/** AtomicFile can fail to open an existing file. Only a genuinely absent receipt or an
 * explicit zero-byte completion marker permits treating this account as having no pending check.
 */
internal fun readPlaylistReceipt(path: File, open: () -> FileInputStream): PlaylistCheck? {
    val input = try {
        open()
    } catch (e: FileNotFoundException) {
        val root = path.parentFile
        if (root?.canRead() == true && listOf(path, File(root, "${path.name}.bak")).all {
                Files.notExists(it.toPath(), LinkOption.NOFOLLOW_LINKS)
            }) return null
        throw e
    }
    val data = input.use {
        val size = it.channel.size()
        require(size in 0L..JOURNAL_LIMIT.toLong())
        val bytes = ByteArray(size.toInt())
        DataInputStream(it).readFully(bytes)
        check(it.read() < 0)
        bytes
    }
    return if (data.isEmpty()) null else PlaylistCheck.decode(data.decodeToString(throwOnInvalidSequence = true))
}

/** One port per immutable login. The recovery file belongs to the account, not the login instance. */
internal class AccountPlaylists(app: Application, private val active: ActiveScope) : PlaylistPort {
    private val login = checkNotNull(active.login)
    override val userId = login.profile.userId
    private val owner = active.owner
    private val bindingKey = "$owner:favoriteBinding"
    private val receipt = AtomicFile(File(app.noBackupFilesDir, "list-check-$owner.json"))

    override fun current() = Catalog.active.value === active && Account.client === login.client

    private suspend fun <T> request(block: suspend BkClient.() -> T): T {
        if (!current()) throw CancellationException("Account changed")
        return Catalog.request(login.client, block)
    }

    override suspend fun binding() = Catalog.prefs.getString(bindingKey, "").orEmpty()

    override suspend fun bind(id: String) = withContext(Dispatchers.IO) {
        val old = binding()
        if (!Catalog.prefs.edit().putString(bindingKey, id).commit()) {
            Catalog.prefs.edit().putString(bindingKey, old).apply()
            error("收藏绑定保存失败")
        }
    }

    override suspend fun journal(): PlaylistCheck? = withContext(Dispatchers.IO) {
        readPlaylistReceipt(receipt.baseFile, receipt::openRead)
    }

    /** An empty atomic record means a completed check, even across process death. */
    override suspend fun journal(check: PlaylistCheck?) = withContext(Dispatchers.IO) {
        val data = check?.encode().orEmpty().toByteArray()
        check(data.size <= JOURNAL_LIMIT)
        val out = receipt.startWrite()
        try {
            out.write(data)
            receipt.finishWrite(out)
        } catch (e: Exception) {
            receipt.failWrite(out)
            throw e
        }
        check(receipt.readFully().contentEquals(data)) { "未能保存操作状态，请检查存储空间" }
    }

    override suspend fun directory(binding: String) = request { playlistDirectory(binding) }
    override suspend fun source(card: uniffi.bk_core.CollectionInfo) = request { playlistSource(card.id) }
    override suspend fun cachedHearts() = Catalog.db.shelf("$owner:hearts").first()

    /** Always read the complete public list. A filtered page or a snapshot cannot prove a copy. */
    override suspend fun sourceSongs(id: String) = withContext(Dispatchers.IO) {
        val result = completePublicTracks(partial = {}) { page, size ->
            val data = request { playlist(id, page, size) }
            Results(data.tracks.map { it.publicRow(id) }, total = data.total, page = page,
                estimated = data.estimated, emptyPlaylistId = id.takeIf { data.confirmedEmpty })
        }
        check(result.tracks.isNotEmpty() || result.emptyPlaylistId == id) { "无法确认来源歌单为空" }
        result.tracks
    }

    override suspend fun songs(id: String) = withContext(Dispatchers.IO) {
        completeAccountTracks { page, size ->
            val data = request { userPlaylist(id, page, size) }
            AccountBatch(data.tracks.map { it.toSong().asPlaylistRow() }, data.total, data.estimated)
        }
    }

    override suspend fun publish(list: AccountPlaylist, tracks: List<Track>, visited: Boolean) {
        Catalog.db.saveAccountSheet(owner, list.listId, list.title, list.cover, list.kind == "favorite", tracks, visited, ::current)
    }

    override suspend fun drop(id: String) = Catalog.db.removeAccountSheet(owner, id)

    override suspend fun send(change: PlaylistChange): String = try {
        request {
            when (change) {
                is PlaylistChange.Create -> createPlaylist(change.name.trim(), change.privateList)
                is PlaylistChange.Collect -> collectPlaylist(change.source)
                is PlaylistChange.Delete -> {
                    deletePlaylist(change.target)
                    ""
                }
                is PlaylistChange.Edit -> {
                    when {
                        change.copyFrom != null -> addCollectedSongs(change.target, change.copyFrom,
                            change.tracks.map { it.toApi() })
                        change.remove -> removePlaylistSongs(change.target, change.tracks.map { it.fileId })
                        else -> addPlaylistSongs(change.target, change.tracks.map { it.toApi() })
                    }
                    ""
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: IllegalStateException) {
        when (e.cause) {
            is ApiException.WriteRejected, is ApiException.InvalidInput, is ApiException.Unconfigured,
            is ApiException.Challenge, is ApiException.Denied, is ApiException.RateLimited ->
                throw DefiniteRejection(e.message ?: "服务端拒绝了本次修改")
            else -> throw e
        }
    }
}

internal data class AccountBatch(val tracks: List<Track>, val total: Int, val estimated: Boolean)

internal suspend fun completeAccountTracks(read: suspend (Int, Int) -> AccountBatch): List<Track> =
    readCompletePlaylist(100, null) { page, size ->
        val batch = read(page, size)
        Results(batch.tracks, total = batch.total, page = page, estimated = batch.estimated)
    }.tracks

/** Publish only checked prefixes while reading. The caller can keep a previous complete
 * snapshot visible instead. A shielded position participates in paging like any other row.
 */
internal suspend fun completePublicTracks(
    partial: (Results) -> Unit,
    read: suspend (Int, Int) -> Results
): Results = readCompletePlaylist(50, partial, read)

/** Freeze the page directory for each preview and share its already detached chunks.
 * Pages have the same effective width except for the last one, so lookups stay constant-time.
 */
private class PlaylistRows(
    private val chunks: List<List<Track>>, private val width: Int, override val size: Int
) : AbstractList<Track>(), RandomAccess {
    override fun get(index: Int): Track {
        if (index !in indices) throw IndexOutOfBoundsException()
        return chunks[index / width][index % width]
    }
}

/** Both protocols use (page - 1) * size. A short first response may be a silent cap,
 * even when the estimated total equals that page's length. Probe at its actual width.
 * Once a total is known, neither a missing total nor a short page can override it.
 */
private suspend fun readCompletePlaylist(
    initialSize: Int,
    partial: ((Results) -> Unit)?,
    read: suspend (Int, Int) -> Results
): Results {
    val chunks = ArrayList<List<Track>>()
    val ids = HashSet<String>()
    val files = HashSet<String>()
    var total: Int? = null
    var size = initialSize
    var received = 0
    for (page in 1..1000) {
        currentCoroutineContext().ensureActive()
        val batch = read(page, size)
        currentCoroutineContext().ensureActive()
        val count = batch.tracks.size
        check(batch.page == page && batch.received == count && batch.cards.isEmpty() &&
            batch.total >= 0 && !batch.loading && batch.error == null && !batch.fromSnapshot) {
            "歌单分页异常，请刷新"
        }
        if (!batch.estimated) {
            check(total == null || total == batch.total) { "歌单已变化，请刷新" }
            total = batch.total
        }
        check(count <= size && received + count <= 100000) { "歌单分页超出范围" }
        for (song in batch.tracks) {
            // publicRow retains the file number only inside a shielded row's display ID.
            val file = if (song.unavailable) song.id.substringAfterLast(':') else song.fileId
            check(song.id.isNotBlank() && ids.add(song.id) && (!safeId(file) || files.add(file))) {
                "曲目分页重复，请刷新"
            }
        }
        if (count > 0) chunks.add(batch.tracks.toList())
        received += count
        if (page == 1 && count > 0) size = count
        check(total == null || received <= total) { "曲目总数不一致，请刷新" }
        val short = count < size
        check(!short || total == null || received == total) { "未读到完整歌单，请刷新" }
        val done = short || received == total
        if (done || partial != null) {
            val result = Results(PlaylistRows(chunks.toList(), size, received),
                total = total ?: if (done) received else received + 1,
                page = page, estimated = total == null,
                emptyPlaylistId = batch.emptyPlaylistId?.takeIf {
                    partial != null && page == 1 && received == 0 && total == 0 && publicPlaylistId(it)
                })
            if (done) return result
            partial?.invoke(result)
        }
    }
    error("歌单页数超过限制")
}

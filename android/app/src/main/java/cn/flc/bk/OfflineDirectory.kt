package cn.flc.bk

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.flc.bk.player.Track
import java.lang.ref.WeakReference
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import uniffi.bk_core.CollectionInfo

/** Minimal Room projection. Use id only to advance the cursor, never as a search term. */
data class OfflineCredit(
    val id: String, val title: String, val artist: String, val album: String, val artists: List<SongArtist>
)

internal data class OfflineHit(
    val link: ShelfLink, val entries: Int, val saved: Long, val matches: Int = 0, val filter: String = "",
    val local: Int? = null
)

internal fun offlineLists(owner: String, lists: List<OfflineList>): List<OfflineHit> = lists.mapNotNull { row ->
    val link = row.saved.link(owner) ?: return@mapNotNull null
    OfflineHit(link, row.entries, row.saved.added)
}

/** Search one account's already published lists only. Keep list-title hits unfiltered when
 * opened. Limit memory to one credit page, even for a six-figure playlist.
 */
internal suspend fun findOffline(
    owner: String, rows: List<OfflineHit>, query: String,
    read: suspend (String, Long, String) -> List<OfflineCredit>
): List<OfflineHit> {
    val text = query.trim()
    val credits = CreditQuery(text)
    return rows.mapNotNull { row ->
        currentCoroutineContext().ensureActive()
        val link = row.link
        if (link.owner != owner || link.key.snapshotKindFor(owner) != link.kind) return@mapNotNull null
        if (text.isEmpty() || link.card.title.contains(text, true) ||
            link.kind.label.contains(text, true) || link.period.contains(text, true)) return@mapNotNull row
        var count = 0
        var received = 0
        var after = ""
        while (received < row.entries) {
            val batch = read(link.key, row.saved, after)
            currentCoroutineContext().ensureActive()
            if (batch.isEmpty() || batch.last().id == after || batch.size > row.entries - received) {
                throw SnapshotChanged()
            }
            count += batch.count { credits.matches(it.title, it.artist, it.album, it.artists) }
            received += batch.size
            after = batch.last().id
        }
        if (count > 0) row.copy(matches = count, filter = text) else null
    }
}

/** The pinned shelf comes from the same complete, account-scoped list used by the
 * favorites tab. It is never treated as a public playlist or added to the eviction pool.
 */
internal data class OfflineFavorite(val entries: Int, val matches: Int, val filter: String, val local: Int?)

/** A fresh account read can contain exactly the same songs. Invalidate the remembered
 * read and picker together, since membership proofs belong to one list instance.
 */
internal class OfflineFavoriteKey(private val rows: List<Track>) {
    override fun equals(other: Any?) = other is OfflineFavoriteKey && other.rows === rows
    override fun hashCode() = System.identityHashCode(rows)
}

internal suspend fun findFavorite(
    tracks: List<Track>, query: String, candidates: LocalCandidates?
): OfflineFavorite? {
    if (tracks.isEmpty()) return null
    val filter = query.trim().takeUnless { "我喜欢".contains(it, true) }.orEmpty()
    val credits = CreditQuery(filter)
    var matches = 0
    var local = 0
    tracks.forEachIndexed { i, song ->
        if (i % 256 == 0) currentCoroutineContext().ensureActive()
        if (!credits.matches(song)) return@forEachIndexed
        matches++
        if (candidates?.contains(song) == true) local++
    }
    if (matches == 0) return null
    return OfflineFavorite(tracks.size, if (filter.isEmpty()) 0 else matches, filter, local.takeIf { candidates != null })
}

/** Count occurrences, not files. A text search and local filter must refer to the
 * same songs. Recheck revisions even for empty pages so a removed shelf cannot look empty.
 */
internal suspend fun Library.withLocalCounts(
    owner: String, rows: List<OfflineHit>, candidates: LocalCandidates?
): List<OfflineHit> {
    if (candidates == null) return rows
    return rows.map { row ->
        val link = row.link
        if (link.owner != owner || link.key.snapshotKindFor(owner) != link.kind) throw SnapshotChanged()
        var local = 0
        var after = ""
        val credits = CreditQuery(row.filter)
        while (true) {
            currentCoroutineContext().ensureActive()
            val batch = offlineCandidates(owner, link.key, row.saved, after)
            local += batch.count { it in candidates && credits.matches(it) }
            if (batch.size < 256) break
            after = batch.last().id
        }
        if (savedAt(link.key) != row.saved || local > row.entries) throw SnapshotChanged()
        row.copy(local = local)
    }
}

internal data class OfflineResult(
    val hits: List<OfflineHit> = emptyList(), val loading: Boolean = false, val problem: String? = null,
    val favorite: OfflineFavorite? = null, val counting: Boolean = false
) {
    fun visible(onlyLocal: Boolean): OfflineResult = when {
        !onlyLocal -> this
        counting -> OfflineResult(loading = true)
        else -> copy(hits = hits.filter { (it.local ?: 0) > 0 }, favorite = favorite?.takeIf { (it.local ?: 0) > 0 })
    }
}

/** Reconstruct the last filtered view synchronously when returning to the library. Visiting
 * an entry only changes row order. A different account, query or revision requires a new read.
 */
internal class OfflineMatches(
    val query: String, rows: List<OfflineHit>, hits: List<OfflineHit>,
    index: LocalCandidates? = null, pinned: List<Track> = emptyList(),
    private val favorite: OfflineFavorite? = null
) {
    private val revisions = rows.toSet()
    private val found = hits.associateBy { it.link.key }
    // The current session owns both collections. Searching once must not keep a
    // replaced index or thousands of removed favorites alive for the whole session.
    private val indexRef = index?.let { WeakReference(it) }
    private val pinnedRef = WeakReference(pinned)
    fun restore(text: String, rows: List<OfflineHit>, candidates: LocalCandidates? = null,
                hearts: List<Track> = emptyList()): OfflineResult? {
        if (text != query || pinnedRef.get() !== hearts || revisions != rows.toSet()) return null
        if (indexRef == null && candidates != null ||
            indexRef != null && (candidates == null || indexRef.get() !== candidates)) return null
        return OfflineResult(rows.mapNotNull { found[it.link.key] }, favorite = favorite)
    }
}

/** A new filter, snapshot revision or account cancels the previous scan. Only the new
 * composition owns the result. Typing here never adds a remote search or search-history row.
 */
@Composable
internal fun rememberOfflineResult(
    model: BrowseModel, lists: List<OfflineList>, filter: String, hearts: List<Track>
): OfflineResult {
    val owner = model.owner
    val candidates = LocalAudioCandidates.current?.takeIf { it.recordings > 0 }
    val rows = remember(owner, lists) { offlineLists(owner, lists) }
    val query = filter.trim()
    // A full library may take many pages to count. Publish titles immediately, and
    // keep them navigable even when the optional candidate query cannot complete.
    val initial = if (query.isNotEmpty()) OfflineResult(loading = true) else OfflineResult(
        rows, favorite = if (hearts.isEmpty()) null else OfflineFavorite(hearts.size, 0, "", null),
        counting = candidates != null
    )
    if (query.isEmpty() && candidates == null) return initial
    val previous = model.offlineMatches
    val favoriteKey = OfflineFavoriteKey(hearts)
    remember(previous, rows, query, candidates, favoriteKey) {
        previous?.restore(query, rows, candidates, hearts)
    }?.let { return it }
    var result by remember(owner, rows, query, candidates, favoriteKey) { mutableStateOf(initial) }
    LaunchedEffect(owner, rows, query, candidates, favoriteKey) {
        if (query.isNotEmpty()) delay(180)
        result = try {
            val next = withContext(Dispatchers.Default) {
                val hits = findOffline(owner, rows, query, Catalog.db::offlineCredits)
                OfflineResult(Catalog.db.withLocalCounts(owner, hits, candidates),
                    favorite = findFavorite(hearts, query, candidates))
            }
            ensureActive()
            model.offlineMatches = OfflineMatches(query, rows, next.hits, candidates, hearts, next.favorite)
            next
        } catch (e: CancellationException) {
            throw e
        } catch (e: SnapshotChanged) {
            OfflineResult(problem = "离线列表已变化，请重新筛选")
        } catch (e: Exception) {
            android.util.Log.w("Library", "offline search: ${e.javaClass.simpleName}")
            if (initial.counting) initial.copy(counting = false, problem = "暂时无法统计本机匹配，仍可浏览列表")
            else OfflineResult(problem = "未能读取本机列表，请稍后重新筛选")
        }
    }
    return result
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OfflineSearch(input: SongListInput, result: OfflineResult, signedIn: Boolean,
                           showSongs: (() -> Unit)? = null) {
    Text("最近访问的 10 个列表和播放中的列表仅保存曲目信息，不缓存在线音频。" +
        (if (signedIn) "“我喜欢”单独保留。" else ""),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val filter by input.filter
    OutlinedTextField(filter, { if (it.length <= 256) input.changeFilter(it) },
        Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp).protectBrowserInput(),
        placeholder = { Text("筛选列表、歌名、歌手、专辑") }, singleLine = true,
        trailingIcon = { if (filter.isNotEmpty()) IconButton({ input.changeFilter("") }) {
            PageIcon(Icons.Default.Clear, "清除离线筛选")
        } }, shape = RoundedCornerShape(18.dp))
    val onlyLocal by input.matchedOnly
    if (onlyLocal || (LocalAudioCandidates.current?.recordings ?: 0) > 0) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(onlyLocal, { input.matchedOnly.value = !onlyLocal },
                label = { Text(if (onlyLocal) "仅看本机匹配 · 显示全部" else "仅看本机匹配") })
            if (showSongs != null) FilledTonalButton(onClick = showSongs) { Text("查看匹配歌曲") }
        }
        Text("本机匹配按曲目统计，播放前会复核文件和权限。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    when {
        result.loading || result.counting -> LinearProgressIndicator(Modifier.fillMaxWidth())
        result.problem != null -> Text(result.problem, color = MaterialTheme.colorScheme.error)
        result.hits.isEmpty() && result.favorite == null ->
            Text(if (onlyLocal) "没有符合条件的本机匹配" else "没有匹配的离线列表")
    }
    Spacer(Modifier.height(8.dp))
}

private val savedDate = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/** A local match is an index hit. It still needs permission and file verification at playback. */
internal fun offlineCounts(entries: Int, matches: Int, local: Int?): String {
    val songs = if (matches > 0) "匹配 $matches / $entries 首" else "$entries 首"
    return when (local) {
        null -> "$songs · 本机匹配待核对"
        0 -> "$songs · 仅列表"
        else -> "$songs · 本机匹配 $local 首"
    }
}

@Composable
internal fun FavoriteOfflineCard(hit: OfflineFavorite, open: () -> Unit) {
    CardRow(CollectionInfo("hearts", "我喜欢", ""),
        "单独保留 · ${offlineCounts(hit.entries, hit.matches, hit.local)}", open)
}

@Composable
internal fun OfflineCard(hit: OfflineHit, open: () -> Unit) {
    val whenSaved = Instant.ofEpochMilli(hit.saved).atZone(ZoneId.systemDefault()).format(savedDate)
    val period = hit.link.period.takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
    val count = offlineCounts(hit.entries, hit.matches, hit.local)
    CardRow(hit.link.card, "${hit.link.kind.label}$period · $count\n保存于 $whenSaved", open)
}

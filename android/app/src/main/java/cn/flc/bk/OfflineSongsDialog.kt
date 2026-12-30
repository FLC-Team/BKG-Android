package cn.flc.bk

import android.text.format.Formatter
import android.util.Log
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import cn.flc.bk.player.queueRecording
import kotlinx.coroutines.*

internal fun OfflineResult.hasMatchedSongs() =
    !loading && !counting && problem == null &&
        ((favorite?.local ?: 0) > 0 || hits.any { (it.local ?: 0) > 0 })

/** The library owns membership and the media service owns file verification. The window
 * only retains the current page. A seek, pause or another song wins over a slow read.
 */
internal class OfflineSongSource(
    val read: suspend (Int) -> OfflineSongs,
    val verify: suspend (OfflineSong) -> Boolean,
    val current: () -> Boolean,
    val play: (Track) -> Boolean,
    val playback: () -> PlaybackState = { Playback.state.value }
)

internal fun PlaybackState.allowsOfflinePick(live: PlaybackState): Boolean =
    playbackTurn == live.playbackTurn && seekRevision == live.seekRevision &&
        queueRevision == live.queueRevision && currentIndex == live.currentIndex &&
        current == live.current && pending === live.pending && failed === live.failed &&
        playWhenReady == live.playWhenReady && interrupted == live.interrupted

/** One page owns its read and its last tap. Disposal, dismissal and paging retire retained
 * accessibility actions synchronously, including an action taken before the next frame.
 */
private class OfflineSongPage(private val source: OfflineSongSource, private val scope: CoroutineScope) {
    private var retired = false
    private var active = false
    private var selection: Job? = null
    var data by mutableStateOf<OfflineSongs?>(null)
        private set
    var reading by mutableStateOf<OfflineSong?>(null)
        private set
    var problem by mutableStateOf<String?>(null)
        private set

    fun close() {
        retired = true
        visible(false)
    }

    fun visible(value: Boolean) {
        active = value
        if (!value) {
            selection?.cancel()
            reading = null
        }
    }

    fun leave(action: () -> Unit) {
        if (retired) return
        close()
        action()
    }

    private fun stale() {
        data = null
        problem = "歌单或本机匹配已变化，请重新读取"
    }

    suspend fun load(page: Int) {
        try {
            val songs = source.read(page)
            currentCoroutineContext().ensureActive()
            if (!retired && source.current()) data = songs else stale()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SnapshotChanged) {
            stale()
        } catch (e: Exception) {
            Log.w("Library", "read offline songs: ${e.javaClass.simpleName}")
            problem = "无法读取匹配歌曲，请检查存储空间后重试"
        }
    }

    fun choose(song: OfflineSong, dismiss: () -> Unit) {
        if (retired || !active || reading === song || data?.rows?.any { it === song } != true) return
        if (!source.current()) return stale()
        val before = source.playback()
        selection?.cancel()
        reading = song
        problem = null
        selection = scope.launch {
            try {
                val valid = source.verify(song)
                ensureActive()
                if (retired || !active || reading !== song) return@launch
                if (!valid || !source.current()) stale()
                else if (!before.allowsOfflinePick(source.playback()) || !source.play(song.track)) {
                    problem = "播放状态已变化，请重新点歌"
                } else leave(dismiss)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SnapshotChanged) {
                stale()
            } catch (e: Exception) {
                Log.w("Library", "verify offline song: ${e.javaClass.simpleName}")
                problem = "暂时无法核对歌曲，请重新点歌"
            } finally {
                if (reading === song && isActive) reading = null
            }
        }
    }
}

/** Re-read the page on recreation. Neither track metadata nor file paths enter the Bundle. */
@Composable
internal fun OfflineSongsDialog(
    source: OfflineSongSource, query: String,
    pageNumber: MutableIntState = rememberSaveable { mutableIntStateOf(1) }, dismiss: () -> Unit
) {
    val edits = LocalBrowserEdits.current
    DisposableEffect(edits) {
        edits?.begin()
        onDispose { edits?.end() }
    }
    var page by pageNumber
    var reload by remember { mutableIntStateOf(0) }
    val number = page
    val scope = rememberCoroutineScope()
    val state = remember(source, number, reload) { OfflineSongPage(source, scope) }
    LifecycleStartEffect(state) {
        state.visible(true)
        onStopOrDispose { state.visible(false) }
    }
    DisposableEffect(state) { onDispose(state::close) }
    LaunchedEffect(state) { state.load(number) }
    fun close() = state.leave(dismiss)
    // Keep a single Android window and its focus throughout paging and retry.
    DiscussionSheet(::close) {
        val density = LocalDensity.current
        var width by remember { mutableIntStateOf(0) }
        val roomy = width >= with(density) { (360.dp * fontScale.coerceAtLeast(1f)).roundToPx() }
        key(state) {
            Column(Modifier.onSizeChanged { width = it.width }.semantics { paneTitle = "本机匹配歌曲" }) {
                val songs = state.data
                Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 4.dp, top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("本机匹配歌曲", Modifier.weight(1f), fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (songs != null) Text("${songs.total} 首", color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    IconButton(::close) { PageIcon(Icons.Default.Close, "关闭匹配歌曲") }
                }
                HorizontalDivider()
                if (songs == null) {
                    val issue = state.problem
                    if (issue == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
                        item {
                            OfflineSongIssue(issue)
                            TextButton({ state.leave { page = 1; reload++ } }) { Text("重新读取") }
                        }
                    }
                } else {
                    val pages = ((songs.total - 1).coerceAtLeast(0) / OFFLINE_SONGS_PAGE_SIZE) + 1
                    state.problem?.let { OfflineSongIssue(it, Modifier.padding(horizontal = 16.dp)) }
                    LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(16.dp, 8.dp)) {
                        item {
                            if (query.isNotBlank()) Text("筛选 · $query", fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text("相同录音只列一次。点播仅用本机文件，下一首按原队列播放。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 8.dp))
                            if (songs.rows.isEmpty()) Text("没有符合条件的本机匹配")
                        }
                        itemsIndexed(songs.rows, key = { _, row -> row.track.queueRecording }) { i, row ->
                            OfflineSongRow(row, (songs.page - 1) * OFFLINE_SONGS_PAGE_SIZE + i + 1,
                                roomy, checking = state.reading === row) { state.choose(row, dismiss) }
                        }
                    }
                    if (pages > 1) {
                        HorizontalDivider()
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center) {
                            IconButton({ state.leave { page = songs.page - 1 } }, enabled = songs.page > 1) {
                                PageIcon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "匹配歌曲上一页")
                            }
                            Text("${songs.page} / $pages", Modifier.padding(horizontal = 12.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                                style = MaterialTheme.typography.labelLarge)
                            IconButton({ state.leave { page = songs.page + 1 } }, enabled = songs.hasNext) {
                                PageIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "匹配歌曲下一页")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OfflineSongIssue(message: String, modifier: Modifier = Modifier) {
    Text(message, modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

/** Deliberately omit remote artwork when inspecting matches. Never display a file path. */
@Composable
private fun OfflineSongRow(song: OfflineSong, number: Int, roomy: Boolean, checking: Boolean, pick: () -> Unit) {
    val track = song.track
    val palette = MaterialTheme.colorScheme
    val context = LocalContext.current
    val size = remember(context, song.fileBytes) { song.fileBytes?.let { Formatter.formatShortFileSize(context, it) } }
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp)
        .clickable(role = Role.Button, onClickLabel = "本机播放第 $number 首 ${track.title}", onClick = pick)
        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Surface(shape = CircleShape, color = palette.primaryContainer, contentColor = palette.onPrimaryContainer) {
            Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                if (checking) CircularProgressIndicator(Modifier.size(PageGlyph), strokeWidth = 2.dp)
                else PageIcon(ActionIcons.play, null)
            }
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            SongTitle(track.title, palette.onSurface)
            val credits = listOfNotNull(track.artist.ifBlank { "未知歌手" }, size?.takeUnless { roomy },
                track.album.takeIf(String::isNotBlank))
            Text(credits.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                color = palette.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("来自 " + song.sources.joinToString("、"), style = MaterialTheme.typography.labelMedium,
                color = palette.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (roomy) Column(Modifier.padding(start = 8.dp), horizontalAlignment = Alignment.End) {
            if (track.durationMs > 0) SongDuration(track.durationMs)
            if (size != null) Text(size, Modifier.padding(horizontal = 10.dp), maxLines = 1,
                style = MaterialTheme.typography.labelMedium, color = palette.onSurfaceVariant)
        }
    }
}

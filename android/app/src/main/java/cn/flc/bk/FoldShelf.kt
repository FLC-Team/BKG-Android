package cn.flc.bk

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.player.Track

/** A second physical panel keeps the current account's recent plays within reach.
 * Queue and detail take priority. No network discovery or second player runs here.
 */
@Composable
internal fun FoldShelf(model: BrowseModel, position: LazyListState, current: Track?, queue: () -> Unit, library: () -> Unit) {
    // Do not clamp a restored list position to the headers before Room emits the first page.
    val rows by model.recent.collectAsStateWithLifecycle()
    if (rows.loading) return
    val recent = rows.value.orEmpty()
    val c = MaterialTheme.colorScheme
    RevealColumn(
        Modifier.fillMaxSize().semantics { paneTitle = "最近播放" },
        state = if (rows.value == null) rememberLazyListState() else position, contentPadding = PaddingValues(18.dp, 12.dp)
    ) {
        if (current != null) item {
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp).scrollReveal().clip(MaterialTheme.shapes.large)
                .clickable(onClickLabel = "打开播放队列", onClick = queue).padding(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Cover(current, Modifier.size(62.dp))
                Column(Modifier.weight(1f).padding(start = 14.dp)) {
                    Text(current.title, style = MaterialTheme.typography.titleMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("查看播放队列", color = c.primary, style = MaterialTheme.typography.bodyMedium)
                }
            }
            HorizontalDivider(color = c.onSurface.copy(alpha = .1f))
        }
        item { Section("RECENT", "最近播放") }
        rows.issue?.let { issue -> item { LibraryReadNotice(issue) } }
        if (recent.isEmpty() && rows.issue == null) item {
            Spacer(Modifier.height(12.dp))
            Text("听过的歌曲会显示在这里。", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
            FilledTonalButton(library) { Text("打开音乐库") }
        }
        items(recent, key = { it.id }) { song ->
            Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
                .clickable(onClickLabel = "播放") { model.play(song) }.padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Cover(song, Modifier.size(46.dp))
                Column(Modifier.padding(start = 12.dp)) {
                    Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Subtitle(song.artist.ifBlank { song.album.ifBlank { "未知歌手" } })
                }
            }
        }
    }
}

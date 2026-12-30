package cn.flc.bk

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Keep the controls inside the existing detail header so track anchors remain stable.
 * Do not request any recommendation artwork while the row is collapsed.
 */
@Composable
internal fun SimilarPlaylists(page: CatalogPage, model: BrowseModel) {
    val rows = page.similar.orEmpty()
    val colors = MaterialTheme.colorScheme
    if (rows.isNotEmpty()) {
        val expanded = page.showSimilar
        Row(Modifier.fillMaxWidth().scrollReveal().clip(RoundedCornerShape(15.dp)).background(colors.primary.copy(.065f))
            .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
            .clickable(role = Role.Button) { page.showSimilar = !expanded }
            .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("相似歌单", Modifier.weight(1f), fontWeight = FontWeight.Medium, fontSize = 15.sp)
            Text(rows.size.toString(), color = colors.primary)
            PageIcon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null,
                Modifier.padding(start = 6.dp), tint = colors.primary)
        }
        if (expanded) {
            val scroll = rememberLazyListState(page.similarIndex, page.similarOffset)
            val viewport = rememberRevealViewport(scroll)
            DisposableEffect(page, scroll) {
                onDispose {
                    page.similarIndex = scroll.firstVisibleItemIndex
                    page.similarOffset = scroll.firstVisibleItemScrollOffset
                }
            }
            LazyRow(state = scroll, horizontalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(top = 12.dp)) {
                items(rows, key = { it.id }) { card ->
                    Column(Modifier.width(128.dp).scrollReveal(viewport).clip(RoundedCornerShape(15.dp)).coverClick {
                        if (model.catalogPage === page) model.open(Sheet(Kind.PLAYLIST, card), linked = true)
                    }) {
                        PageCover(card, Modifier.size(128.dp), themed = false)
                        Text(card.title, Modifier.padding(4.dp, 7.dp).pageTitle(card), maxLines = 2, overflow = TextOverflow.Ellipsis,
                            fontSize = 14.sp, lineHeight = 21.sp)
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
    }
    if (page.findingSimilar) LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 8.dp)
        .semantics { contentDescription = "加载相似歌单" })
    else if (page.relatedError && model.detail.error == null) {
        TextButton({ if (model.catalogPage === page) model.loadSimilar() }) { Text("相似歌单加载失败，重试") }
    }
}

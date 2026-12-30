package cn.flc.bk.player

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.flc.bk.SongArtist
import cn.flc.bk.catalogueRequest
import cn.flc.bk.creditedArtists
import cn.flc.bk.performers
import cn.flc.bk.publicMediaLabel
import cn.flc.bk.rememberTabKeys
import cn.flc.bk.tabInput

/** Only catalogue recordings have public links. Validate a legacy field before splitting
 * it so a query parameter or part of a path cannot become a plausible name on its own.
 */
internal fun Track.playerArtists(): List<SongArtist> {
    if (catalogueRequest() == null) return emptyList()
    val credits = creditedArtists(artists).ifEmpty {
        if (artist.publicMediaLabel() == null) return emptyList()
        performers()
    }
    return credits.filter { it.name.publicMediaLabel() != null && (it.id.isNotEmpty() || it.name.length <= 256) }
}

/** One focusable link per credit, including names without an ID. Keyboard activation uses
 * matched press/release pairs so Space never reaches the player's play/pause shortcut.
 * The caller owns the track/occurrence guard and any navigation out of the player.
 */
@Composable
internal fun PlayerArtistLinks(
    artists: List<SongArtist>, onArtist: (SongArtist) -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, centered: Boolean = false,
    color: Color = MaterialTheme.colorScheme.primary, style: TextStyle = MaterialTheme.typography.bodyMedium,
    album: String? = null
) {
    if (artists.isEmpty()) return
    val window = LocalWindowInfo.current
    val names = remember(artists) { artists.groupingBy { it.name }.eachCount() }
    val requesters = remember(artists, enabled) { List(artists.size) { FocusRequester() } }
    val inputs = rememberTabKeys(requesters, null)
    val shape = RoundedCornerShape(6.dp)
    var focused by remember(requesters) { mutableIntStateOf(-1) }
    fun open(index: Int) {
        if (enabled && window.isWindowFocused) onArtist(artists[index])
    }
    key(artists) {
        Row(modifier.horizontalScroll(rememberScrollState(), enabled = enabled).focusGroup(),
            horizontalArrangement = if (centered) Arrangement.Center else Arrangement.Start,
            verticalAlignment = Alignment.CenterVertically) {
            artists.forEachIndexed { index, singer ->
                val sameName = names.getValue(singer.name) > 1
                val label = if (sameName) "${singer.name}，ID ${singer.id}" else singer.name
                val keys = inputs[index]
                val outline = if (focused == index) Modifier.border(1.dp, color, shape) else Modifier
                Box(Modifier.widthIn(max = 320.dp).sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .focusRequester(requesters[index]).onFocusChanged {
                        if (it.isFocused) focused = index
                        else {
                            keys.reset()
                            if (focused == index) focused = -1
                        }
                    }.tabInput(keys, index, requesters, ::open)
                    .clip(shape).then(outline)
                    .semantics { contentDescription = "查看歌手 $label" }
                    .clickable(enabled = enabled, role = Role.Button) { open(index) }
                    .padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
                    Text(if (index == artists.lastIndex) label else "$label、",
                        Modifier.clearAndSetSemantics {}, color = color, style = style,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (!album.isNullOrBlank()) {
                Text(" · $album", Modifier.widthIn(max = 320.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

package cn.flc.bk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** A version at the end of a long name must not disappear with the ellipsis. Split complete
 * trailing groups only, leaving the title used for search, identity and playback untouched.
 */
internal fun titleParts(value: String): Pair<String, String>? {
    val title = value.trimEnd()
    var split = title.length
    while (split > 0) {
        val close = title[split - 1]
        val open = when (close) {
            ')' -> '('
            '）' -> '（'
            ']' -> '['
            '】' -> '【'
            else -> break
        }
        var depth = 1
        var cursor = split - 1
        while (cursor > 0 && depth > 0) {
            when (title[--cursor]) {
                close -> depth++
                open -> depth--
            }
        }
        if (depth != 0 || cursor == 0 || title.substring(cursor + 1, split - 1).isBlank()) break
        split = cursor
        while (split > 0 && title[split - 1].isWhitespace()) split--
    }
    if (split <= 0 || split == title.length) return null
    return title.substring(0, split) to title.substring(split).trimStart()
}

/** Let a complete version suffix move to its own line when the title consumes the row. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SongTitle(value: String, color: Color) {
    val title = remember(value) { titleParts(value) }
    val style = MaterialTheme.typography.bodyLarge
    if (title == null) {
        Text(value, style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    } else {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title.first, style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(title.second, style = style, color = color, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

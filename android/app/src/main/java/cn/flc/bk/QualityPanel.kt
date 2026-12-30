package cn.flc.bk

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import cn.flc.bk.player.Track
import cn.flc.bk.player.qualityOptions
import uniffi.bk_core.QualityState

/** Both player surfaces and the song dialog use the current login's browser. */
internal val LocalQualityDetails = staticCompositionLocalOf<QualityDetails?> { null }

/** Attach after composition. A collapsed menu, local file or private cloud row attaches nothing. */
@Composable
internal fun rememberQualityInfo(track: Track, expanded: Boolean): QualityHandle? {
    if (!expanded) return null
    val details = LocalQualityDetails.current ?: return null
    val request = remember(track) { track.catalogueRequest() } ?: return null
    var handle by remember(details, request) { mutableStateOf<QualityHandle?>(null) }
    DisposableEffect(details, request) {
        val attached = details.observe(request)
        handle = attached
        onDispose { attached?.close() }
    }
    return handle
}

@Composable
private fun QualityLine.color(): Color = when (state) {
    QualityState.OFFERED -> MaterialTheme.colorScheme.primary
    QualityState.RESTRICTED -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

/** Small secondary line for an existing menu item. It never controls the preference radio button. */
@Composable
internal fun QualityHint(info: QualityHandle?, key: String) {
    val line = (info?.result as? QualityResult.Ready)?.rows?.get(key) ?: return
    Text(line.short, style = MaterialTheme.typography.bodySmall, color = line.color())
}

/** Reuse the surrounding menu/dialog scroll area so short windows and large text can wrap. */
@Composable
internal fun QualityNotice(info: QualityHandle?, modifier: Modifier = Modifier) {
    val status = info?.result ?: return
    Column(modifier.widthIn(max = 248.dp)) {
        when (status) {
            QualityResult.Loading -> Text("正在查询音质信息…", style = MaterialTheme.typography.bodySmall)
            QualityResult.Failed -> TextButton(onClick = info::retry) { Text("音质信息加载失败，重试") }
            is QualityResult.Ready -> Text(
                "曲库信息仅供参考，能否完整播放以播放时的授权为准。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** The song information dialog stays offline-capable. Opening its quality section only
 * fetches catalogue metadata and cannot launch playback or change a preference.
 */
@Composable
internal fun QualityPanel(track: Track) {
    val request = remember(track) { track.catalogueRequest() } ?: return
    if (LocalQualityDetails.current == null) return
    var expanded by rememberSaveable(request.id) { mutableStateOf(false) }
    val info = rememberQualityInfo(request, expanded)
    TextButton(onClick = { expanded = !expanded }, modifier = Modifier.semantics {
        stateDescription = if (expanded) "已展开" else "已收起"
    }) {
        Text("音质与限制")
        Spacer(Modifier.width(6.dp))
        PageIcon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null)
    }
    if (!expanded) return
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
            val lines = (info?.result as? QualityResult.Ready)?.rows
            if (lines != null) {
                for ((key, label) in qualityOptions) {
                    val line = lines.getValue(key)
                    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).semantics(mergeDescendants = true) { },
                        horizontalAlignment = Alignment.Start) {
                        Text(label, style = MaterialTheme.typography.labelLarge)
                        Text(line.full, style = MaterialTheme.typography.bodySmall, color = line.color())
                    }
                }
                HorizontalDivider()
            }
            QualityNotice(info, Modifier.padding(top = 8.dp))
        }
    }
}

package cn.flc.bk

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.flc.bk.player.LocalPlayerMotion

/** Mirror the cover, title and credit lines of the arriving rows. Announce one loading state
 * rather than three phantom records. A short entrance is enough even on a slow connection.
 */
@Composable
internal fun LoadingRows(label: String, comments: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val duration = LocalDesktopStyle.current.transitionMs ?: 230
    val animate = duration > 0 && LocalWindowMotion.current && LocalPlayerMotion.current &&
        LocalWindowInfo.current.isWindowFocused
    val opacity = remember { Animatable(if (animate) .4f else 1f) }
    LaunchedEffect(animate, duration) {
        if (animate) opacity.animateTo(1f, tween(duration)) else opacity.snapTo(1f)
    }
    val fill = colors.onSurface.copy(.09f)
    Column(Modifier.fillMaxWidth().semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
    }.graphicsLayer { alpha = if (animate) opacity.value else 1f }) {
        repeat(3) { row ->
            Row(Modifier.fillMaxWidth().padding(vertical = if (comments) 15.dp else 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = if (comments) Alignment.Top else Alignment.CenterVertically) {
                Spacer(Modifier.size(if (comments) 36.dp else 52.dp)
                    .background(colors.primary.copy(.12f), if (comments) CircleShape else RoundedCornerShape(8.dp)))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Spacer(Modifier.fillMaxWidth(if (comments) .29f else .76f - row * .09f)
                        .height(12.dp).background(fill, CircleShape))
                    if (comments) Spacer(Modifier.fillMaxWidth(.97f).height(9.dp).background(fill, CircleShape))
                    Spacer(Modifier.fillMaxWidth(if (comments) .78f - row * .12f else .42f + row * .06f)
                        .height(9.dp).background(fill, CircleShape))
                }
            }
        }
    }
}

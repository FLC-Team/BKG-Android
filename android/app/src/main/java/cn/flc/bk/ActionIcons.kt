package cn.flc.bk

import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

// Only the artwork shrinks. Buttons, navigation and player retain their touch targets.
internal val PageGlyph = 18.dp
internal val PageHeroGlyph = 24.dp

@Composable
internal fun PageIcon(
    vector: ImageVector, description: String?, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current
) {
    Icon(vector, description, modifier.size(PageGlyph), tint)
}

@Composable
internal fun PageIcon(
    painter: Painter, description: String?, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current
) {
    Icon(painter, description, modifier.size(PageGlyph), tint)
}

/** Let long labels wrap without scaling the link arrow with the user's text size. */
@Composable
internal fun RowScope.PageLinkLabel(label: String) {
    Text(label, Modifier.weight(1f, fill = false))
    PageIcon(ActionIcons.open, null, Modifier.padding(start = 4.dp))
}

/** All assets share a 24-unit viewport. PageIcon scales them to the same display size. */
internal object ActionIcons {
    private val ink = SolidColor(Color.Black)

    // Match the other settings glyphs and keep the bullets on the leading edge.
    val list = ImageVector.Builder("List", 24.dp, 24.dp, 24f, 24f, autoMirror = true).apply {
        path(stroke = ink, strokeLineWidth = 2.2f, strokeLineCap = StrokeCap.Round) {
            for (y in floatArrayOf(4.5f, 12f, 19.5f)) {
                moveTo(3.5f, y)
                horizontalLineTo(4f)
                moveTo(8.5f, y)
                horizontalLineTo(20.5f)
            }
        }
    }.build()

    // A filled triangle needs less ink than the outlined transport control.
    val play = ImageVector.Builder("Play", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = ink) {
            moveTo(6f, 4.8f)
            curveTo(6f, 3.5f, 7.3f, 2.9f, 8.4f, 3.6f)
            lineTo(20f, 10.8f)
            curveTo(21f, 11.4f, 21f, 12.6f, 20f, 13.2f)
            lineTo(8.4f, 20.4f)
            curveTo(7.3f, 21.1f, 6f, 20.5f, 6f, 19.2f)
            close()
        }
    }.build()

    val open = ImageVector.Builder("Open", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = ink, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
            moveTo(5f, 19f)
            lineTo(19f, 5f)
            moveTo(6f, 5f)
            horizontalLineTo(19f)
            verticalLineTo(18f)
        }
    }.build()

    val offline = ImageVector.Builder("Offline", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = ink, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
            moveTo(12f, 3.5f)
            verticalLineTo(15f)
            moveTo(7f, 10f)
            lineTo(12f, 15f)
            lineTo(17f, 10f)
            moveTo(3f, 15.5f)
            verticalLineTo(18f)
            curveTo(3f, 19.5f, 4f, 20.5f, 5.5f, 20.5f)
            horizontalLineTo(18.5f)
            curveTo(20f, 20.5f, 21f, 19.5f, 21f, 18f)
            verticalLineTo(15.5f)
        }
    }.build()

    val ranking = ImageVector.Builder("Ranking", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = ink, strokeLineWidth = 3.5f, strokeLineCap = StrokeCap.Round) {
            moveTo(5f, 11f)
            verticalLineTo(19f)
            moveTo(12f, 5f)
            verticalLineTo(19f)
            moveTo(19f, 14f)
            verticalLineTo(19f)
        }
    }.build()

    val history = ImageVector.Builder("History", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = ink, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
            moveTo(3f, 12f)
            arcToRelative(9f, 9f, 0f, true, true, 2.6f, 6.3f)
            moveTo(3f, 7f)
            verticalLineTo(12f)
            horizontalLineTo(8f)
            moveTo(12f, 7.5f)
            verticalLineTo(12f)
            lineTo(15f, 14f)
        }
    }.build()
}

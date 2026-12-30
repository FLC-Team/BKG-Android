package cn.flc.bk

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** Settings outlines share a 24-unit grid. Tint and touch targets belong to the row. */
internal object SettingsIcons {
    private fun outline(name: String, mirror: Boolean = false, draw: PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = mirror).apply {
            path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.55f,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) { draw() }
        }.build()

    private fun PathBuilder.circle(x: Float, y: Float, r: Float) {
        moveTo(x - r, y)
        arcToRelative(r, r, 0f, false, true, 2 * r, 0f)
        arcToRelative(r, r, 0f, false, true, -2 * r, 0f)
        close()
    }

    val play = outline("Playback") {
        circle(12f, 12f, 9.5f)
        moveTo(9.5f, 7.5f)
        lineTo(16.5f, 12f)
        lineTo(9.5f, 16.5f)
        close()
    }

    val lyrics = outline("Lyrics", mirror = true) {
        moveTo(3.5f, 2.75f)
        horizontalLineTo(20.5f)
        verticalLineTo(21.25f)
        horizontalLineTo(3.5f)
        close()
        for (y in floatArrayOf(7.5f, 12f, 16.5f)) {
            moveTo(7.5f, y)
            horizontalLineTo(if (y == 12f) 16.5f else 13.5f)
        }
    }

    val appearance = outline("Appearance") {
        moveTo(3f, 3f)
        horizontalLineTo(21f)
        verticalLineTo(21f)
        horizontalLineTo(3f)
        close()
        moveTo(12f, 6.5f)
        lineTo(13.7f, 9.9f)
        lineTo(17.5f, 10.5f)
        lineTo(14.75f, 13.2f)
        lineTo(15.4f, 17f)
        lineTo(12f, 15.2f)
        lineTo(8.6f, 17f)
        lineTo(9.25f, 13.2f)
        lineTo(6.5f, 10.5f)
        lineTo(10.3f, 9.9f)
        close()
    }

    val startup = outline("Startup") {
        moveTo(20.7f, 8.5f)
        arcToRelative(9.35f, 9.35f, 0f, true, false, .5f, 5.5f)
        moveTo(20.7f, 3.5f)
        verticalLineTo(8.5f)
        horizontalLineTo(15.7f)
        moveTo(12f, 7f)
        verticalLineTo(12f)
        lineTo(15.5f, 14.5f)
    }

    val desktop = outline("Desktop") {
        moveTo(2.5f, 3.5f)
        horizontalLineTo(21.5f)
        verticalLineTo(17.5f)
        horizontalLineTo(2.5f)
        close()
        moveTo(12f, 17.5f)
        verticalLineTo(21f)
        moveTo(7.5f, 21f)
        horizontalLineTo(16.5f)
        circle(10f, 12.5f, 2f)
        moveTo(12f, 12.5f)
        verticalLineTo(7f)
        lineTo(15.5f, 8f)
    }

    val privacy = outline("Privacy") {
        moveTo(12f, 2f)
        lineTo(20.5f, 6f)
        verticalLineTo(17.5f)
        lineTo(12f, 22f)
        lineTo(3.5f, 17.5f)
        verticalLineTo(6f)
        close()
        circle(12f, 9.5f, 2.6f)
        moveTo(12f, 12.1f)
        verticalLineTo(17f)
        moveTo(12f, 14.5f)
        horizontalLineTo(14.5f)
    }

    val backup = outline("Backup") {
        moveTo(5f, 17.5f)
        curveTo(.6f, 15.8f, 1.2f, 9.5f, 5.7f, 8.5f)
        curveTo(7.4f, 1.2f, 17.5f, 1.9f, 18.5f, 9.2f)
        curveTo(23.2f, 10.6f, 23.1f, 16f, 19f, 17.5f)
        moveTo(9f, 20.5f)
        verticalLineTo(10.5f)
        moveTo(6.5f, 13f)
        lineTo(9f, 10.5f)
        lineTo(11.5f, 13f)
        moveTo(15f, 10.5f)
        verticalLineTo(20.5f)
        moveTo(12.5f, 18f)
        lineTo(15f, 20.5f)
        lineTo(17.5f, 18f)
    }

    val about = outline("About") {
        circle(12f, 12f, 9.5f)
        moveTo(12f, 7f)
        verticalLineTo(7.5f)
        moveTo(10.5f, 11f)
        horizontalLineTo(12f)
        verticalLineTo(17f)
        horizontalLineTo(13.5f)
    }

    val next = outline("Next", mirror = true) {
        moveTo(9f, 6f)
        lineTo(14.5f, 12f)
        lineTo(9f, 18f)
    }

    val back = outline("Back", mirror = true) {
        moveTo(16f, 3.5f)
        lineTo(8f, 12f)
        lineTo(16f, 20.5f)
    }
}

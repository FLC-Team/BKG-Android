package cn.flc.bk

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** Menu artwork shares the settings grid. Only direction-sensitive list symbols mirror in RTL. */
internal object MenuIcons {
    private fun outline(name: String, mirror: Boolean = false, draw: PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = mirror).apply {
            path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.7f,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) { draw() }
        }.build()

    private fun PathBuilder.circle(x: Float, y: Float, r: Float) {
        moveTo(x - r, y)
        arcToRelative(r, r, 0f, false, true, 2 * r, 0f)
        arcToRelative(r, r, 0f, false, true, -2 * r, 0f)
        close()
    }

    private fun PathBuilder.frame(left: Float, top: Float, right: Float, bottom: Float, r: Float) {
        moveTo(left + r, top)
        horizontalLineTo(right - r)
        arcToRelative(r, r, 0f, false, true, r, r)
        verticalLineTo(bottom - r)
        arcToRelative(r, r, 0f, false, true, -r, r)
        horizontalLineTo(left + r)
        arcToRelative(r, r, 0f, false, true, -r, -r)
        verticalLineTo(top + r)
        arcToRelative(r, r, 0f, false, true, r, -r)
        close()
    }

    val tune = outline("Tune") {
        for ((x, y) in listOf(4.5f to 9f, 12f to 15.5f, 19.5f to 7f)) {
            moveTo(x, 3f)
            verticalLineTo(y - 2f)
            circle(x, y, 2f)
            moveTo(x, y + 2f)
            verticalLineTo(21f)
        }
    }

    val timing = outline("Timing") {
        circle(12f, 13.5f, 8.1f)
        moveTo(8.8f, 2.3f)
        horizontalLineTo(15.2f)
        moveTo(18f, 7.8f)
        lineTo(20.1f, 5.7f)
        moveTo(12f, 9f)
        verticalLineTo(13.5f)
        lineTo(15.1f, 15.6f)
    }

    val edit = outline("Edit") {
        moveTo(2.9f, 21.1f)
        lineTo(4f, 15.7f)
        lineTo(16.1f, 3.6f)
        arcToRelative(3.05f, 3.05f, 0f, false, true, 4.3f, 4.3f)
        lineTo(8.3f, 20f)
        close()
        moveTo(13.7f, 6f)
        lineTo(18f, 10.3f)
    }

    val addPlaylist = outline("AddPlaylist") {
        moveTo(5.8f, 5.1f)
        lineTo(7.8f, 3.3f)
        curveTo(8.5f, 2.7f, 9.3f, 2.6f, 10.3f, 2.8f)
        lineTo(18.3f, 4.7f)
        frame(3.5f, 7.5f, 20.5f, 21.2f, 3f)
        moveTo(8.5f, 14.3f)
        horizontalLineTo(15.5f)
        moveTo(12f, 10.8f)
        verticalLineTo(17.8f)
    }

    val next = outline("PlayNext") {
        moveTo(3.6f, 4f)
        lineTo(15.8f, 12f)
        lineTo(3.6f, 20f)
        close()
        moveTo(20f, 3.5f)
        verticalLineTo(20.5f)
    }

    val remove = outline("Remove") {
        circle(12f, 12f, 9.4f)
        moveTo(7.6f, 12f)
        horizontalLineTo(16.4f)
    }

    val multi = outline("MultiSelect") {
        frame(3f, 3f, 21f, 21f, 4f)
        moveTo(7.5f, 12f)
        lineTo(10.7f, 15.2f)
        lineTo(16.9f, 9f)
    }

    val disc = outline("Disc") {
        circle(12f, 12f, 9.4f)
        circle(12f, 12f, 2.7f)
        moveTo(6f, 12f)
        arcToRelative(6f, 6f, 0f, false, true, 6f, -6f)
    }

    val music = outline("Music") {
        circle(5.8f, 18.3f, 2.9f)
        circle(17.5f, 15.7f, 2.9f)
        moveTo(8.7f, 18.3f)
        verticalLineTo(5.5f)
        lineTo(20.4f, 2.8f)
        verticalLineTo(15.7f)
        moveTo(8.7f, 9.5f)
        lineTo(20.4f, 6.8f)
    }

    val comment = outline("Comment", mirror = true) {
        moveTo(6f, 17.5f)
        curveTo(4f, 17.5f, 2.7f, 16f, 2.7f, 14f)
        verticalLineTo(7f)
        arcToRelative(3.5f, 3.5f, 0f, false, true, 3.5f, -3.5f)
        horizontalLineTo(17.8f)
        arcToRelative(3.5f, 3.5f, 0f, false, true, 3.5f, 3.5f)
        verticalLineTo(14f)
        arcToRelative(3.5f, 3.5f, 0f, false, true, -3.5f, 3.5f)
        horizontalLineTo(11f)
        lineTo(6f, 21f)
        close()
        for (x in floatArrayOf(7.5f, 12f, 16.5f)) {
            moveTo(x, 10.3f)
            verticalLineTo(10.7f)
        }
    }

    val share = outline("Share") {
        moveTo(10f, 4.5f)
        horizontalLineTo(6.4f)
        arcToRelative(3.4f, 3.4f, 0f, false, false, -3.4f, 3.4f)
        verticalLineTo(17.6f)
        arcToRelative(3.4f, 3.4f, 0f, false, false, 3.4f, 3.4f)
        horizontalLineTo(16.1f)
        arcToRelative(3.4f, 3.4f, 0f, false, false, 3.4f, -3.4f)
        verticalLineTo(14f)
        moveTo(10.5f, 14f)
        curveTo(10.5f, 8f, 14f, 6.5f, 21f, 6.5f)
        moveTo(17.3f, 2.8f)
        lineTo(21f, 6.5f)
        lineTo(17.3f, 10.2f)
    }

    val copy = outline("Copy") {
        frame(7.8f, 7.8f, 21f, 21f, 2.7f)
        moveTo(4.6f, 16f)
        curveTo(3.6f, 15.6f, 3f, 14.8f, 3f, 13.5f)
        verticalLineTo(5.7f)
        arcToRelative(2.7f, 2.7f, 0f, false, true, 2.7f, -2.7f)
        horizontalLineTo(13.5f)
        curveTo(14.8f, 3f, 15.6f, 3.6f, 16f, 4.6f)
    }

    val translate = outline("Translate") {
        moveTo(2.6f, 6f)
        horizontalLineTo(14.6f)
        moveTo(8.6f, 3f)
        verticalLineTo(6f)
        moveTo(12f, 6f)
        curveTo(11.4f, 10.7f, 8.6f, 14.7f, 3f, 17.5f)
        moveTo(5.3f, 9.2f)
        curveTo(6.4f, 11.8f, 8f, 13.5f, 10.5f, 15f)
        moveTo(12f, 21f)
        lineTo(16.7f, 10f)
        lineTo(21.4f, 21f)
        moveTo(13.6f, 17.2f)
        horizontalLineTo(19.8f)
    }

    val scan = outline("Scan") {
        for (x in floatArrayOf(3f, 21f)) {
            val dx = if (x < 12f) 1f else -1f
            for (y in floatArrayOf(3f, 21f)) {
                val dy = if (y < 12f) 1f else -1f
                moveTo(x + 5f * dx, y)
                horizontalLineTo(x + 2.5f * dx)
                arcToRelative(2.5f, 2.5f, 0f, false, dx != dy, -2.5f * dx, 2.5f * dy)
                verticalLineTo(y + 5f * dy)
            }
        }
        moveTo(3f, 12f)
        horizontalLineTo(21f)
    }

    val message = outline("Message") {
        frame(2.6f, 4.2f, 21.4f, 19.8f, 3.2f)
        moveTo(3.2f, 6.4f)
        lineTo(10.8f, 12.6f)
        curveTo(11.5f, 13.2f, 12.5f, 13.2f, 13.2f, 12.6f)
        lineTo(20.8f, 6.4f)
    }

    val artist = outline("Artist") {
        circle(12f, 7.2f, 4.3f)
        moveTo(3.5f, 21f)
        verticalLineTo(20f)
        arcToRelative(8.5f, 5.5f, 0f, false, true, 17f, 0f)
        verticalLineTo(21f)
        close()
    }

    private fun sort(ascending: Boolean) = outline(if (ascending) "SortUp" else "SortDown", mirror = true) {
        val tip = if (ascending) 3.3f else 20.7f
        val wing = if (ascending) 7f else 17f
        moveTo(6.3f, 24f - tip)
        verticalLineTo(tip)
        moveTo(2.7f, wing)
        lineTo(6.3f, tip)
        lineTo(9.9f, wing)
        for (i in 0..2) {
            moveTo(12f, 5f + 7f * i)
            horizontalLineTo(15f + 3f * (if (ascending) i else 2 - i))
        }
    }

    val sortUp = sort(true)
    val sortDown = sort(false)

    val favorite = outline("Favorite") {
        moveTo(12f, 20.8f)
        curveTo(10f, 19.1f, 2.6f, 14.4f, 2.6f, 8.7f)
        curveTo(2.6f, 3.2f, 8.8f, 1.5f, 12f, 6.2f)
        curveTo(15.2f, 1.5f, 21.4f, 3.2f, 21.4f, 8.7f)
        curveTo(21.4f, 14.4f, 14f, 19.1f, 12f, 20.8f)
        close()
    }

    val search = outline("Search") {
        circle(10.4f, 10.4f, 7.5f)
        moveTo(15.7f, 15.7f)
        lineTo(21f, 21f)
    }

    val folder = outline("Folder") {
        moveTo(2.6f, 7f)
        arcToRelative(3f, 3f, 0f, false, true, 3f, -3f)
        horizontalLineTo(9f)
        lineTo(12f, 7f)
        horizontalLineTo(18.4f)
        arcToRelative(3f, 3f, 0f, false, true, 3f, 3f)
        verticalLineTo(17f)
        arcToRelative(3f, 3f, 0f, false, true, -3f, 3f)
        horizontalLineTo(5.6f)
        arcToRelative(3f, 3f, 0f, false, true, -3f, -3f)
        close()
        moveTo(2.6f, 10.8f)
        horizontalLineTo(21.4f)
    }
}

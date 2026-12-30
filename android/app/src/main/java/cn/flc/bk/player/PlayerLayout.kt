package cn.flc.bk.player

import androidx.compose.ui.unit.dp
import cn.flc.bk.PageGlyph
import cn.flc.bk.PageHeroGlyph

/** The capsule, full player and queue share a glyph grid independently of hit targets. */
internal val PlayerGlyph = PageGlyph
internal val PlayerTarget = 48.dp
internal val PlayGlyphLarge = PageHeroGlyph

/** Use the space inside system insets and the pinned panel. All dimensions below are in dp. */
internal class PlayerLayout(width: Float, height: Float, fontScale: Float, compactControls: Boolean) {
    val dual = width >= 840 || width >= 600 && width > height
    val compact = height < 440
    val twoLineTitle = height >= (if (dual) 520 else 680) + (fontScale - 1f).coerceAtLeast(0f) * 160
    private val pane = if (dual) (width - 48) / 2 else width - 16
    val transportWidth = pane.coerceAtMost(504f) - if (compact) 12 else 32
    private val fullWidth = 4 * 48 + if (compact) 48 else 68
    private val extraText = (fontScale - 1).coerceIn(0f, 1f) * 48

    // Keep 48dp for each transport, plus room to drag the slider. Lyrics need a footer on single-pane screens.
    val inline = transportWidth >= 224 && height < (if (dual) 280 else 336) + extraText
    val simple = compactControls || inline || transportWidth < fullWidth
    val large = !compact && !simple
    val stripHeight = when {
        inline -> 48
        large -> 128
        else -> 96
    }
    val short = height < 290 + extraText
    val narrow = simple && width < 396 + extraText
    val titleInHeader = inline && height < 236 && width >= 504
}

/** The slider keeps its own hit area when large digits would take all the remaining width. */
internal fun clocksFit(width: Float, fontScale: Float, digits: Int): Boolean =
    width >= 80 + digits.coerceAtLeast(5) * 16 * fontScale

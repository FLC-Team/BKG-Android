package cn.flc.bk

import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

class CatalogColumnsTest {
    @Test fun measuredPaneNeedsBothCreditTargetsTwoControlsAndTitleSpace() {
        fun at(width: Int, count: Int = 50, font: Float = 1f, gap: Int = 11) =
            catalogColumns(width.dp, count, font, gap.dp)
        assertEquals(CatalogColumns(0.dp, 0.dp, false), at(240))
        assertEquals(CatalogColumns(24.dp, 0.dp, false), at(360))
        assertEquals(CatalogColumns(24.dp, 0.dp, true), at(580))
        assertEquals(CatalogColumns(24.dp, 76.dp, true), at(626))
        assertEquals(0.dp, at(625).duration)
        assertEquals(0.dp, at(626, count = 1_001).duration)
        assertEquals(40.dp, at(680, count = 1_001).number)
        assertEquals(0.dp, at(626, gap = 20).duration)
        assertEquals(0.dp, at(800, font = 1.5f).duration)
        assertEquals(104.dp, at(900, font = 1.5f).duration)
        assertEquals(at(626), at(626, font = .8f))
    }
}

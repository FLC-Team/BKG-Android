package cn.flc.bk

import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

class DetailPaneTest {
    @Test fun onlyMiddleWidthsUseADrawerAndTheFoldAlwaysOwnsItsSecondarySlot() {
        for (width in listOf(360, 600, 839, 840, 960, 1199, 1200, 1600)) {
            for (queue in listOf(false, true)) {
                assertEquals(DetailPlacement.Source, detailPlacement(width.dp, false, queue, false))
                assertEquals(DetailPlacement.Fold, detailPlacement(width.dp, true, queue, true))
                val expected = when {
                    width < 840 -> DetailPlacement.Page
                    width < 1200 -> DetailPlacement.Drawer
                    queue -> DetailPlacement.Page
                    else -> DetailPlacement.Split
                }
                assertEquals(expected, detailPlacement(width.dp, false, queue, true))
            }
        }
    }

    @Test fun railExpansionReducesTheActualDrawerButAlwaysLeavesRoomForDismissal() {
        assertEquals(420.dp, detailDrawerWidth((840 - 194).dp))
        assertEquals(560.dp, detailDrawerWidth((1199 - 86).dp))
        assertEquals(300.dp, detailDrawerWidth(300.dp))
        for (width in 840..1199) {
            val compact = detailDrawerWidth((width - 86).dp)
            val expanded = detailDrawerWidth((width - 194).dp)
            assertTrue(expanded <= compact)
            assertTrue((width - 194).dp - expanded >= 220.dp)
        }
    }
}

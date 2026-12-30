package cn.flc.bk.widget

import cn.flc.bk.widget.WidgetSize.COMPACT
import cn.flc.bk.widget.WidgetSize.LARGE
import cn.flc.bk.widget.WidgetSize.NARROW
import org.junit.Assert.assertEquals
import org.junit.Test

class WidgetSizeTest {
    @Test fun dimensionsMustFitBothAxes() {
        assertEquals(NARROW, WidgetSize.fitting(168, 96))
        assertEquals(NARROW, WidgetSize.fitting(233, 170))
        assertEquals(COMPACT, WidgetSize.fitting(234, 96))
        assertEquals(COMPACT, WidgetSize.fitting(269, 152))
        assertEquals(COMPACT, WidgetSize.fitting(270, 151))
        assertEquals(LARGE, WidgetSize.fitting(270, 152))
    }

    @Test fun tallPortraitAndShortLandscapeCanChooseDifferentSizes() {
        assertEquals(WidgetOrientations(LARGE, COMPACT), widgetOrientations(270, 350, 120, 200))
        assertEquals(WidgetOrientations(NARROW, LARGE), widgetOrientations(180, 300, 152, 160))
        assertEquals(WidgetOrientations(COMPACT, COMPACT), widgetOrientations(234, 270, 96, 180))
    }

    @Test fun missingInvalidOrContradictoryOptionsFallBackConservatively() {
        assertEquals(WidgetOrientations(NARROW, NARROW), widgetOrientations())
        assertEquals(WidgetOrientations(NARROW, NARROW), widgetOrientations(-1, -1, 190, 210))
        assertEquals(WidgetOrientations(NARROW, NARROW), widgetOrientations(300, 175, 100, 200))
        assertEquals(WidgetOrientations(COMPACT, COMPACT), widgetOrientations(310, 370, 153, 115))
        assertEquals(WidgetOrientations(COMPACT, COMPACT), widgetOrientations(minWidth = 300))
        assertEquals(WidgetOrientations(NARROW, COMPACT), widgetOrientations(maxWidth = 300))
    }
}

package cn.flc.bk

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ThemeGeometryTest {
    private fun theme(tokens: JSONObject) = parseTheme(
        JSONObject(exportTheme(palette(true))).put("tokens", tokens).toString()
    )

    @Test fun desktopEditorMeasurementsRenderAndRoundTripThroughPreferencesAndExport() {
        val preview = theme(JSONObject()
            .put("--spacing-lg", "1.5rem").put("--spacing-xl", "2em")
            .put("--sidebar-radius", "15px").put("--radius-full", "9999px")
            .put("--radius-md", "12.5px").put("--font-size-base", "1.03125rem")
            .put("--font-family", "Georgia, 'PRIVATE_FONT', serif"))
        assertEquals(7, preview.mapped)
        assertEquals(0, preview.ignored)
        val style = preview.palette.style
        assertEquals(24.dp, style.space("lg", 0))
        assertEquals(32.dp, style.space("xl", 0))
        assertEquals(RoundedCornerShape(15.dp), style.sidebar(32))
        assertEquals(RoundedCornerShape(9999.dp), style.pill(22))
        assertEquals(RoundedCornerShape(12.5.dp), style.shapes().medium)
        assertEquals(16.5.sp, style.typography().bodyLarge.fontSize)
        assertEquals(FontFamily.Serif, style.typography().bodyMedium.fontFamily)
        val picked = AppearanceChoice("dark", "imported", preview.palette)
        val raw = picked.encode()
        assertFalse(raw.contains("PRIVATE_FONT"))
        assertEquals(picked, decodeAppearance(raw))
        val exported = exportTheme(preview.palette)
        val normalized = JSONObject(exported).getJSONObject("tokens")
        assertEquals("16.5px", normalized.getString("--font-size-base"))
        assertEquals("9999px", normalized.getString("--radius-full"))
        assertEquals("32px", normalized.getString("--spacing-xl"))
        assertEquals("serif", normalized.getString("--font-family"))
        assertEquals(preview.palette, parseTheme(exported).palette)
    }

    @Test fun sizeLimitsApplyAfterConversionAndDefaultsRespectEachCallSite() {
        val style = desktopStyle(JSONObject()
            .put("--sidebar-radius", "2.01rem").put("--radius-full", "625rem")
            .put("--spacing-lg", "11.9999px").put("--spacing-xl", "56.01px")
            .put("--font-size-xl", "calc(16px + 4px)"))
        assertEquals(DesktopStyle(), style)
        assertEquals(RoundedCornerShape(32.dp), style.sidebar(32))
        assertEquals(RoundedCornerShape(22.dp), style.pill(22))
        assertEquals(RoundedCornerShape(6.dp), style.pill(6))
        assertEquals(24.dp, style.space("lg", 24))
        assertEquals(0.dp, style.space("xl", 0))
        val bounds = desktopStyle(JSONObject()
            .put("--sidebar-radius", "32px").put("--radius-full", "0px")
            .put("--spacing-lg", "40px").put("--spacing-xl", "3.5rem"))
        assertEquals(4, bounds.mapped)
        assertEquals(RoundedCornerShape(0.dp), bounds.pill(22))
        assertEquals(56.dp, bounds.space("xl", 0))
    }

    @Test fun previewShowsChangesAndResetsWithoutMentioningUnchangedOrUnsupportedValues() {
        val old = desktopStyle(JSONObject().put("--font-family", "serif").put("--spacing-xl", "32px")
            .put("--spacing-lg", "1.5rem").put("--sidebar-radius", "12px").put("--font-size-sm", "14px"))
        val proposed = desktopStyle(JSONObject().put("--font-family", "system-ui")
            .put("--spacing-lg", "24px").put("--sidebar-radius", "18px")
            .put("--font-size-sm", "15.25px").put("--radius-full", "10px")
            .put("--unrecognized", "PRIVATE_VALUE"))
        assertEquals(listOf(
            "系统字体 · 衬线 → 无衬线",
            "胶囊圆角 · 默认 → 10 dp",
            "宽屏侧栏圆角 · 12 dp → 18 dp",
            "面板留白 · 32 dp → 默认",
            "曲目与表单文字 · 14 sp → 15.25 sp"
        ), proposed.changesFrom(old))
        assertTrue(proposed.changesFrom(proposed).isEmpty())
    }

    @Test fun largeHeadingsHaveScalableLineHeightAndKeepOriginalDefaultsWhenAbsent() {
        val old = DesktopStyle()
        assertEquals(30.sp, old.fontSize("2xl", 30))
        assertEquals(42.sp, old.lineHeight("2xl", 42))
        assertEquals(21.sp, old.fontSize("xl", 21))
        assertEquals(32.sp, old.lineHeight("xl", 32))
        val imported = desktopStyle(JSONObject().put("--font-size-2xl", "2.5rem").put("--font-size-xl", "32px"))
        assertEquals(40.sp, imported.fontSize("2xl", 30))
        assertEquals(56.sp, imported.lineHeight("2xl", 42))
        assertEquals(imported.typography().headlineSmall.fontSize, imported.fontSize("xl", 21))
        assertEquals(imported.typography().headlineSmall.lineHeight, imported.lineHeight("xl", 32))
    }

    @Test fun fontStackChoosesFirstUsableGenericWithoutLoadingNamedOrQuotedFonts() {
        fun family(source: String) = desktopStyle(JSONObject().put("--font-family", source)).family
        assertEquals("monospace", family("'unavailable, serif', ui-monospace, sans-serif"))
        assertEquals("sans-serif", family("system-ui, serif"))
        assertEquals("serif", family("'External', ui-serif, Another"))
        assertEquals("sans-serif", family("'serif', sans-serif"))
        assertNull(family("'serif'"))
        assertNull(family("url(remote), serif"))
        assertNull(family("serif, 'unfinished"))
        assertNull(family("serif, , monospace"))
        assertNull(family("D:\\fonts\\external.ttf, serif"))
    }
}

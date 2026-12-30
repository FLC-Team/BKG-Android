package cn.flc.bk

import androidx.compose.runtime.saveable.SaverScope
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ThemeColorChangesTest {
    private fun preview(tokens: JSONObject) = parseTheme(
        JSONObject(exportTheme(palette(true))).put("tokens", tokens)
            .put("css", ".PRIVATE_MARKER { color: red; }").toString()
    )

    @Test fun normalizedDifferencesIncludeSparseResetsAndNeverReadUnmappedFields() {
        val old = preview(JSONObject().put("--color-border", "#123")
            .put("--lyric-translation", "#44556633").put("--lyric-favorite", "#ddee36"))
        val next = preview(JSONObject().put("--color-error", "#ff1111")
            .put("--lyric-translation", "rgba(68,85,102,.2)").put("--lyric-control", "#8899aa80")
            .put("--lyric-unsupported", "#ff1133").put("--color-text-secondary", "PRIVATE_MARKER"))
        val changes = themeColorChanges(old.palette, next.palette)
        assertEquals(listOf("分隔线", "错误提示", "控制图标", "已喜欢"), changes.map { it.label })
        assertEquals(listOf("#112233", "#ff4d4f", "跟随默认", "#ddee36"),
            changes.map { it.before.themeColorLabel() })
        assertEquals(listOf("#404040", "#ff1111", "#8899aa80", "跟随默认"),
            changes.map { it.after.themeColorLabel() })
        assertTrue(themeColorChanges(next.palette, next.palette).isEmpty())
        assertNull(next.originalOnPrimary)
    }

    @Test fun separateInterfaceAndPlayerNamesPreserveOpacityAndTheSmallestAlphaByte() {
        val next = preview(JSONObject().put("--color-background", "#111")
            .put("--lyric-background", "#11111101").put("--lyric-line", "#abcd")
            .put("--lyric-accent", "#377db6").put("--lyric-pending", "#445566ff"))
        val changes = themeColorChanges(palette(true), next.palette)
        assertEquals(listOf("界面", "全屏播放", "歌词", "歌词"), changes.map { it.group })
        assertEquals(listOf("背景", "全屏底色", "待唱歌词", "其他歌词行"), changes.map { it.label })
        assertEquals(listOf("#111111", "#11111101", "#445566", "#aabbccdd"),
            changes.map { it.after.themeColorLabel() })
        assertEquals(tokenNames, colorLabels.keys.toList())
        assertTrue(themeColorChanges(next.palette, parseTheme(exportTheme(next.palette)).palette).isEmpty())
    }

    @Test fun automaticCorrectionSurvivesRotationButOnlyTheAppliedColorLeavesPreview() {
        val next = preview(JSONObject().put("--color-primary", "#eeddff").put("--color-on-primary", "#eeddfe"))
        assertEquals(0xeeddfe, next.originalOnPrimary)
        assertEquals(0, next.palette.colors["on-primary"])
        val changes = themeColorChanges(palette(true), next.palette)
        assertEquals(listOf("主色", "主色上的文字"), changes.map { it.label })
        assertEquals("#000000", changes.last().after.themeColorLabel())
        val scope = object : SaverScope { override fun canBeSaved(value: Any) = true }
        val saved = with(themePreviewSaver) { scope.save(next) } as List<*>
        assertFalse(saved.toString().contains("PRIVATE_MARKER"))
        assertEquals(next, themePreviewSaver.restore(saved))
        assertEquals(next.copy(originalOnPrimary = null), themePreviewSaver.restore(saved.take(6)))
        val stored = AppearanceChoice().applying(next).encode()
        assertFalse(stored.contains("eeddfe"))
        assertFalse(stored.contains("PRIVATE_MARKER"))
        assertEquals(next.palette, decodeAppearance(stored).resolved(false))
        assertNull(parseTheme(exportTheme(next.palette)).originalOnPrimary)
    }
}

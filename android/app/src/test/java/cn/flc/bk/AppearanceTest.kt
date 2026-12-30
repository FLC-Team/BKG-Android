package cn.flc.bk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppearanceTest {
    private fun sample(tokens: String) = """{
        "format":"betterkugou-theme","schemaVersion":1,"version":"1.0.0",
        "id":"test-sample","name":"测试主题","base":"dark",
        "tokens":{$tokens},"css":"body { margin: 8px; }",
        "desktopCss":".example {color: red}","other":"PRIVATE_MARKER"
    }"""

    @Test fun pcDefaultsAndPresetsRoundTripWithoutChangingTheEffectiveColors() {
        assertEquals(0x3366ff, palette(false).colors["primary"])
        assertEquals(0xf5f7fb, palette(false).colors["background"])
        assertEquals(0x377db6, palette(true).colors["primary"])
        assertEquals(0x1a1a1a, palette(true).colors["background"])
        for (dark in listOf(true, false)) {
            for (preset in listOf("bk", "pine", "violet", "rose")) {
                val original = palette(dark, preset)
                assertEquals(original, parseTheme(exportTheme(original)).palette)
            }
        }
    }

    @Test fun previewResolvesMissingTokensAndExportDropsPrivateAndUnsupportedFields() {
        val theme = parseTheme(sample("""
            "--color-primary":"#abc",
            "--color-background":"rgb(20, 33, 29)",
            "--color-border":"#112233ff",
            "--color-text-secondary":"rgba(30,30,30,0.7)",
            "--sidebar-radius":"22px"
        """))
        assertTrue(theme.palette.dark)
        assertEquals(4, theme.mapped)
        assertEquals(1, theme.ignored)
        assertEquals(0xaabbcc, theme.palette.colors["primary"])
        assertEquals(0x14211d, theme.palette.colors["background"])
        assertEquals(0xffffff, theme.palette.colors["text"])
        val exported = exportTheme(theme.palette)
        val root = JSONObject(exported)
        assertEquals("betterkugou-theme", root.getString("format"))
        assertEquals(1, root.getInt("schemaVersion"))
        assertFalse(exported.contains("PRIVATE_MARKER"))
        assertFalse(exported.contains("css", ignoreCase = true))
        assertEquals("22px", root.getJSONObject("tokens").getString("--sidebar-radius"))
        assertFalse(exported.contains("rgba("))
        assertFalse(exported.contains("测试主题"))
    }

    @Test fun rejectUnsupportedVersionsUnsafeTokensAndUnreadableColors() {
        val valid = sample(""""--color-primary":"#7af"""")
        val invalid = listOf(
            valid.replace("schemaVersion\":1", "schemaVersion\":2"),
            valid.replace("#7af", "url(example.invalid)"),
            valid.replace("#7af", "rgb(999,0,0)"),
            valid.replace("#7af", "#1a1a1a"),
            sample(""""--color-text":"#1a1a1a""""),
            sample(""""--color-background":"#fff""""),
            valid + " ".repeat(128 * 1024),
            "[".repeat(12) + valid + "]".repeat(12)
        )
        for (source in invalid) assertThrows(IllegalArgumentException::class.java) { parseTheme(source) }
    }
}

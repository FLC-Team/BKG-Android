package cn.flc.bk

import cn.flc.bk.player.Track
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CoverPaletteTest {
    @Test fun shadowThumbnailIsScopedToTheConfirmedSongLoginAndLocalRevision() {
        data class Session(val id: Int)
        val login = Session(1)
        val song = Track("local", "测试", uri = "content://fixture/1")
        val picture = NotificationArtwork(login, song, 22, byteArrayOf())
        assertTrue(picture.current(login, song.copy(), 22))
        assertFalse(picture.current(login, song, 23))
        assertFalse(picture.current(login.copy(), song, 22))
        assertFalse(picture.current(login, song.copy(uri = "content://fixture/2"), 22))
        assertFalse(picture.current(login, null, 22))
        val catalogue = song.copy(uri = null, id = "remote")
        assertTrue(NotificationArtwork(login, catalogue, 22, byteArrayOf()).current(login, catalogue, 23))
    }

    private fun pixel(rgb: Int) = rgb or 0xff000000.toInt()

    @Test fun dominantColorsIgnoreTransparentPixelsTinyLogosAndNeutralBackgrounds() {
        assertNull(coverAccent(IntArray(0)))
        assertNull(coverAccent(IntArray(64 * 64 + 1) { pixel(0x0099ff) }))
        assertNull(coverAccent(IntArray(256) { 0x00ff0000 }))
        assertNull(coverAccent(IntArray(256) { pixel(if (it < 5) 0x00bb99 else 0x555555) }))
        assertNull(coverAccent(IntArray(144) { if (it < 5) pixel(0x99aa00) else 0 }))
        val sample = IntArray(64 * 64) {
            when {
                it < 64 -> 0x25ff00ff
                it < 256 -> pixel(0x0088bb)
                it % 2 == 0 -> pixel(0xff0020)
                else -> pixel(0xff2000)
            }
        }
        assertEquals(0xff1010, coverAccent(sample))
    }

    @Test fun shortLivedResultsNeverOverrideAManualThemeOrAnotherSession() {
        data class Login(val user: String)
        val login = Login("fixture")
        val song = Track("song", "合成样例")
        val request = CoverRequest(login, song)
        assertTrue(request.current(login, song))
        assertFalse(request.current(login, song.copy(id = "other")))
        assertFalse(request.current(Login("fixture"), song))
        assertFalse(request.current(null, song))
        val dynamic = AppearanceChoice(preset = "cover")
        val seed = 0x26b478
        assertEquals(palette(true), dynamic.resolved(true))
        assertNotEquals(palette(true), dynamic.resolved(true, seed))
        assertEquals(palette(true, "pine"), dynamic.copy(preset = "pine").resolved(true, seed))
        val imported = palette(false, "violet")
        assertEquals(imported, AppearanceChoice("light", "imported", imported).resolved(true, seed))
        assertFalse(dynamic.copy(mode = "light").resolved(true, seed).dark)
        assertTrue(dynamic.copy(mode = "dark").resolved(false, seed).dark)
        assertFalse(dynamic.encode().contains("fixture"))
        assertFalse(dynamic.encode().contains("song"))
    }

    @Test fun synthesizedPaletteProtectsTextOnBothModesAndWallpaperExtremes() {
        for (dark in listOf(false, true)) for (wallpaper in listOf(false, true)) {
            for (seed in listOf(0xffffff, 0, 0x3491fb, 0xffda00, 0x00ff00, 0x551144, 0xcb279a, 0xfffff0)) {
                val generated = coverPalette(dark, seed, wallpaper)
                val colors = generated.colors
                val main = colors.getValue("primary")
                assertEquals(dark, generated.dark)
                val surfaces = mutableListOf("background", "background-light", "background-lighter").mapTo(mutableListOf()) {
                    colors.getValue(it)
                }
                if (wallpaper) surfaces += mixRgb(surfaces.first(), if (dark) 0xffffff else 0, MAX_WALLPAPER_SHARE)
                for (surface in surfaces + surfaces.map { mixRgb(it, main, .1f) }) {
                    for (field in listOf("text", "text-secondary", "primary", "error")) {
                        assertTrue("dark=$dark seed=$seed field=$field", contrast(colors.getValue(field), surface) >= 4.5)
                    }
                }
                assertTrue(contrast(main, colors.getValue("on-primary")) >= 4.5)
                assertEquals(generated, parseTheme(exportTheme(generated)).palette)
            }
        }
    }

    @Test fun safeDesktopGeometryAndTypographyRoundTripWithoutRawFamilyNames() {
        val original = JSONObject(exportTheme(palette(true)))
        val tokens = JSONObject()
            .put("--radius-md", "12px").put("--radius-lg", "18px")
            .put("--spacing-xs", "4px").put("--spacing-sm", ".5rem").put("--spacing-md", "1rem")
            .put("--font-family", "'PRIVATE_FONT', serif").put("--font-size-base", "1.125em")
            .put("--transition-base", "0.25s cubic-bezier(0.4, 0, 0.2, 1)")
        original.put("tokens", tokens).put("css", ".title{color:red}").put("window", "PRIVATE_WINDOW")
        val result = parseTheme(original.toString())
        val style = result.palette.style
        assertEquals(12f, style.sizes.getValue("radius-md"), 0f)
        assertEquals(18f, style.sizes.getValue("font-size-base"), 0f)
        assertEquals(8f, style.sizes.getValue("spacing-sm"), 0f)
        assertEquals(16f, style.sizes.getValue("spacing-md"), 0f)
        assertEquals("serif", style.family)
        assertEquals(250, style.transitionMs)
        val portable = exportTheme(result.palette)
        assertFalse(portable.contains("PRIVATE"))
        assertFalse(portable.contains("css"))
        assertFalse(portable.contains("window"))
        assertEquals(result.palette, parseTheme(portable).palette)
    }

    @Test fun alreadySavedPaletteDoesNotDisappearWhenNewImportChecksBecomeStricter() {
        val base = palette(true)
        val old = base.copy(colors = base.colors + ("text-secondary" to 0x737373))
        val previous = AppearanceChoice(mode = "dark", preset = "imported", imported = old)
        assertThrows(IllegalArgumentException::class.java) { parseTheme(exportTheme(old)) }
        assertEquals(previous, decodeAppearance(previous.encode()))
        assertEquals(old, decodeAppearance(previous.encode()).resolved(false, 0xfe0000))
    }

    @Test fun unsupportedOrDangerousDesktopTokensCannotBecomeAndroidStyle() {
        val tokens = JSONObject()
            .put("--radius-full", "10000px").put("--radius-md", "-2px")
            .put("--spacing-sm", "var(--other)").put("--font-family", "url(example.invalid), serif")
            .put("--font-size-base", "1px").put("--transition-base", "20s ease")
            .put("--sidebar-radius", "33px").put("--font-size-xs", "NaNpx")
        assertEquals(DesktopStyle(), desktopStyle(tokens))
        assertEquals(0, desktopStyle(JSONObject().put("--transition-base", "0ms linear")).transitionMs)
        assertEquals("sans-serif", desktopStyle(JSONObject().put("--font-family",
            "-apple-system, BlinkMacSystemFont, 'Segoe UI', 'Microsoft YaHei', sans-serif")).family)
        assertEquals(DesktopStyle(), desktopStyle(JSONObject().put("--font-family", "PRIVATE_FONT")))
    }
}

package cn.flc.bk

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ThemeBackgroundTest {
    private val image = BackgroundChoice("content://test/LOCAL_ONLY", componentOpacity = 70, blur = 26, ownsGrant = true)
    private fun theme(alpha: Double) = parseTheme(exportTheme(palette(false).copy(wallpaperOpacity = alpha)))

    @Test fun onlyThePortableTopLevelNumberRoundTrips() {
        val base = parseTheme(exportTheme(palette(false)))
        for (value in listOf(0.0, .0025, .125, .42, .759123, 1.0)) {
            val file = JSONObject(exportTheme(palette(false))).put("wallpaperOpacity", value)
                .put("backgroundImage", image.document).put("backgroundComponentOpacity", 98)
                .put("backgroundComponentBlur", 40)
            val preview = parseTheme(file.toString())
            assertEquals(value, preview.palette.wallpaperOpacity!!, 0.0)
            assertEquals(base.mapped + 1, preview.mapped)
            assertEquals(base.ignored, preview.ignored)
            val share = exportTheme(preview.palette)
            val parsed = JSONObject(share)
            assertTrue(parsed.get("wallpaperOpacity") is Number)
            assertFalse(parsed.getJSONObject("tokens").has("wallpaperOpacity"))
            assertFalse(share.contains("LOCAL_ONLY"))
            assertFalse(share.contains("backgroundComponent"))
            assertEquals(preview.palette, parseTheme(share).palette)
        }
        assertFalse(JSONObject(exportTheme(palette(false))).has("wallpaperOpacity"))
        for (bad in listOf("0.3", true, JSONObject.NULL, -0.0001, 1.0001, JSONObject())) {
            val file = JSONObject(exportTheme(palette(true))).put("wallpaperOpacity", bad)
            assertThrows(IllegalArgumentException::class.java) { parseTheme(file.toString()) }
        }
    }

    @Test fun manualZeroAndExplicitDefaultSurviveReimportsAndReleaseWithoutLosingEffects() {
        val replacement = theme(.625).palette
        val invisible = theme(0.0).palette
        assertEquals(.42, image.imageAlpha(palette(true)), 0.0)
        assertEquals(.625, image.imageAlpha(replacement), 0.0)
        assertEquals(0.0, image.imageAlpha(invisible), 0.0)
        for (value in listOf(0, 42, 100)) {
            val manual = BackgroundChoice.decode(image.withOpacity(value).encode())
            assertEquals(value / 100.0, manual.imageAlpha(replacement), 0.0)
            assertEquals(value / 100.0, manual.imageAlpha(invisible), 0.0)
            assertEquals(image, manual.followTheme())
            val previous = JSONObject(manual.encode()).apply { remove("manualOpacity") }
            val restored = BackgroundChoice.decode(previous.toString())
            assertEquals(manual, restored)
            assertEquals(.625, restored.followTheme().imageAlpha(replacement), 0.0)
        }
    }

    @Test fun importedAndGeneratedRemainIndependentUntilExplicitClear() {
        val imported = theme(.43)
        val generated = ThemePreview("样例", backgroundPalette(IntArray(36) { 0xff122835.toInt() })!!, 10, 0, true)
        val choice = AppearanceChoice(preset = "cover").applying(imported).applying(generated)
        assertEquals(generated.palette, choice.resolved(false, 0xff5522, true))
        assertEquals(imported.palette, choice.imported)
        val other = theme(.36)
        val saved = choice.applying(other)
        assertEquals(other.palette, saved.resolved(true, 0x66ccee, true))
        assertEquals(generated.palette, saved.generated)
        assertEquals(saved, decodeAppearance(saved.encode()))
        val defaults = saved.defaults(clearPersonal = false)
        assertEquals(palette(false), defaults.resolved(false, 0xff5522))
        assertEquals(palette(true), defaults.resolved(true, 0xff5522))
        assertEquals(other.palette, defaults.custom("imported"))
        assertEquals(generated.palette, defaults.custom("wallpaper"))
        assertEquals(AppearanceChoice(), saved.defaults(clearPersonal = true))
        val broken = JSONObject(saved.encode()).put("generated", "invalid")
        assertEquals(other.palette, decodeAppearance(broken.toString()).resolved(false))
        assertNull(decodeAppearance(broken.toString()).generated)
        val old = JSONObject(saved.encode()).apply { remove("generated") }
        assertEquals(saved.copy(generated = null), decodeAppearance(old.toString()))
    }

    @Test fun medianSelectsBaseWhileExtremePixelsAndTransparentAreasCannotBiasIt() {
        assertNull(backgroundPalette(intArrayOf()))
        assertNull(backgroundPalette(IntArray(5000) { -1 }))
        assertNull(backgroundPalette(IntArray(256) { 0x40aaeeff }))
        val dark = backgroundPalette(IntArray(256) {
            when {
                it < 20 -> -1
                it < 90 -> 0xff222222.toInt()
                else -> 0x00ffffff
            }
        })!!
        assertTrue(dark.dark)
        val light = backgroundPalette(IntArray(256) { if (it < 20) 0xff000000.toInt() else -1 })!!
        assertFalse(light.dark)
        assertNotEquals(dark.colors, palette(true).colors)
        assertTrue(light.wallpaperOpacity!! > dark.wallpaperOpacity!!)
    }

    @Test fun generatedThemesGuardAllVisibleFieldsEvenAfterAFullManualOverride() {
        for (seed in listOf(0, 0xffffff, 0xb14d16, 0xffdd33, 0x00a077, 0x001144, 0xff0066)) {
            val samples = IntArray(128) { seed or 0xff000000.toInt() }
            val generated = checkNotNull(backgroundPalette(samples))
            val colors = generated.colors
            val ink = if (generated.dark) 0xffffff else 0
            val base = colors.getValue("background")
            val targets = listOf(base, colors.getValue("background-light"), colors.getValue("background-lighter"),
                mixRgb(base, ink, MAX_WALLPAPER_SHARE))
            for (surface in targets + targets.map { mixRgb(it, ink, .10f) }) {
                for (field in listOf("primary", "text", "text-secondary", "error")) {
                    assertTrue("seed=$seed field=$field", contrast(colors.getValue(field), surface) >= 4.5)
                }
            }
            assertTrue(contrast(colors.getValue("primary"), colors.getValue("on-primary")) >= 4.5)
            assertEquals(generated, parseTheme(exportTheme(generated)).palette)
        }
    }
}

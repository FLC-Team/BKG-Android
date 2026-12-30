package cn.flc.bk.player

import cn.flc.bk.contrast
import cn.flc.bk.mixRgb
import org.junit.Assert.*
import org.junit.Test

class BackgroundPolicyTest {
    @Test fun defaultsUseStaticFrostAndEachBadFieldFallsBackIndependently() {
        assertEquals(PlayerBackground(), ControlPreferences.from("compact", true).background)
        assertEquals(listOf("glow", "cover", "frosted", "acrylic", "custom", "main", "quicksand"),
            playerBackgroundNames.keys.toList())
        assertEquals(PlayerBackground(), PlayerBackground.from(null, 101, true))
        assertEquals(PlayerBackground(strength = 15, motion = false), PlayerBackground.from("other", 15, false))
        assertEquals(PlayerBackground("cover"), PlayerBackground.from("cover", -1, true))
        assertEquals(0, PlayerBackground.from("cover", 0, false).strength)
    }

    @Test fun imageAvailabilityNeverChangesTheStoredSelectionOrBorrowsAnotherSource() {
        val custom = PlayerBackground("custom", 53, false)
        assertEquals(PlayerBackground("glow", 53, false), custom.resolved(hasCover = true, hasImage = false))
        assertSame(custom, custom.resolved(hasCover = false, hasImage = true))
        for (key in listOf("cover", "frosted", "acrylic", "quicksand")) {
            val option = PlayerBackground(key)
            assertTrue(option.usesCover)
            assertEquals("glow", option.resolved(hasCover = false, hasImage = true).mode)
            assertSame(option, option.resolved(hasCover = true, hasImage = false))
        }
        assertFalse(custom.usesCover)
        assertTrue(PlayerBackground().usesCover)
        assertFalse(PlayerBackground().animate(true, true, false))
        assertFalse(PlayerBackground("glow").usesCover)
        val main = PlayerBackground("main", flow = true)
        assertTrue(main.usesCover)
        assertFalse(main.coverBase)
        assertFalse(custom.copy(flow = true).coverBase)
        assertTrue(PlayerBackground("acrylic", flow = true).coverBase)
        assertEquals(main.copy(flow = false), main.resolved(hasCover = false, hasImage = true))
        assertEquals("main", main.resolved(hasCover = true, hasImage = false).mode)
        assertTrue(main.animate(true, true, false))
        assertFalse(main.animate(true, true, true))
    }

    @Test fun onlyEnabledVisibleMovingModesNeedAClock() {
        for (key in playerBackgroundNames.keys) {
            val scene = PlayerBackground(key)
            assertEquals(key in setOf("glow", "quicksand"), scene.animate(true, true, false))
            assertFalse(scene.animate(false, true, false))
            assertFalse(scene.animate(true, false, false))
            assertFalse(scene.animate(true, true, true))
            assertFalse(scene.copy(strength = 0).animate(true, true, false))
            assertFalse(scene.copy(motion = false).animate(true, true, false))
        }
    }

    @Test fun blurDoesNotRequireAFullResolutionCover() {
        for (key in listOf("frosted", "acrylic", "quicksand")) {
            val scene = PlayerBackground(key)
            assertEquals(ArtworkDetail.Texture, scene.detail(editing = false))
            assertTrue(scene.detail(false).side <= 96)
            assertTrue(scene.detail(false).smallSide <= 64)
            assertEquals(ArtworkDetail.Cover, scene.detail(editing = true))
            assertEquals(ArtworkDetail.Accent, scene.copy(strength = 0).detail(editing = false))
        }
        assertEquals(ArtworkDetail.Cover, PlayerBackground("cover").detail(false))
        assertEquals(ArtworkDetail.Texture, PlayerBackground().detail(false))
        assertEquals(ArtworkDetail.Accent, PlayerBackground("glow").detail(false))
        assertEquals(ArtworkDetail.Accent, PlayerBackground("main").detail(false))
        assertEquals(ArtworkDetail.Accent, PlayerBackground("custom").detail(false))
    }

    @Test fun streamsArePeriodicAndDoNotJumpAtEachTurnaround() {
        for (period in listOf(13_000, 14_000, 19_000)) {
            assertEquals(0f, driftFraction(0L, period), 0f)
            assertEquals(1f, driftFraction(period.toLong(), period), 0f)
            assertEquals(.5f, driftFraction(period.toLong() / 2, period), .0001f)
            assertEquals(driftFraction(0L, period, 3_000), driftFraction(period * 2L, period, 3_000), .0001f)
            assertEquals(driftFraction(period - 40L, period), driftFraction(period + 40L, period), .0001f)
        }
        assertNotEquals(driftFraction(2000L, 19_000, 4_000), driftFraction(2000L, 13_000, 3_000))
    }

    @Test fun blurHandlesNarrowAndNonSquareSamplesWithoutDarkBorders() {
        for ((width, height) in listOf(1 to 1, 1 to 96, 96 to 1, 11 to 23, 96 to 96)) {
            val pixels = IntArray(width * height) { 0x8023ab9f.toInt() }
            assertArrayEquals(pixels, softenPixels(pixels, width, height, 8))
            assertArrayEquals(pixels, softenPixels(pixels, width, height, 3))
        }
    }

    @Test fun frostDiffusesMoreThanAcrylicAndNeverAltersTheOriginalTexture() {
        val pixels = IntArray(63 * 39) { if (it % 63 >= 31) -1 else 0xff000000.toInt() }
        val original = pixels.copyOf()
        val frosted = softenPixels(pixels, 63, 39, 8)
        val acrylic = softenPixels(pixels, 63, 39, 3)
        assertArrayEquals(original, pixels)
        assertTrue((frosted[25] and 255) > (acrylic[25] and 255))
        assertEquals(0xff000000.toInt(), frosted.first())
        assertEquals(-1, frosted.last())
        assertTrue(frosted.all { it ushr 24 == 255 })
    }

    @Test fun secondStreamIsFeatheredBeforeDrawingAndRetainsSourceAlpha() {
        val pixels = IntArray(96 * 64) { 0x80446622.toInt() }
        val mask = featherPixels(pixels, 96, 64)
        assertEquals(0, mask.first() ushr 24)
        assertEquals(0, mask.last() ushr 24)
        assertEquals(128, mask[30 * 96 + 54] ushr 24)
        assertTrue(mask.all { it ushr 24 <= 128 && it and 0xffffff == 0x446622 })
        assertEquals(0x80446622.toInt(), pixels[0])
    }

    @Test fun opaqueAccentsAndInactiveLyricsStayReadableAcrossExtremeWallpapers() {
        for (dark in listOf(true, false)) {
            for (base in listOf(0xffffff, 0x1a1a1a, 0x777777, 0x557766, 0xf5f7fb)) {
                val guard = BackdropContrast(base, dark)
                val text = guard.readable(if (dark) 0xffffff else 0x1f1f1f, .68f)
                val accent = guard.readable(if (dark) 0x377db6 else 0x3366ff)
                for (picture in listOf(0, 0xffffff, 0x00ff00, 0xff00ff)) {
                    val result = mixRgb(guard.base, picture, guard.maxShare)
                    assertTrue(contrast(text, result) >= 4.5)
                    assertTrue(contrast(mixRgb(result, text, .68f), result) >= 4.5)
                    assertTrue(contrast(accent, result) >= 4.5)
                }
            }
        }
    }
}

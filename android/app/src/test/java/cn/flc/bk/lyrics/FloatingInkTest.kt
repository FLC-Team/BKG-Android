package cn.flc.bk.lyrics

import cn.flc.bk.RestoreResult
import cn.flc.bk.contrast
import cn.flc.bk.mixRgb
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

/** Only synthetic colors and preference transactions. No player, device window or media. */
class FloatingInkTest {
    @Test fun resettingShadowPreservesOutlineDisplayAndTextChoices() {
        val style = FloatingEffects(192, true, "custom", "#135780", 20, 75, 33, 7)
        assertFalse(style.needsCover)
        val reset = style.resetShadow()
        assertEquals(FloatingEffects(strokeWidth = 192, shadowEnabled = true), reset)
        assertTrue(reset.needsCover)
        assertFalse(reset.copy(shadowEnabled = false).needsCover)
        assertFalse(reset.copy(shadowOpacity = 0).needsCover)
        val original = FloatingOptions(palette = "rose", effects = style)
        assertEquals(style, FloatingInkFields().preview(original).effects)
        assertEquals(original.ink, original.copy(effects = reset).ink)
        assertNull(commitFloatingOptions(original.copy(effects = reset), original, original.copy(size = 29)) {
            error("stale dialog overwrote effect import")
        })
    }

    @Test fun legacyColorsAndKaraokeFollowTheGeneralStyleUntilChanged() {
        assertEquals(listOf("follow", "word", "line"), floatingKaraokeNames.keys.toList())
        val on = LyricSettings()
        val off = on.copy(highlightWords = false)
        for ((key, preset) in floatingPalettes) {
            val old = FloatingOptions(palette = key)
            assertEquals(FloatingInk(preset.active, -1, preset.secondary, emptyList()), old.ink)
            assertTrue(old.highlightWords(on))
            assertFalse(old.highlightWords(off))
            assertTrue(old.copy(karaoke = "word").highlightWords(off))
            assertFalse(old.copy(karaoke = "line").highlightWords(on))
        }
        assertTrue(runCatching { FloatingOptions(karaoke = "words") }.isFailure)
    }

    @Test fun acceptsOnlyEmptyOrSixAsciiRgbDigitsAfterTheHash() {
        listOf("", "#ffffff", "#000000", "#AabbCc").forEach { assertTrue(validFloatingColor(it)) }
        for (raw in listOf("#fff", "#ab", "aabbcc", "#12345g", "#FFFFFF00", "#ＦＦ１２３４",
            " #000000", "#000000\n", "#000000 ", "#-12345", "red")) {
            assertFalse(raw, validFloatingColor(raw))
            assertTrue(runCatching { FloatingOptions(activeColor = raw) }.isFailure)
            assertTrue(runCatching { FloatingOptions(textColor = raw) }.isFailure)
            assertTrue(runCatching { FloatingOptions(translationColor = raw) }.isFailure)
        }
    }

    @Test fun independentOverridesLeavePresetsIntactAndResetFollowsTheCurrentPreset() {
        val stored = FloatingOptions(palette = "rose", karaoke = "line", hidePaused = true)
        val fields = FloatingInkFields("#fFcD72", "#61E8f1", "#fAc5CC")
        val custom = fields.preview(stored)
        assertEquals(stored.colors, custom.colors)
        assertEquals(fields, FloatingInkFields(custom))
        assertEquals(FloatingInk(0xffffcd72.toInt(), 0xff61e8f1.toInt(), 0xfffac5cc.toInt(), emptyList()), custom.ink)
        val changed = custom.copy(palette = "mint")
        assertEquals(changed.ink, custom.ink)
        assertEquals(stored.copy(palette = "mint"), FloatingInkFields().preview(changed))
        val typing = fields.copy(pending = "#ac")
        assertFalse(typing.valid)
        val partial = typing.preview(changed)
        assertEquals("", partial.textColor)
        assertEquals(custom.ink.active, partial.ink.active)
        assertEquals(custom.ink.secondary, partial.ink.secondary)
        assertTrue(typing.copy(pending = "").valid)
    }

    @Test fun protectsAllThreeRolesAgainstTheGlyphOutlineEvenOverAnAllWhiteApp() {
        val underneath = listOf(0x000000, 0x248284, 0xff00ff, 0xf9ffff, 0xffffff)
        val samples = listOf("#000000", "#052E10", "#606060", "#900000", "#0000FF", "#939393",
            "#00FF00", "#FFFF00", "#FFD55C", "#F9F9F9", "#FFFFFF")
        for (key in floatingPalettes.keys) {
            val backgrounds = underneath.map { base -> mixRgb(base, 0, 230f / 255f) }
            for (raw in samples) {
                val style = FloatingOptions(palette = key, activeColor = raw, textColor = raw, translationColor = raw)
                val ink = style.ink
                for (color in listOf(ink.active, ink.pending, ink.secondary)) {
                    assertEquals(255, color ushr 24)
                    for (background in backgrounds) assertTrue("$key $raw $color over $background",
                        contrast(color, background) >= 4.5)
                }
                assertTrue("$key $raw", listOf(0, 8, 16).any { shift ->
                    abs((ink.active ushr shift and 255) - (ink.pending ushr shift and 255)) >= 40
                })
                assertTrue(FLOATING_PENDING in ink.adjusted)
                if (raw == "#000000") {
                    assertEquals(listOf(FLOATING_ACTIVE, FLOATING_PENDING, FLOATING_SECONDARY), ink.adjusted)
                    assertEquals(raw, style.activeColor)
                    assertEquals(raw, style.textColor)
                    assertEquals(raw, style.translationColor)
                }
            }
        }
    }

    @Test fun disabledOutlineAllowsDarkInksOverLightWindows() {
        val style = FloatingOptions(activeColor = "#000000", textColor = "#1010aa", translationColor = "#464646",
            effects = FloatingEffects(strokeWidth = 0))
        assertEquals(FloatingInk(0xff000000.toInt(), 0xff1010aa.toInt(), 0xff464646.toInt(), emptyList()), style.ink)
    }

    @Test fun staleDraftDoesNotOverwriteImportedFieldsAndFailedWritesRollBackTheFullSnapshot() {
        val original = FloatingOptions(palette = "mint", hideInside = true, activeColor = "#FeDCBA")
        val draft = original.copy(karaoke = "word", textColor = "#aaaaaa")
        val imported = original.copy(translationColor = "#ffeeee")
        val writes = mutableListOf<FloatingOptions>()
        assertNull(commitFloatingOptions(imported, original, draft) { writes.add(it) })
        assertTrue(writes.isEmpty())
        assertEquals(RestoreResult.REVERTED, commitFloatingOptions(original, original, draft) {
            writes.add(it)
            it == original
        })
        assertEquals(listOf(draft, original), writes)
        assertEquals(RestoreResult.INCOMPLETE, commitFloatingOptions(original, original, draft) { false })
        assertEquals(RestoreResult.SAVED, commitFloatingOptions(draft, original, draft) { it == draft })
    }
}

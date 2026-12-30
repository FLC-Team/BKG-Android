package cn.flc.bk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ThemeLibraryTest {
    private fun imported(id: String, palette: Palette = palette(true), name: String = "示例 $id") =
        parseTheme(JSONObject(exportTheme(palette)).put("id", id).put("name", name)
            .put("author", "private-author").put("css", "private-css").toString())

    @Test fun legacySlotsSurviveUpgradeAndSelectionDoesNotDuplicateThemes() {
        val legacy = AppearanceChoice("dark", "imported", palette(true), palette(false))
        val next = decodeAppearance(legacy.encode()).applying(imported("new-pack"))
            .applying(ThemePreview("背景", palette(true), 9, 0, true))
        assertEquals(4, next.personalThemes.size)
        assertEquals(legacy.imported, next.archived.last().palette)
        assertEquals(next, decodeAppearance(next.encode()))
        val selected = next.activate(next.archived.last())
        assertNull(selected.identity)
        assertEquals(4, selected.personalThemes.size)
        assertEquals(selected, selected.activate(selected.personalThemes.first()))
        assertEquals(selected.personalThemes, selected.defaults(false).personalThemes)
        assertEquals(AppearanceChoice(), selected.defaults(true))
        val quick = decodeAppearance(selected.encode(), activeOnly = true)
        assertEquals(selected.resolved(false), quick.resolved(false))
        assertTrue(quick.archived.isEmpty())
    }

    @Test fun aFullLibraryAcceptsAnExplicitUpdateToAnArchivedIdButNeverEvictsAnUnrelatedId() {
        var choice = AppearanceChoice()
        for (i in 0 until THEME_LIMIT) choice = choice.applying(imported("p-$i"))
        assertThrows(IllegalArgumentException::class.java) { choice.applying(imported("other")) }
        val updated = choice.applying(imported("p-0", palette(false), "水蓝"))
        assertEquals("水蓝", updated.identity?.name)
        assertEquals("light", updated.mode)
        assertEquals(THEME_LIMIT, updated.personalThemes.size)
        assertEquals(choice.personalThemes.map { it.identity?.id }.toSet(), updated.personalThemes.map { it.identity?.id }.toSet())
        assertEquals(updated, decodeAppearance(updated.encode()))
        assertEquals(updated, updated.removeTheme(choice.archived.last()))
    }

    @Test fun deletingTheActivePackageDoesNotImplicitlySelectAReplacement() {
        val saved = AppearanceChoice().applying(imported("dark")).applying(imported("bk"))
        val active = saved.personalThemes.first()
        val other = saved.personalThemes.last()
        assertTrue(saved.current(active))
        assertFalse(saved.current(other))
        val next = saved.removeTheme(active)
        assertEquals("bk", next.preset)
        assertEquals("dark", next.mode)
        assertEquals(other, next.personalThemes.single())
        assertFalse(next.current(other))
        assertTrue(saved.removeTheme(other).current(active))
        assertEquals(next, decodeAppearance(next.encode()))
    }

    @Test fun aCorruptRecordOrRepeatedIdDoesNotHideOtherThemes() {
        val saved = AppearanceChoice().applying(imported("older")).applying(imported("newer")).applying(imported("active"))
        val root = JSONObject(saved.encode())
        val archive = JSONArray(root.getString("archive"))
        archive.getJSONObject(0).put("palette", "broken")
        archive.put(archive.getJSONObject(1))
        root.put("archive", archive.toString())
        val restored = decodeAppearance(root.toString())
        assertEquals(listOf("active", "older"), restored.personalThemes.map { it.identity!!.id })
        assertFalse(root.toString().contains("private-"))
        root.put("archive", "unreadable")
        assertEquals(saved.imported, decodeAppearance(root.toString()).imported)
    }

    @Test fun importingAfterLossOfAQuickSlotNeverDuplicatesTheFirstArchivedTheme() {
        val saved = AppearanceChoice().applying(imported("older")).applying(imported("newer")).applying(imported("active"))
        val recovered = decodeAppearance(JSONObject(saved.encode()).put("package", "broken").toString())
        val added = recovered.applying(imported("different"))
        assertEquals(listOf("different", "newer", "older"), added.personalThemes.map { it.identity!!.id })
        val after = added.removeTheme(added.archived.first())
        assertEquals(listOf("different", "older"), decodeAppearance(after.encode()).personalThemes.map { it.identity!!.id })
    }

    @Test fun onlyExplicitPublicFieldsAreAddedToNormalizedExports() {
        val original = imported("private-pack", name = "content://storage/private-file")
        val encoded = AppearanceChoice().applying(original).encode()
        assertFalse(encoded.contains("private-file"))
        val source = exportNamedTheme(original.palette, "  晨雾  ", "示例作者")
        assertFalse(source.contains("private-"))
        val root = JSONObject(source)
        assertEquals("晨雾", root.getString("name"))
        assertEquals("示例作者", root.getString("author"))
        assertEquals(original.palette, parseTheme(source).palette)
        assertFalse(JSONObject(exportNamedTheme(original.palette, "示例", " ")).has("author"))
        for (bad in listOf("", "\u202eabc", "x".repeat(81), "https://invalid.example/", "/sdcard/song")) {
            assertThrows(IllegalArgumentException::class.java) { exportNamedTheme(original.palette, bad, "") }
        }
    }

    @Test fun editingUsesImportContrastAndTypeRulesWithoutModifyingTheSource() {
        val base = palette(false)
        val style = DesktopStyle(mapOf("spacing-md" to 28f, "radius-full" to 9999f), "serif", 0)
        val updated = editedPalette(base, mapOf("primary" to "#112233", "on-primary" to "#112233"), style)
        assertEquals(0x112233, updated.colors["primary"])
        assertEquals(0xffffff, updated.colors["on-primary"])
        assertEquals(style, updated.style)
        assertEquals(palette(false), base)
        for (bad in listOf("#fff", "blue", "var(--invalid)"))
            assertThrows(IllegalArgumentException::class.java) { editedPalette(base, mapOf("text" to bad), style) }
    }
}

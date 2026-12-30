package cn.flc.bk

import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal const val THEME_LIMIT = 50
internal const val THEME_LIMIT_HINT = "个人主题已达 50 个，请先移除一个再添加"
internal val themeId = Regex("[a-z][a-z0-9-]{0,63}")
internal val appearanceWriteLock = Mutex()

/** Keep the package's public label only. Paths, control characters and account fields are not labels. */
internal fun String.themeLabel() = trim().takeIf {
    it.length in 1..80 && it.none { ch -> ch in '\u202a'..'\u202e' || ch in '\u2066'..'\u2069' }
}?.publicMediaLabel()

internal data class PackageIdentity(val id: String, val name: String)

internal data class PersonalTheme(
    val palette: Palette,
    val generated: Boolean = false,
    val identity: PackageIdentity? = null
) {
    val slot get() = if (generated) "wallpaper" else "imported"
    val label get() = identity?.name ?: if (generated) "背景取色 · " + palette.colors.getValue("primary").hexColor()
        else "原导入主题"

    /** Legacy and background themes have no stable package ID. Deduplicate exactly equal samples only. */
    fun matches(other: PersonalTheme) = if (identity == null) this == other else identity.id == other.identity?.id
}

internal fun ThemePreview.personal(): PersonalTheme {
    val id = packageId?.takeIf { !generated && themeId.matches(it) }
    return PersonalTheme(palette, generated, id?.let { PackageIdentity(it, name.themeLabel() ?: "导入的主题") })
}

internal val AppearanceChoice.personalThemes: List<PersonalTheme> get() = buildList {
    imported?.let { add(PersonalTheme(it, identity = identity)) }
    generated?.let { add(PersonalTheme(it, generated = true)) }
    addAll(archived)
}

internal fun AppearanceChoice.current(entry: PersonalTheme) =
    preset == entry.slot && custom() == entry.palette && (entry.generated || entry.identity == identity)

/** Keep the original two quick slots readable by earlier app versions. Never evict another theme. */
internal fun AppearanceChoice.activate(entry: PersonalTheme): AppearanceChoice {
    val all = personalThemes
    require(all.size < THEME_LIMIT || all.any(entry::matches)) { THEME_LIMIT_HINT }
    val previous = if (entry.generated) generated?.let { PersonalTheme(it, generated = true) }
        else imported?.let { PersonalTheme(it, identity = identity) }
    val rest = (listOfNotNull(previous) + archived).filterNot(entry::matches)
    val mode = if (entry.palette.dark) "dark" else "light"
    return if (entry.generated) copy(mode, entry.slot, generated = entry.palette, archived = rest)
    else copy(mode, entry.slot, imported = entry.palette, identity = entry.identity, archived = rest)
}

/** Removing the selected entry falls back to classic blue. Never select a replacement without asking. */
internal fun AppearanceChoice.removeTheme(entry: PersonalTheme): AppearanceChoice {
    if (entry in archived) return copy(archived = archived - entry)
    if (entry !in personalThemes) return this
    val next = archived.firstOrNull { it.generated == entry.generated }
    val rest = archived.filterNot { it == next }
    val fallback = if (current(entry)) "bk" else preset
    return if (entry.generated) copy(preset = fallback, generated = next?.palette, archived = rest)
    else copy(preset = fallback, imported = next?.palette, identity = next?.identity, archived = rest)
}

private fun JSONObject.putIdentity(identity: PackageIdentity?) {
    if (identity != null) put("importId", identity.id).put("importName", identity.name)
}

internal fun JSONObject.themeIdentity(): PackageIdentity? {
    val id = (opt("importId") as? String)?.takeIf(themeId::matches) ?: return null
    val name = (opt("importName") as? String)?.themeLabel() ?: return null
    return PackageIdentity(id, name)
}

/** Store only normalized parameters. Keep the archive opaque until the settings page opens. */
internal fun JSONObject.writePersonalThemes(choice: AppearanceChoice) {
    putIdentity(choice.identity)
    if (choice.archived.isEmpty()) return
    val entries = JSONArray()
    for (item in choice.archived) entries.put(JSONObject().apply {
        put("palette", exportTheme(item.palette))
        put("generated", item.generated)
        putIdentity(item.identity)
    })
    put("archive", entries.toString())
}

internal fun AppearanceChoice.restorePersonalThemes(json: JSONObject): AppearanceChoice {
    val raw = json.opt("archive") as? String ?: return this
    val entries = try {
        JSONArray(raw)
    } catch (_: JSONException) {
        return this // An unreadable archive must not invalidate the quick slots.
    }
    val accepted = personalThemes.toMutableList()
    for (i in 0 until minOf(THEME_LIMIT, entries.length())) {
        if (accepted.size == THEME_LIMIT) break
        val item = entries.optJSONObject(i) ?: continue
        val value = item.opt("palette") as? String ?: continue
        val generated = item.opt("generated") as? Boolean ?: continue
        val palette = try {
            readThemePackage(value, restoring = true).palette
        } catch (_: JSONException) {
            continue // Recover the other independent entries.
        } catch (_: IllegalArgumentException) {
            continue
        }
        val theme = PersonalTheme(palette, generated, if (generated) null else item.themeIdentity())
        if (accepted.none(theme::matches)) accepted.add(theme)
    }
    return copy(archived = accepted.drop(personalThemes.size))
}

/** Export only the two public fields explicitly supplied for this file. Never reuse imported metadata. */
internal fun exportNamedTheme(palette: Palette, name: String, author: String): String {
    val publicName = requireNotNull(name.themeLabel()) { "主题名称无效" }
    return JSONObject(exportTheme(palette)).put("name", publicName).apply {
        if (author.isNotBlank()) put("author", requireNotNull(author.themeLabel()) { "主题作者无效" })
    }.toString(2)
}

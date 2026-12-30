package cn.flc.bk

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.bk_core.CollectionInfo

/** Resolve the same owner, source and historical period for both offline entry points.
 * Build the Sheet only on a click, so merely expanding the rail cannot trigger a request.
 */
internal data class ShelfLink(
    val owner: String, val kind: Kind, val card: CollectionInfo, val period: String = ""
) {
    val key get() = "$owner:sheet:$kind:${card.id}" + if (period.isEmpty()) "" else "@$period"
    val navigationKey get() = sheetDestination(key, kind == Kind.DAILY)

    fun open(model: BrowseModel, filter: String? = null, matchedOnly: Boolean = false) {
        if (owner != model.owner || owner != Catalog.owner) return
        model.open(Sheet(kind, card, period), filter = filter, matchedOnly = matchedOnly)
    }
}

internal fun SavedSheet.link(owner: String): ShelfLink? {
    val kind = shelf.snapshotKindFor(owner) ?: return null
    val raw = shelf.substringAfterLast(':')
    val id = raw.substringBefore('@')
    val period = raw.substringAfter('@', "")
    if (id.isBlank() || '@' in raw && (kind != Kind.RANK || period.isBlank() || '@' in period)) return null
    val label = if (kind == Kind.DAILY) "每日推荐 · $id" else title
    return ShelfLink(owner, kind, CollectionInfo(id, label, cover), period)
}

/** Never promote a public list to a private one by matching numeric IDs. Only the loaded
 * directory of the current login and that owner's complete snapshots are eligible.
 */
internal fun railLinks(owner: String, saved: List<SavedSheet>, account: AccountMusic?): List<ShelfLink> {
    val directory = account?.takeIf { it.loaded }?.lists.orEmpty()
    val favorite = account?.favorite?.listId
    val recent = saved.asSequence().mapNotNull { it.link(owner) }
        .filter { it.kind != Kind.USER || account != null && it.card.id != favorite }
    // List 0 can be opened read-only. Keep the positive-ID requirement on mutations.
    val personal = directory.asSequence().filter {
        (it.kind == "created" || it.kind == "collected") && (it.listId == "0" || safeId(it.listId))
    }
        .map { ShelfLink(owner, Kind.USER, it.asCard()) }.distinctBy { it.key }.toList()
    val keys = personal.mapTo(HashSet()) { it.key }
    // Only saved shortcuts are capped. The account directory is virtualized and ordered like the PC list.
    return personal + recent.filter { keys.add(it.key) }.take(6)
}

// Intentionally keep full directories in the presentation layer, never the saveable state.
internal data class RailLibrary(
    val selected: Int?, val activeSheet: String?, val signedIn: Boolean, val canCreate: Boolean,
    val playlists: List<ShelfLink>, val recent: List<ShelfLink>, val issue: LibraryIssue? = null
) {
    // The same library tab may or may not have a separate row for this login.
    val shortcut: Int? get() = when (selected) {
        1 -> selected.takeUnless { signedIn }
        2, 3 -> selected
        4, 6 -> selected.takeIf { signedIn }
        else -> null
    }
}

/** Read only data already available for the current browser. Hover must not refresh or log in. */
@Composable
internal fun rememberRailLibrary(model: BrowseModel, favoritesOnly: Boolean): RailLibrary {
    val directory by model.cached.collectAsStateWithLifecycle()
    val saved = directory.value.orEmpty()
    val account = model.accountMusic
    val (playlists, recent) = remember(model, saved, account?.lists, account?.loaded) {
        val links = railLinks(model.owner, saved, account)
        val loaded = account?.takeIf { it.loaded }?.lists.orEmpty().map { it.listId }.toSet()
        links.partition { it.kind == Kind.USER && it.card.id in loaded }
    }
    val sheet = model.sheet?.navigationKey
    return RailLibrary(model.libraryPage.takeIf { it != 6 || favoritesOnly }, sheet, model.signedIn,
        account?.editable == true && !model.disconnected, playlists, recent, directory.issue)
}

/** Only a visible destination owns the rail marker. In particular, opening a detail
 * must not leave the source page or the parent library selected behind it.
 */
internal fun RailLibrary.activeKey(destination: Int?, profile: RailProfileTarget): String? {
    activeSheet?.let { return it }
    return when (destination) {
        0 -> "home"
        2 -> shortcut?.let { "shelf:$it" } ?: "music"
        3 -> when (profile) {
            RailProfileTarget.Mine -> "mine"
            RailProfileTarget.Account -> "account"
            RailProfileTarget.Settings -> "settings"
        }
        else -> null
    }
}

/** Both rail widths share all account rows and their stable keys. The extra saved
 * shortcuts stay separate from the full directory, even for matching numeric IDs.
 */
internal fun LazyListScope.libraryRail(
    data: RailLibrary, expanded: Boolean, choose: (Int) -> Unit,
    create: () -> Unit, open: (ShelfLink) -> Unit
) {
    fun shortcut(id: Int, title: String, icon: @Composable () -> Unit) {
        item("shelf:$id") {
            RailRow("shelf:$id", title, { choose(id) }, icon = icon)
        }
    }
    if (!data.signedIn) shortcut(1, "本机喜欢") { Icon(Icons.Default.FavoriteBorder, null) }
    shortcut(2, "最近播放") { Icon(ActionIcons.history, null) }
    shortcut(3, "离线歌单") { Icon(ActionIcons.offline, null) }
    if (data.signedIn) shortcut(4, "账号歌单") { RailIcon(R.drawable.bk_sidebar_list) }

    fun links(rows: List<ShelfLink>) {
        items(rows, key = { it.navigationKey }, contentType = { "playlist" }) { link ->
            val period = if (link.period.isEmpty()) "" else " · ${link.period}"
            RailRow(link.navigationKey, link.card.title + period, { open(link) }) {
                RailIcon(R.drawable.bk_sidebar_list)
            }
        }
    }
    links(data.playlists)
    if (data.signedIn && data.canCreate) item("create") {
        RailRow("create", "新建歌单", create) { RailIcon(R.drawable.bk_sidebar_add) }
    }
    if (expanded) data.issue?.let { issue ->
        item("issue") { LibraryReadNotice(issue, Modifier.padding(horizontal = 12.dp)) }
    }
    if (expanded && data.recent.isNotEmpty()) item("recent-heading") {
        Text("快捷访问", Modifier.padding(horizontal = 15.dp, vertical = 8.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
    }
    links(data.recent)
}

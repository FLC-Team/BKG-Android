package cn.flc.bk

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
)

/** Read only data already available for the current browser. Hover must not refresh or log in. */
@Composable
internal fun rememberRailLibrary(model: BrowseModel, inLibrary: Boolean): RailLibrary {
    val directory by model.cached.collectAsStateWithLifecycle()
    val saved = directory.value.orEmpty()
    val account = model.accountMusic
    val (playlists, recent) = remember(model, saved, account?.lists, account?.loaded) {
        val links = railLinks(model.owner, saved, account)
        val loaded = account?.takeIf { it.loaded }?.lists.orEmpty().map { it.listId }.toSet()
        links.partition { it.kind == Kind.USER && it.card.id in loaded }
    }
    val sheet = model.sheet?.navigationKey
    return RailLibrary(model.libraryPage.takeIf { inLibrary && sheet == null }, sheet, model.signedIn,
        account?.editable == true && !model.disconnected, playlists, recent, directory.issue)
}

@Composable
private fun Shortcut(
    label: String, active: Boolean, icon: ImageVector, action: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tint = if (active) colors.primary else colors.onSurface
    Surface(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
            .semantics { selected = active }.clickable(role = Role.Button, onClick = action),
        color = if (active) colors.primary.copy(alpha = .1f) else colors.surface
    ) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PageIcon(icon, null, tint = if (active) tint else colors.onSurfaceVariant)
            Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis, color = tint,
                style = MaterialTheme.typography.bodyMedium, fontWeight = if (active) FontWeight.Medium else FontWeight.Normal)
        }
    }
}

/** Use the navigation key, not the label or the numeric ID. A public snapshot and a
 * private playlist with the same number must still open different details.
 */
private fun LazyListScope.links(
    title: String, rows: List<ShelfLink>, current: String?, open: (ShelfLink) -> Unit
) {
    if (rows.isEmpty()) return
    item("heading:$title") {
        Text(title, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
    }
    items(rows, key = { it.navigationKey }, contentType = { "playlist" }) { link ->
        val period = if (link.period.isEmpty()) "" else " · ${link.period}"
        Shortcut(link.card.title + period, current == link.navigationKey, ActionIcons.list) { open(link) }
    }
}

internal fun LazyListScope.libraryRail(
    data: RailLibrary, choose: (Int) -> Unit, create: () -> Unit, open: (ShelfLink) -> Unit
) {
    item("shelves") {
        HorizontalDivider(Modifier.padding(vertical = 8.dp),
            color = MaterialTheme.colorScheme.onSurface.copy(.10f))
        val favorites = if (data.signedIn) 6 else 1
        Shortcut(if (data.signedIn) "我喜欢" else "本机喜欢", data.selected == favorites,
            Icons.Default.Favorite) { choose(favorites) }
        Shortcut("最近播放", data.selected == 2, ActionIcons.history) { choose(2) }
        Shortcut("离线歌单", data.selected == 3, ActionIcons.offline) { choose(3) }
        if (data.signedIn) {
            Shortcut("账号歌单", data.selected == 4, ActionIcons.list) { choose(4) }
            if (data.canCreate) Shortcut("新建歌单", false, Icons.Default.Add, create)
        }
        data.issue?.let { LibraryReadNotice(it, Modifier.padding(start = 12.dp)) }
    }
    links("快捷访问", data.recent, data.activeSheet, open)
    links("我的歌单", data.playlists, data.activeSheet, open)
}

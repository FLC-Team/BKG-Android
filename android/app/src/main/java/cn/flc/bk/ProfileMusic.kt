package cn.flc.bk

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.player.Track
import uniffi.bk_core.CollectionInfo

internal data class ProfileSummary(
    val signedIn: Boolean, val nickname: String? = null, val signature: String? = null,
    val latest: Track? = null, val favorites: Int? = null, val history: Int? = null, val offline: Int? = null
)

/** Only subscribe while the music page is visible. A missing read is distinct from a confirmed zero. */
@Composable
internal fun ProfilePage(
    model: BrowseModel, position: LazyListState, profile: () -> Unit,
    settings: () -> Unit, search: () -> Unit, openMusic: (Int?) -> Unit
) {
    val history by model.recentPreview.collectAsStateWithLifecycle()
    val saved by model.offlineLists.collectAsStateWithLifecycle()
    val account = model.accountMusic
    val directory = remember(model.owner, saved.value, account?.loaded, account?.lists, account?.heartId,
        account?.hearts.isNullOrEmpty()) {
        profileLists(model.owner, account, saved.value)
    }
    val favorites = if (model.signedIn) account?.takeIf { it.verified }?.hearts?.size else {
        val likes by model.likes.collectAsStateWithLifecycle()
        likes.takeIf { it.available }?.value?.size
    }
    val fields = model.actions?.profile
    val summary = ProfileSummary(model.signedIn, fields?.nickname ?: model.profile?.nickname, fields?.signature,
        history.value?.tracks?.firstOrNull(), favorites, history.takeIf { it.available }?.value?.count,
        directory.offlineCount.takeIf { saved.available })
    var showRecent by rememberSaveable { mutableStateOf(true) }
    var showLists by rememberSaveable { mutableStateOf(true) }
    var tab by rememberSaveable(model.owner) {
        mutableStateOf(if (model.signedIn) ProfileTab.Created else ProfileTab.Recent)
    }
    MySpace(position, summary, { AccountAvatar(model, Modifier.fillMaxSize()) }, profile, settings, search,
        openMusic, { it.open(model) }, { model.open(Sheet(Kind.CLOUD, CollectionInfo("files", "我的云盘", ""))) }) {
        item("recent") {
            ProfileSection("最近播放", null, showRecent, { showRecent = !showRecent }) { openMusic(2) }
            if (showRecent) RecentCovers(history, model::play)
        }
        item("playlists") {
            ProfileSection("歌单", directory.total, showLists, { showLists = !showLists }) {
                openMusic(if (model.signedIn) 4 else 3)
            }
        }
        if (showLists) {
            val rows = directory.rows(tab)
            item("filters") {
                PlaylistTabs(model, directory, tab) { tab = it }
                if (tab == ProfileTab.Recent) saved.issue?.let { LibraryReadNotice(it) }
                else if (account != null) AccountStatus(model, account)
                if (rows == null) {
                    if (tab == ProfileTab.Recent && saved.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else if (tab != ProfileTab.Recent && account?.busy == false) {
                        TextButton({ model.refreshLists() }, enabled = !model.disconnected) { Text("加载账号歌单") }
                    }
                } else if (rows.isEmpty()) {
                    Subtitle(if (tab == ProfileTab.Recent) "还没有最近打开的歌单" else "还没有${tab.title}的歌单")
                }
            }
            items(rows.orEmpty(), key = { it.link.key }) { row ->
                ProfilePlaylistRow(row) { row.link.open(model) }
            }
        }
    }
}

/** Keep the three primary shortcuts above the fold, including in short split-screen panes. */
@Composable
internal fun MySpace(
    position: LazyListState, summary: ProfileSummary, avatar: @Composable () -> Unit,
    profile: () -> Unit, settings: () -> Unit, search: () -> Unit, openMusic: (Int?) -> Unit,
    openRank: (ListeningPeriod) -> Unit, cloud: () -> Unit, content: LazyListScope.() -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxHeight < 425.dp * scale || maxWidth < 315.dp * scale
        val inset = if (compact) 10.dp else 17.dp
        Column {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = inset, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.heightIn(min = 48.dp).clickable(role = Role.Button) { position.requestScrollToItem(0) }
                    .semantics { heading() }, contentAlignment = Alignment.Center) {
                    Text("音乐", fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                    Box(Modifier.align(Alignment.BottomCenter).size(24.dp, 3.dp).background(colors.onSurface, CircleShape))
                }
                Text("关注", Modifier.padding(start = if (compact) 10.dp else 26.dp)
                    .clickable(role = Role.Button) { if (summary.signedIn) openMusic(5) else profile() }
                    .padding(vertical = 11.dp), fontSize = 18.sp)
                Spacer(Modifier.weight(1f))
                IconButton(search) { PageSearchIcon("搜索音乐") }
                if (this@BoxWithConstraints.maxWidth >= 168.dp + 100.dp * scale) IconButton(profile) { PageAccountIcon("个人资料") }
                IconButton(settings) { Icon(Icons.Default.Menu, "设置", Modifier.size(23.dp)) }
            }
            RevealColumn(Modifier.fillMaxSize(), position, contentPadding = PaddingValues(inset, 10.dp)) {
                item("profile") {
                    ProfileCard(summary, compact, avatar, profile) { openMusic(2) }
                }
                if (!compact) item("storage") {
                    StorageLinks({ openMusic(0) }, if (summary.signedIn) cloud else profile)
                }
                item("shortcuts") {
                    CompositionLocalProvider(LocalPageSurface provides settingsPanelColor) {
                        MusicShortcuts(summary, profile, openMusic, openRank)
                    }
                }
                if (compact) item("storage") {
                    StorageLinks({ openMusic(0) }, if (summary.signedIn) cloud else profile)
                }
                content()
            }
        }
    }
}

@Composable
private fun Modifier.profileCard() = fillMaxWidth().padding(bottom = 9.dp).scrollReveal()
    .clip(RoundedCornerShape(15.dp)).background(settingsPanelColor)

@Composable
private fun ProfileCard(
    summary: ProfileSummary, compact: Boolean, avatar: @Composable () -> Unit, profile: () -> Unit, history: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.profileCard().background(Brush.horizontalGradient(listOf(colors.primary.copy(.045f), Color.Transparent)))
        .clickable(role = Role.Button, onClickLabel = "账号与登录", onClick = profile)
        .padding(if (compact) 12.dp else 17.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(if (compact) 46.dp else 62.dp).border(2.dp, Color.White.copy(.74f), CircleShape)
            .padding(2.dp).clip(CircleShape)) { avatar() }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(summary.nickname?.takeIf { summary.signedIn && it.isNotBlank() }
                    ?: if (summary.signedIn) "已登录" else "访客",
                    Modifier.weight(1f, fill = false), fontSize = if (compact) 17.sp else 20.sp,
                    fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                SettingsChevron()
            }
            Text(if (summary.signedIn) summary.signature?.takeIf { it.isNotBlank() } ?: "个人资料与账号管理"
                else "本机授权、扫码或短信登录", Modifier.padding(top = 4.dp), color = colors.onSurfaceVariant,
                fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (!compact && summary.latest != null) {
            Box(Modifier.size(70.dp, 76.dp).clickable(role = Role.Button, onClick = history)) {
                Cover(summary.latest, Modifier.align(Alignment.Center).rotate(5f).size(56.dp)
                    .border(2.dp, Color.White.copy(.8f), RoundedCornerShape(9.dp)).padding(2.dp), themed = true)
                Text("最近听", Modifier.align(Alignment.BottomStart).rotate(-7f)
                    .background(Color(0xFFAB5F2E), RoundedCornerShape(7.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
                    color = Color.White, fontSize = 10.sp, lineHeight = 15.sp, maxLines = 1)
            }
        }
    }
}

@Composable
private fun StorageLinks(local: () -> Unit, cloud: () -> Unit) {
    @Composable
    fun RowScope.link(icon: ImageVector, title: String, detail: String, action: () -> Unit) {
        Column(Modifier.weight(1f).clickable(role = Role.Button, onClick = action)
            .padding(horizontal = 16.dp, vertical = 11.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.primary)
                Text(title, Modifier.padding(start = 5.dp), fontSize = 15.sp)
            }
            Text(detail, Modifier.padding(top = 3.dp), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Row(Modifier.profileCard(), verticalAlignment = Alignment.CenterVertically) {
        link(MenuIcons.folder, "本地音乐", "扫描与管理歌曲", local)
        VerticalDivider(Modifier.height(32.dp), color = MaterialTheme.colorScheme.onSurface.copy(.09f))
        link(MenuIcons.music, "我的云盘", "查看云盘歌曲", cloud)
    }
}

@Composable
private fun MusicShortcuts(
    summary: ProfileSummary, profile: () -> Unit, openMusic: (Int?) -> Unit, openRank: (ListeningPeriod) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    @Composable
    fun shortcut(icon: ImageVector, title: String, caption: String?, modifier: Modifier,
                 label: String? = null, action: () -> Unit) {
        Column(modifier.clickable(role = Role.Button, onClickLabel = label, onClick = action)
            .then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier)
            .padding(vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, Modifier.size(22.dp),
                tint = if (icon == Icons.Default.Favorite) Color(0xFFFF505C) else colors.primary.copy(.77f))
            Text(title, Modifier.padding(top = 7.dp).favoriteTitle(icon == Icons.Default.Favorite),
                textAlign = TextAlign.Center, maxLines = 2,
                fontSize = 13.sp, lineHeight = 17.sp, overflow = TextOverflow.Ellipsis)
            Text(caption ?: "—", Modifier.padding(top = 3.dp), color = colors.onSurfaceVariant,
                fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    BoxWithConstraints(Modifier.profileCard()) {
        val split = maxWidth < 250.dp || maxWidth < 265.dp * LocalDensity.current.fontScale
        Column {
            Row(Modifier.fillMaxWidth()) {
                shortcut(Icons.Default.Favorite, "我喜欢", summary.favorites?.toString(), Modifier.weight(1f)) {
                    openMusic(if (summary.signedIn) 6 else 1)
                }
                if (!split) shortcut(ActionIcons.offline, "离线歌单", summary.offline?.toString(), Modifier.weight(1f)) {
                    openMusic(3)
                }
                Box(Modifier.weight(1f)) {
                    var choosing by remember(summary.signedIn) { mutableStateOf(false) }
                    shortcut(ActionIcons.ranking, "听歌排行", "周 / 总", Modifier.fillMaxWidth()) {
                        if (summary.signedIn) choosing = true else profile()
                    }
                    if (choosing) ActionSheet("听歌排行", { choosing = false }) {
                        MenuGrid(ListeningPeriod.entries.map { period ->
                            val icon = if (period == ListeningPeriod.Week) ActionIcons.history else ActionIcons.ranking
                            MenuAction(period.title, icon) {
                                choosing = false
                                openRank(period)
                            }
                        })
                    }
                }
                shortcut(ActionIcons.history, "历史记录", summary.history?.toString(), Modifier.weight(1f)) { openMusic(2) }
                if (!split) shortcut(MenuIcons.music, "全部", "音乐库", Modifier.weight(1f), "我的音乐") { openMusic(null) }
            }
            if (split) Row(Modifier.fillMaxWidth()) {
                TextButton({ openMusic(3) }, Modifier.weight(1f)) { Text("离线歌单") }
                TextButton({ openMusic(null) }, Modifier.weight(1f)) { Text("我的音乐") }
            }
        }
    }
}

@Composable
private fun ProfileSection(title: String, count: Int?, expanded: Boolean, toggle: () -> Unit, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(top = 4.dp).scrollReveal(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable(role = Role.Button, onClick = toggle)
            .semantics {
                heading()
                stateDescription = if (expanded) "已展开" else "已收起"
            },
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.ArrowDropDown, null, Modifier.size(18.dp).rotate(if (expanded) 0f else -90f),
                tint = colors.onSurfaceVariant.copy(.55f))
            Text(title, fontSize = 18.sp, fontWeight = FontWeight.Medium)
            if (count != null) Text("  $count", fontSize = 15.sp, color = colors.onSurfaceVariant)
        }
        IconButton(open) { Icon(SettingsIcons.next, "查看全部$title", Modifier.size(18.dp), colors.onSurfaceVariant) }
    }
}

@Composable
private fun RecentCovers(history: LibraryRead<RecentPreview>, play: (Track) -> Unit) {
    history.issue?.let { LibraryReadNotice(it) }
    val songs = history.value?.tracks
    val scroll = rememberLazyListState()
    val viewport = rememberRevealViewport(scroll)
    when {
        history.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
        songs == null -> return
        songs.isEmpty() -> Subtitle("还没有播放记录")
        else -> LazyRow(Modifier.fillMaxWidth().padding(vertical = 5.dp), scroll,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(songs, key = { it.id }) { song ->
                Column(Modifier.width(86.dp).scrollReveal(viewport).coverClick(enabled = !song.unavailable,
                    onClickLabel = "播放${song.title}") { play(song) }) {
                    Box(Modifier.size(86.dp).clip(RoundedCornerShape(11.dp))) {
                        Cover(song, Modifier.matchParentSize(), themed = true)
                        Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                            0.5f to Color.Transparent, 1f to Color.Black.copy(.43f))))
                        Text(if (song.unavailable) "不可播放" else "单曲",
                            Modifier.background(Color.Black.copy(.42f), RoundedCornerShape(bottomEnd = 6.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            color = Color.White, fontSize = 10.sp, lineHeight = 14.sp)
                        if (!song.unavailable) Icon(ActionIcons.play, null, Modifier.align(Alignment.BottomEnd)
                            .padding(5.dp).size(16.dp), tint = Color.White)
                    }
                    Text(song.title, Modifier.padding(top = 6.dp), fontSize = 14.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

internal enum class ProfileTab(val title: String) { Created("自建"), Collected("收藏"), Recent("最近") }
internal data class ProfilePlaylist(val link: ShelfLink, val savedCount: Int?)
internal data class ProfileLists(
    val created: List<ProfilePlaylist>?, val collected: List<ProfilePlaylist>?, val recent: List<ProfilePlaylist>?,
    val total: Int?, val offlineCount: Int?
) {
    fun rows(tab: ProfileTab) = when (tab) {
        ProfileTab.Created -> created
        ProfileTab.Collected -> collected
        ProfileTab.Recent -> recent
    }
}

/** Saved lists keep their visitation order. Match counts by full shelf key, including owner and source,
 * so a public playlist can never be mistaken for a private one with the same numeric ID.
 */
internal fun profileLists(owner: String, account: AccountMusic?, saved: List<OfflineList>?): ProfileLists {
    val favorite = account?.favorite?.listId ?: account?.heartId
    val snapshots = saved?.let { offlineLists(owner, it) }
    val offlineCount = snapshots?.size?.plus(if (account?.hearts.isNullOrEmpty()) 0 else 1)
    val recent = snapshots?.filter {
        it.link.kind == Kind.PLAYLIST || it.link.kind == Kind.USER && account != null && it.link.card.id != favorite
    }?.distinctBy { it.link.key }?.map { ProfilePlaylist(it.link, it.entries) }
    val counts = recent.orEmpty().associate { it.link.key to it.savedCount }
    // A failed refresh disables editing but leaves the last known directory readable.
    val directory = account?.takeIf { it.loaded || it.lists.isNotEmpty() }?.lists
    fun group(kind: String) = directory?.filter {
        it.kind == kind && (it.listId == "0" || safeId(it.listId))
    }?.distinctBy { it.listId }?.map {
        val link = ShelfLink(owner, Kind.USER, it.asCard())
        ProfilePlaylist(link, counts[link.key])
    }
    val created = group("created")
    val collected = group("collected")
    val total = if (account == null) recent?.size else if (created != null && collected != null)
        created.size + collected.size else null
    return ProfileLists(created, collected, recent, total, offlineCount)
}

@Composable
private fun PlaylistTabs(model: BrowseModel, directory: ProfileLists, tab: ProfileTab, choose: (ProfileTab) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val account = model.accountMusic
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (option in ProfileTab.entries) {
                if (account == null && option != ProfileTab.Recent) continue
                val active = option == tab
                val count = directory.rows(option)?.size
                Box(Modifier.heightIn(min = 48.dp).clip(CircleShape)
                    .clickable(role = Role.Tab) { choose(option) }.semantics { selected = active },
                    contentAlignment = Alignment.Center) {
                    Text(option.title + (count?.let { " $it" } ?: ""),
                        Modifier.background(if (active) settingsPanelColor else Color.Transparent, CircleShape)
                            .padding(horizontal = 13.dp, vertical = 6.dp),
                        color = if (active) colors.onSurface else colors.onSurfaceVariant, fontSize = 14.sp)
                }
            }
        }
        if (account != null) {
            IconButton({ model.prompt = PlaylistPrompt.Create },
                enabled = account.editable && !model.disconnected && model.prompt == null) {
                Icon(Icons.Default.Add, "新建歌单", Modifier.size(21.dp))
            }
            IconButton({ model.refreshLists() }, enabled = !account.busy && !model.disconnected) {
                Icon(Icons.Default.Refresh, "刷新账号歌单", Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun ProfilePlaylistRow(row: ProfilePlaylist, open: () -> Unit) {
    val card = row.link.card
    Row(Modifier.fillMaxWidth().scrollReveal().clip(RoundedCornerShape(10.dp)).coverClick(onClick = open)
        .padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        PageCover(card, Modifier.size(51.dp))
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(card.title, Modifier.pageTitle(card), fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            row.savedCount?.let { Subtitle("已保存 $it 首") }
        }
        SettingsChevron()
    }
}

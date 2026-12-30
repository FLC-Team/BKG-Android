package cn.flc.bk

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import cn.flc.bk.player.*
import kotlinx.coroutines.launch
import uniffi.bk_core.CollectionInfo

@Composable
fun Eyebrow(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(text, color = color, fontSize = 10.sp, lineHeight = 15.sp, letterSpacing = 1.7.sp)
}

@Composable
fun PageTitle(en: String, title: String, actions: @Composable RowScope.() -> Unit = {}) {
    val style = LocalDesktopStyle.current
    Row(Modifier.fillMaxWidth().padding(top = style.space("sm", 10), bottom = style.space("md", 17)).scrollReveal(),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Eyebrow(en)
            Text(buildAnnotatedString {
                append(title)
                withStyle(SpanStyle(MaterialTheme.colorScheme.primary)) { append(".") }
            }, modifier = Modifier.fillMaxWidth().songTopTitle(), fontWeight = FontWeight.SemiBold,
                fontSize = style.fontSize("2xl", 30), lineHeight = style.lineHeight("2xl", 42),
                overflow = TextOverflow.Ellipsis,
                maxLines = if ("font-size-2xl" in style.sizes) 2 else 1)
        }
        actions()
    }
}

@Composable
fun Section(en: String, label: String, more: String? = null, openLink: Boolean = false, action: () -> Unit = {}) {
    val style = LocalDesktopStyle.current
    val above = style.sizes["spacing-lg"]?.dp ?: style.space("md", 22)
    val headingSize = style.fontSize("xl", 21)
    Layout(modifier = Modifier.fillMaxWidth().padding(top = above, bottom = style.space("sm", 12)).scrollReveal(), content = {
        Column {
            Eyebrow(en)
            Text(label, Modifier.fillMaxWidth(), fontSize = headingSize, fontWeight = FontWeight.Medium,
                lineHeight = style.lineHeight("xl", 32))
        }
        if (more != null) TextButton(action) {
            if (openLink) PageLinkLabel(more) else Text(more)
        }
    }) { items, constraints ->
        // Reserve the real action width, including the touch target. A large heading that
        // cannot fit beside it gets the full pane, with the action on its own trailing row.
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val button = items.getOrNull(1)?.measure(loose)
        val gap = if (button == null) 0 else style.space("sm", 8).roundToPx()
        val remaining = (constraints.maxWidth - (button?.width ?: 0) - gap).coerceAtLeast(0)
        // Font fallback can make the final CJK paragraph wider than its intrinsic measurement.
        // Budget one em per character and give large type the full width on narrow phones.
        val largeOnPhone = constraints.maxWidth <= 320.dp.roundToPx() && headingSize.value * fontScale >= 32f
        val labelWidth = maxOf(headingSize.toPx(), headingSize.value * fontScale * density) * label.length
        val stack = button != null && (largeOnPhone || labelWidth > remaining ||
            items[0].maxIntrinsicWidth(Constraints.Infinity) > remaining)
        val heading = items[0].measure(if (stack) loose else loose.copy(maxWidth = remaining))
        val sectionWidth = if (stack) maxOf(heading.width, button?.width ?: 0) else heading.width + (button?.width ?: 0) + gap
        val sectionHeight = if (stack) heading.height + (button?.height ?: 0) else maxOf(heading.height, button?.height ?: 0)
        val width = constraints.constrainWidth(sectionWidth)
        val height = constraints.constrainHeight(sectionHeight)
        layout(width, height) {
            heading.placeRelative(0, if (stack) 0 else (height - heading.height) / 2)
            button?.placeRelative(width - button.width, if (stack) heading.height else (height - button.height) / 2)
        }
    }
}

@Composable
fun Home(model: BrowseModel, state: LazyListState, search: (String) -> Unit, profile: () -> Unit,
         showCharts: () -> Unit, library: () -> Unit, showing: Boolean = true) {
    val daily = model.signedIn
    val density = LocalDensity.current
    val preload = with(density) { 168.dp.roundToPx() }
    val nearby by remember(state, daily, preload) {
        derivedStateOf {
            val layout = state.layoutInfo
            val visible = layout.visibleItemsInfo
            val last = visible.lastOrNull()
            val next = last != null && last.offset + last.size <= layout.viewportEndOffset + preload
            val keys = visible.mapNotNull { it.key as? String }
            HomeRegions(
                picks = daily && (keys.any { it.startsWith("picks:") } || next && last?.key == "features"),
                // The guest feature points to the first chart. A signed-in home does not need
                // public charts until their rows or the immediately preceding section approach.
                charts = !daily || keys.any { it.startsWith("charts:") } ||
                    next && last?.key in setOf("rotation:covers", "picks:end")
            )
        }
    }
    LifecycleStartEffect(model, showing) {
        model.homeVisibility(showing)
        onStopOrDispose { model.homeVisibility(false) }
    }
    LifecycleStartEffect(model, showing, nearby) {
        model.homeViewport(showing && nearby.picks)
        model.discovery.chartVisibility(showing && nearby.charts)
        onStopOrDispose {
            model.homeViewport(false)
            model.discovery.chartVisibility(false)
        }
    }
    val cards by model.rotation.collectAsStateWithLifecycle()
    val rotation = cards.value ?: HomeRotation()
    val songs = rotation.tracks
    val charts = model.ranks
    val style = LocalDesktopStyle.current
    val motion = showing && LocalWindowMotion.current
    val scope = rememberCoroutineScope()
    val picks = if (daily) model.homePicks else null
    val seeds = daily && model.pickSeeds.isNotEmpty()
    val verified = model.accountMusic?.verified == true
    BoxWithConstraints {
        val side = maxWidth >= 740.dp && density.fontScale <= 1.35f
        val columns = homeColumns(maxWidth.value, density.fontScale)
        val gap = style.space("sm", 12)
        val chartColumns = if (maxWidth >= 670.dp && density.fontScale < 1.5f) 2 else 1
        RevealColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(if (side) 32.dp else 20.dp, 12.dp)) {
            item("features") {
                PageTitle("YOUR DAILY SOUNDTRACK", "今日音乐") {
                    IconButton({ search("") }) { PageSearchIcon() }
                    IconButton(profile) { PageAccountIcon("我的") }
                }
                val featured = charts.cards.firstOrNull()
                val data = model.dailyFeed.data
                val day = if (daily) model.dailyFeed.date.toString() else null
                val cover = if (daily) data.tracks.firstOrNull { it.artwork.isNotBlank() }
                    else featured?.let { Track(it.id, it.title, artwork = it.cover) }
                val action: () -> Unit = {
                    if (daily) model.openToday()
                    else if (featured != null) model.open(Sheet(Kind.RANK, featured)) else {
                        // In guest mode the charts follow the hero and any local listening history.
                        val heading = 1 + (if (cards.issue == null) 0 else 1) + (if (songs.isEmpty()) 0 else 2)
                        showCharts()
                        scope.launch {
                            if (motion) state.animateScrollToItem(heading) else state.scrollToItem(heading)
                        }
                    }
                }
                val fm: () -> Unit = {
                    if (daily) model.open(Sheet(Kind.FM, CollectionInfo("fm", "私人 FM", ""))) else library()
                }
                val label = if (daily) when {
                    data.count > 0 -> "今日精选 · ${data.count} 首"
                    data.loading -> "正在准备日推"
                    data.error != null -> "查看今日推荐"
                    data.page > 0 -> "今日暂无推荐"
                    else -> "开启今日歌单"
                } else featured?.title
                if (side) {
                    Row(Modifier.height(264.dp * density.fontScale.coerceAtLeast(1f)),
                        horizontalArrangement = Arrangement.spacedBy(style.space("md", 16))) {
                        DailyFeature(Modifier.weight(1.8f).fillMaxHeight(), label, cover, daily, day, action)
                        RadioFeature(Modifier.weight(1f).fillMaxHeight(), true, daily, fm)
                    }
                } else {
                    DailyFeature(Modifier.fillMaxWidth(), label, cover, daily, day, action)
                    Spacer(Modifier.height(style.space("md", 13)))
                    RadioFeature(Modifier.fillMaxWidth(), false, daily, fm)
                }
                if (daily) Row(Modifier.fillMaxWidth().padding(top = gap),
                    horizontalArrangement = Arrangement.spacedBy(gap)) {
                    OutlinedButton(model::browseDays, Modifier.weight(1f)) { Text("往期日推") }
                    FilledTonalButton({
                        if (seeds) model.open(Sheet(Kind.CURATED, CollectionInfo("curated", "为你精选", "")))
                        else model.prompt = PlaylistPrompt.Favorite
                    }, Modifier.weight(1f)) { Text(if (seeds) "精选歌单" else "我喜欢") }
                }
            }
            if (picks != null) homePicks(
                picks, seeds, verified, model.accountMusic?.busy == true, columns, gap, motion,
                model.allPicks, { model.allPicks = !model.allPicks }, model::refreshPicks,
                { if (verified) model.openToday() else model.prompt = PlaylistPrompt.Favorite },
                { song, action -> model.selectPick(picks.tracks, song, action, search) }
            )
            cards.issue?.let { issue ->
                item("rotation:retry") { LibraryReadNotice(issue) }
            }
            if (songs.isNotEmpty()) {
                item("rotation:header") {
                    Section("BACK IN ROTATION", if (rotation.recent) "最近常听" else "本地音乐",
                        "音乐库", openLink = true, action = library)
                }
                item("rotation:covers") {
                    HomeSongRow(songs.take(columns), columns, gap, false) { song, _ -> model.play(song) }
                }
            }
            homeCharts(charts, chartColumns, style.space("md", 14), motion, model.allCharts,
                { model.allCharts = !model.allCharts }, showCharts, model::charts,
                { model.open(Sheet(Kind.RANK, it)) })
        }
    }
}

private data class HomeRegions(val picks: Boolean, val charts: Boolean)

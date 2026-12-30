package cn.flc.bk

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.center
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.compose.LifecycleStartEffect
import cn.flc.bk.player.LocalPlayerMotion
import cn.flc.bk.player.Track
import cn.flc.bk.player.lowMemoryPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import uniffi.bk_core.CollectionInfo

private data class ArtKey(val id: String, val title: String, val cover: String, val image: Boolean)
private fun CollectionInfo.key(image: Boolean) = ArtKey(id, title, cover, image)
private object SearchGlyph
private object AccountGlyph
private object SettingsBackGlyph
private object FavoriteLabel
private data class DailyKey(val day: String, val image: Boolean)
internal val LocalPageSurface = compositionLocalOf { Color.Transparent }

private class Origin(val box: Rect, val painter: Painter?, val angle: Float, val surface: Color)
private class Element(val key: Any, val owner: Page, val angle: Float) {
    var surface = Color.Transparent
    var coordinates: LayoutCoordinates? = null
    var layer: GraphicsLayer? = null
    var painter: Painter? = null
    var drawn: Rect? = null
    var drawnAngle = angle

    fun bounds(): Rect? {
        val at = coordinates?.takeIf { it.isAttached && !it.boundsInRoot().isEmpty } ?: return null
        return Rect(at.positionInRoot(), at.size.toSize())
    }
}

/** Freeze the pane before LazyColumn recycles its children. A saved RenderNode alone
 * would point at empty or rebound rows. The thumbnail is bounded and never leaves memory.
 */
private class ExitFrame(val offset: Offset, val direction: Int, val size: IntSize) {
    var image by mutableStateOf<ImageBitmap?>(null)
        private set

    fun capture(
        source: GraphicsLayer, buffer: GraphicsLayer, scope: CoroutineScope,
        density: Density, layout: LayoutDirection, limit: Int
    ) {
        val factor = minOf(1f, limit.toFloat() / maxOf(size.width, size.height))
        // Start the copy while the old display list is valid. On Android 8 the result
        // can arrive asynchronously, so don't block the first draw waiting for it.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val scaled = IntSize((size.width * factor).roundToInt().coerceAtLeast(1),
                    (size.height * factor).roundToInt().coerceAtLeast(1))
                buffer.record(density, layout, scaled) {
                    withTransform({ scale(factor, factor, Offset.Zero) }) { drawLayer(source) }
                }
                image = buffer.toImageBitmap()
            } catch (_: IllegalStateException) {
                // Surface loss during a resize leaves the independent entrance intact.
            } finally {
                if (!buffer.isReleased) buffer.record(density, layout, IntSize(1, 1)) {}
            }
        }
    }
}

private class Page(val order: Int, previous: Page?) {
    val elements = mutableSetOf<Element>()
    var from by mutableStateOf(previous?.snapshot().orEmpty())
    val progress = Animatable(0f)
    var root: LayoutCoordinates? = null
    var exit by mutableStateOf(previous?.root?.takeIf { it.isAttached }?.let { at ->
        ExitFrame(at.positionInRoot(), if (order < previous.order) -1 else 1, at.size)
    })

    fun snapshot(): Map<Any, Origin> = buildMap {
        for (element in elements) {
            val bounds = element.bounds() ?: continue
            put(element.key, Origin(element.drawn ?: bounds, element.painter, element.drawnAngle, element.surface))
        }
    }
}

private class PageHistory { var current: Page? = null }
private val LocalPage = compositionLocalOf<Page?> { null }
private val LocalOuterPage = compositionLocalOf<Page?> { null }

/** Content fades and slides independently of the registered artwork and glyphs. Moving
 * only the drawing keeps both the destination coordinates and input layout stable.
 */
@Composable
internal fun PageElements(
    destination: Any?, enabled: Boolean, modifier: Modifier, inherit: Boolean = false,
    order: Int = destination as? Int ?: 0,
    content: @Composable BoxScope.() -> Unit
) {
    val duration = if (enabled && LocalPlayerMotion.current) motionDuration(420) else 0
    val history = remember { PageHistory() }
    val density = LocalDensity.current
    val layout = LocalLayoutDirection.current
    val layer = if (duration == 0) null else rememberGraphicsLayer()
    val page = if (layer == null) null else {
        val buffer = rememberGraphicsLayer()
        val scope = rememberCoroutineScope()
        val limit = if (lowMemoryPlayer()) 720 else 1440
        remember(destination) {
            val previous = history.current?.takeIf { it.root?.isAttached == true && layer.size != IntSize.Zero }
            Page(order, previous).also {
                it.exit?.capture(layer, buffer, scope, density, layout, limit)
            }
        }
    }
    SideEffect { history.current = page }
    val placed = modifier.clipToBounds().onGloballyPositioned { page?.root = it }
    val exit = page?.exit
    if (page != null && exit != null) {
        LifecycleStartEffect(page) {
            onStopOrDispose {
                page.from = emptyMap()
                page.exit = null
            }
        }
        LaunchedEffect(page) {
            page.progress.animateTo(1f, tween(duration))
            page.from = emptyMap()
            page.exit = null
        }
    }
    val incoming = if (exit != null) rememberGraphicsLayer() else null
    val host = if (page == null || layer == null) placed else placed.drawWithContent {
        if (exit == null || incoming == null) layer.record { this@drawWithContent.drawContent() }
        else {
            incoming.record { this@drawWithContent.drawContent() }
            // An immediate Back or third tap must start from the visible composite,
            // even when the new content is still transparent.
            layer.record(density, layout, incoming.size) { drawTransition(page, exit, incoming) }
        }
        drawLayer(layer)
    }
    val outer = if (inherit) LocalPage.current else null
    CompositionLocalProvider(LocalPage provides (page ?: outer), LocalOuterPage provides outer?.takeIf { page != null }) {
        Box(host, content = content)
    }
}

/** Crossfade ordinary rows under the unclipped flight of shared elements. */
private fun DrawScope.drawTransition(page: Page, exit: ExitFrame, incoming: GraphicsLayer) {
    val offset = page.root?.takeIf { it.isAttached }?.positionInRoot() ?: Offset.Zero
    val t = page.progress.value
    val rtl = layoutDirection == LayoutDirection.Rtl
    val travel = minOf(48.dp.toPx(), size.width * .12f) * exit.direction * (if (rtl) -1 else 1)
    val blend = (t * 1.12f).coerceAtMost(1f)
    // Leave the card's own surface behind a moving label instead of cutting a
    // transparent rectangle through its background to the wallpaper.
    exit.image?.let { image ->
        val alpha = (1f - blend / .8f).coerceAtLeast(0f)
        withTransform({
            translate(exit.offset.x - offset.x - travel * blend, exit.offset.y - offset.y)
            for (element in page.elements) {
                if (element.layer == null || element.owner !== page) continue
                val origin = page.from[element.key] ?: continue
                val hole = origin.box.translate(-exit.offset)
                if (origin.angle != 0f) rotate(origin.angle, hole.center)
                if (origin.surface.alpha > 0f) {
                    this@drawTransition.drawRect(origin.surface, hole.topLeft, hole.size, alpha = alpha)
                }
                clipRect(hole.left, hole.top, hole.right, hole.bottom, ClipOp.Difference)
                if (origin.angle != 0f) rotate(-origin.angle, hole.center)
            }
        }) { drawImage(image, dstSize = exit.size, alpha = alpha) }
    }
    withTransform({ translate(travel * (1f - blend), 0f) }) {
        incoming.alpha = if (exit.image == null) .45f + .55f * blend else ((blend - .18f) / .82f).coerceIn(0f, 1f)
        drawLayer(incoming)
    }
    for (element in page.elements) {
        if (element.owner !== page) continue
        val layer = element.layer ?: continue
        val origin = page.from[element.key] ?: continue
        val old = origin.box
        val end = element.bounds() ?: continue
        // Keep the title's leading edge anchored. Wrapping must not stretch the glyphs.
        val image = (element.key as? ArtKey)?.image == true || (element.key as? DailyKey)?.image == true ||
            element.key == SearchGlyph || element.key == AccountGlyph
        val ratio = if (image) old.width / end.width else (old.height / end.height).coerceIn(.72f, 1.4f)
        val factor = ratio + (1f - ratio) * t
        val start = if (rtl) old.topRight - Offset(end.width * ratio, 0f) else old.topLeft
        val position = lerp(start, end.topLeft, t)
        element.drawn = Rect(position, end.size * factor)
        element.drawnAngle = origin.angle + (element.angle - origin.angle) * t
        withTransform({
            translate(position.x - offset.x, position.y - offset.y)
            scale(factor, factor, Offset.Zero)
            if (element.drawnAngle != element.angle) rotate(element.drawnAngle - element.angle, end.size.center)
        }) { drawLayer(layer) }
    }
}

@Composable
private fun rememberElement(key: Any, angle: Float = 0f): Element? {
    val page = LocalPage.current ?: return null
    // The profile toolbar can move either to another main page or into settings.
    // Register with both boundaries, but only one draws the moving element.
    val outer = LocalOuterPage.current
    val element = remember(page, outer, key, angle) {
        val owner = outer?.takeIf { key in it.from } ?: page
        Element(key, owner, angle).apply { painter = owner.from[key]?.painter }
    }
    val surface = LocalPageSurface.current
    SideEffect { element.surface = surface }
    DisposableEffect(page, outer, element) {
        page.elements.add(element)
        outer?.elements?.add(element)
        onDispose {
            page.elements.remove(element)
            outer?.elements?.remove(element)
        }
    }
    return element
}

@Composable
private fun Modifier.moving(element: Element?): Modifier {
    if (element == null) return this
    val placed = onGloballyPositioned { element.coordinates = it }
    if (element.key !in element.owner.from) return placed
    val layer = rememberGraphicsLayer()
    DisposableEffect(element, layer) {
        element.layer = layer
        onDispose {
            element.layer = null
            element.drawn = null
            element.drawnAngle = element.angle
        }
    }
    return placed.drawWithContent {
        layer.record { this@drawWithContent.drawContent() }
    }
}

@Composable
internal fun Modifier.pageTitle(card: CollectionInfo): Modifier = moving(rememberElement(card.key(false)))

@Composable
internal fun Modifier.settingTitle(group: SettingsGroup?): Modifier =
    if (group == null) this else moving(rememberElement(group))

@Composable
internal fun Modifier.settingsBackGlyph(): Modifier = moving(rememberElement(SettingsBackGlyph))

@Composable
internal fun PageSearchIcon(description: String = "搜索") {
    PageIcon(Icons.Default.Search, description, Modifier.moving(rememberElement(SearchGlyph)))
}

@Composable
internal fun PageAccountIcon(description: String) {
    PageIcon(painterResource(R.drawable.bk_profile), description, Modifier.moving(rememberElement(AccountGlyph)))
}

@Composable
internal fun Modifier.favoriteTitle(enabled: Boolean): Modifier =
    if (enabled) moving(rememberElement(FavoriteLabel)) else this

@Composable
internal fun Modifier.dailyTitle(day: String?): Modifier =
    if (day != null) moving(rememberElement(DailyKey(day, false))) else this

@Composable
internal fun DailySleeve(
    day: String?, angle: Float, modifier: Modifier, song: Track?,
    content: @Composable (Modifier, @Composable BoxScope.() -> Unit) -> Unit
) {
    val element = day?.let { rememberElement(DailyKey(it, true), angle) }
    PageArtwork(element, song?.artwork.orEmpty()) { previous, loaded ->
        content(modifier.moving(element)) {
            if (song != null) key(song.id, song.artwork) {
                CoverImage(song, themed = true, previous = previous, onPainter = loaded)
            }
        }
    }
}

/** During a matched navigation keep the already displayed painter until the destination
 * obtains its own image. A failed read or disabled transition immediately uses the disc.
 */
@Composable
internal fun PageCover(
    card: CollectionInfo, modifier: Modifier, themed: Boolean = true, title: String = card.title, art: String = card.cover
) {
    val song = Track(card.id, title, artwork = art)
    val element = rememberElement(card.key(true))
    PageArtwork(element, art) { previous, loaded -> Cover(song, modifier.moving(element), themed, previous, loaded) }
}

@Composable
private fun PageArtwork(
    element: Element?, art: String, content: @Composable (Painter?, ((Painter?) -> Unit)?) -> Unit
) {
    // The incoming request can outlive the geometry transition or switch to high resolution.
    var previous by remember(element, art) { mutableStateOf(element?.painter) }
    if (element != null) LifecycleStartEffect(element) {
        onStopOrDispose {
            previous = null
            element.painter = null
        }
    }
    val loaded: ((Painter?) -> Unit)? = if (element == null) null else {
        { element.painter = it; previous = null }
    }
    content(previous, loaded)
}

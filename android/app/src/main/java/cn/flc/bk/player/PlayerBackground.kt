package cn.flc.bk.player

import android.os.SystemClock
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import cn.flc.bk.BackgroundImage
import cn.flc.bk.ButtonFeedback
import cn.flc.bk.LocalAppBackground
import cn.flc.bk.LocalCoverTinted
import cn.flc.bk.MAX_WALLPAPER_SHARE
import cn.flc.bk.LocalDesktopStyle
import cn.flc.bk.LocalPalette
import cn.flc.bk.PictureImage
import cn.flc.bk.PlayerPicture
import cn.flc.bk.contrast
import cn.flc.bk.lyrics.ControlInk
import cn.flc.bk.lyrics.LocalLyricInk
import cn.flc.bk.lyrics.controlInk
import cn.flc.bk.lyrics.playerContrast
import cn.flc.bk.rememberPictureImage
import cn.flc.bk.rememberPlayerPicture
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.sin

@Immutable
internal data class BackgroundLayer(
    val mode: String, val texture: ImageBitmap?, val stream: ImageBitmap? = null, val flow: ImageBitmap? = null
)

internal class PlayerScene(
    val option: PlayerBackground,
    val layer: BackgroundLayer,
    val colors: ColorScheme,
    val share: Float,
    val controls: ControlInk? = null
)

@Composable
internal fun PlayerSurface(colors: ColorScheme, modifier: Modifier, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colors) {
        ButtonFeedback {
            Surface(modifier, color = Color.Transparent, contentColor = colors.onBackground, content = content)
        }
    }
}

/** The contrast adjustment is scoped to the player. A user's selected app theme remains untouched. */
private fun ColorScheme.overPicture(guard: BackdropContrast): ColorScheme {
    fun opaque(rgb: Int) = Color(rgb or 0xff000000.toInt())
    val accent = guard.readable(primary.toArgb())
    val text = opaque(guard.readable(onBackground.toArgb(), .68f))
    return copy(
        background = opaque(guard.base), onBackground = text, onSurface = text,
        onSurfaceVariant = opaque(guard.readable(onSurfaceVariant.toArgb())),
        primary = opaque(accent), onPrimary = if (contrast(accent, 0) >= 4.5) Color.Black else Color.White,
        error = opaque(guard.readable(error.toArgb()))
    )
}

/** A missing independent picture must never silently reveal the app picture in its place. */
@Composable
internal fun rememberCustomPicture(source: PlayerPicture, preview: ImageBitmap? = null): PictureImage {
    if (source.damaged) return PictureImage(unavailable = true)
    if (!source.independent) {
        val background = LocalAppBackground.current
        return PictureImage(background.image, background.unavailable)
    }
    if (preview != null) return PictureImage(preview)
    if (source.document == null) return PictureImage(unavailable = true)
    return rememberPictureImage(source.document)
}

/** Subscribe to local picture changes only while this mode is in use. */
@Composable
internal fun rememberPlayerScene(option: PlayerBackground, art: PlayerArtwork): PlayerScene {
    val custom = if (option.mode == "custom") rememberCustomPicture(rememberPlayerPicture()).image else null
    return rememberPlayerScene(option, art, custom)
}

/** The editor supplies its own image so a draft can neither publish nor borrow a stale texture. */
@Composable
internal fun rememberPlayerScene(option: PlayerBackground, art: PlayerArtwork, custom: ImageBitmap?): PlayerScene {
    val scheme = MaterialTheme.colorScheme
    val palette = LocalPalette.current
    val themedLyrics = LocalLyricInk.current != null
    val controls = remember(palette) { palette.controlInk() }
    val guard = remember(palette, scheme, controls) {
        if (controls != null) palette.playerContrast()
        else BackdropContrast(scheme.background.toArgb(), palette.dark)
    }
    val colors = remember(scheme, guard) { scheme.overPicture(guard) }
    val main = if (option.mode == "main") LocalAppBackground.current.image else null
    return remember(option, art, custom, main, colors, scheme, themedLyrics, controls) {
        val effective = option.resolved(art.cover != null, custom != null)
        val mode = effective.mode
        val base = when (mode) {
            "custom" -> BackgroundLayer(mode, custom)
            "main" -> BackgroundLayer(mode, main)
            "cover" -> BackgroundLayer(mode, art.cover)
            "frosted" -> BackgroundLayer(mode, art.frost)
            "acrylic" -> BackgroundLayer(mode, art.acrylic)
            "quicksand" -> BackgroundLayer(mode, art.frost, art.stream)
            else -> BackgroundLayer("glow", null)
        }
        val layer = if (effective.flow && mode != "quicksand") base.copy(flow = art.frost, stream = art.stream) else base
        val protect = themedLyrics || controls != null ||
            (layer.texture != null || layer.flow != null) && effective.strength > 0
        PlayerScene(effective, layer, if (protect) colors else scheme, guard.maxShare, controls)
    }
}

/** Accumulate only visible, playing time. Reading this clock from drawing layers avoids recomposing lyrics per frame. */
@Composable
private fun backgroundClock(run: Boolean): LongState {
    val clock = remember { mutableLongStateOf(0L) }
    LaunchedEffect(run) {
        if (!run) return@LaunchedEffect
        var previous = SystemClock.uptimeMillis()
        while (true) {
            delay(40)
            val now = SystemClock.uptimeMillis()
            clock.longValue += (now - previous).coerceIn(0L, 100L)
            previous = now
        }
    }
    return clock
}

@Composable
private fun Glow(tint: Color, theme: Color, strength: Float, clock: LongState) {
    Box(Modifier.fillMaxSize().drawBehind {
        val amount = driftFraction(clock.longValue, 14_000, 7_000)
        drawRect(Brush.radialGradient(listOf(tint.copy(.25f * strength), Color.Transparent),
            center = Offset(size.width * (.24f + .5f * amount), size.height * .18f),
            radius = size.maxDimension.coerceAtLeast(1f) * .73f))
        drawRect(Brush.radialGradient(listOf(theme.copy(.10f * strength), Color.Transparent),
            center = Offset(size.width * (.95f - .4f * amount), size.height * .68f),
            radius = size.maxDimension.coerceAtLeast(1f) * .68f))
    })
}

/** The coarse blur is already baked into the bitmap. Cache fine diagonal striations and a single highlight. */
private fun Modifier.acrylic() = drawWithCache {
    val gloss = Brush.linearGradient(listOf(Color.White.copy(.38f), Color.Transparent, Color.Black.copy(.13f)),
        start = Offset.Zero, end = Offset(size.width, size.height * .45f))
    val stripes = Path()
    val stride = 4.dp.toPx()
    var x = -size.height * .5f
    while (x < size.width) {
        stripes.moveTo(x, 0f)
        stripes.lineTo(x + size.height * .5f, size.height)
        x += stride
    }
    val stroke = Stroke(width = 1.dp.toPx())
    onDrawBehind {
        drawRect(gloss)
        drawPath(stripes, Color.White.copy(.14f), style = stroke)
    }
}

/** Two layers of the same cover move independently. Only transforms change during playback. */
private fun Modifier.quicksand(clock: LongState, eddy: Boolean) = graphicsLayer {
    if (eddy) {
        val t = driftFraction(clock.longValue, 13_000, 3_000)
        translationX = size.width * 1.4f * (.09f - .21f * t)
        translationY = size.height * 1.4f * (-.08f + .18f * t)
        rotationZ = 155f + 57f * t
        scaleX = 1.4f * (1.09f + .17f * t)
        scaleY = 1.4f * (1.09f - .01f * t)
    } else {
        val t = driftFraction(clock.longValue, 19_000, 4_000)
        translationX = size.width * 1.4f * (-.06f + .13f * t)
        translationY = size.height * 1.4f * (.04f - .09f * t)
        rotationZ = -13f + 28f * t
        // The desktop extends both layers 20% beyond each edge. Cover the remaining
        // corners on very tall phones and very short landscape windows.
        val sine = abs(sin(rotationZ * Math.PI / 180.0)).toFloat()
        scaleX = maxOf(1.4f * (1.06f + .12f * t), 1.24f + size.height / size.width.coerceAtLeast(1f) * sine * 1.15f)
        scaleY = maxOf(1.4f * (1.2f - .15f * t), 1.26f + size.width / size.height.coerceAtLeast(1f) * sine * 1.15f)
    }
}

@Composable
private fun Texture(layer: BackgroundLayer, clock: LongState, opacity: Float = 1f) {
    val texture = layer.texture ?: return
    val acrylic = layer.mode == "acrylic"
    val sand = layer.mode == "quicksand"
    val saturation = remember(acrylic, sand) {
        if (!acrylic && !sand) null else ColorFilter.colorMatrix(ColorMatrix().apply {
            setToSaturation(if (acrylic) 1.45f else 1.24f)
        })
    }
    val fill = Modifier.fillMaxSize()
    val image = when {
        sand -> fill.quicksand(clock, false)
        acrylic -> fill.graphicsLayer { scaleX = 1.1f; scaleY = 1.1f }
        layer.mode == "frosted" -> fill.graphicsLayer { scaleX = 1.12f; scaleY = 1.12f }
        else -> fill
    }
    Image(texture, null, image, alpha = opacity,
        contentScale = if (sand) ContentScale.FillBounds else ContentScale.Crop,
        colorFilter = saturation)
    if (acrylic) Box(fill.acrylic())
    if (sand) layer.stream?.let {
        Image(it, null, fill.quicksand(clock, true), alpha = opacity,
            contentScale = ContentScale.FillBounds, colorFilter = saturation)
    }
}

/** A scrolled-out preview is still composed in the settings dialog. Stop both its timer
 * and transitions while clipped, without resetting the visible elapsed time on return.
 */
@Composable
internal fun BackgroundViewport(
    option: PlayerBackground, playing: Boolean, reduced: Boolean, modifier: Modifier,
    paint: @Composable (LongState, Boolean) -> Unit
) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    var onscreen by remember { mutableStateOf(false) }
    val visible = onscreen && LocalPlayerActive.current && lifecycle == Lifecycle.State.RESUMED &&
        LocalWindowInfo.current.isWindowFocused
    val clock = backgroundClock(option.animate(playing, visible, reduced))
    Box(modifier.onGloballyPositioned {
        onscreen = it.isAttached && !it.boundsInWindow().isEmpty
    }) {
        paint(clock, visible && !reduced)
    }
}

/** The editor and full screen use the same rendering path. Revoking the custom image drops it immediately. */
@Composable
internal fun PlayerBackdrop(scene: PlayerScene, tint: Color, playing: Boolean, reduced: Boolean) {
    val strength = scene.option.strength / 100f
    // Imported lyric colors were checked against the same worst-case opacity as the photos.
    // The two glow gradients peak at .25 and .10, so limit their combined contribution too.
    val glow = if (LocalLyricInk.current == null && scene.controls == null) strength else strength * scene.share / .35f
    val transition = LocalDesktopStyle.current.transitionMs ?: 280
    val base = scene.colors.background
    BackgroundViewport(scene.option, playing, reduced, Modifier.fillMaxSize().clipToBounds().background(base)) { clock, animated ->
        if (strength == 0f) return@BackgroundViewport
        val paint: @Composable (BackgroundLayer) -> Unit = { layer ->
            when (layer.mode) {
                "glow" -> Glow(tint, scene.colors.primary, glow, clock)
                "main" -> {
                    // The main image already carries the user's blur, opacity and contrast veil.
                    // Only add the remaining guard. A revoked or fully hidden image stays hidden.
                    val wallpaper = LocalAppBackground.current
                    val choice = wallpaper.selected
                    val palette = LocalPalette.current
                    val tinted = LocalCoverTinted.current
                    if (choice != null && layer.texture != null && wallpaper.image === layer.texture) {
                        val share = if (tinted || palette.wallpaperOpacity != null) MAX_WALLPAPER_SHARE else .32f
                        Box(Modifier.fillMaxSize().graphicsLayer {
                            alpha = strength * (scene.share / share).coerceAtMost(1f)
                        }) {
                            BackgroundImage(choice, layer.texture, palette, tinted)
                        }
                    }
                }
                else -> Texture(layer, clock)
            }
            if (layer.flow != null) {
                val sand = remember(layer) { BackgroundLayer("quicksand", layer.flow, layer.stream) }
                Texture(sand, clock, if (layer.mode == "custom" || layer.mode == "main") .58f else .94f)
            }
            if ((layer.texture != null && layer.mode != "main") || layer.flow != null) {
                // The combined result, including the flowing layer, must meet the same contrast guard.
                val share = scene.share * strength * if (layer.mode == "frosted" && layer.flow == null) .77f else 1f
                Box(Modifier.fillMaxSize().background(base.copy(alpha = 1f - share)))
            }
        }
        // Removing a local document or revoking its grant drops the outgoing image immediately.
        val local = scene.layer.mode == "custom" || scene.layer.mode == "main"
        if (!animated || transition == 0 || local || scene.layer.texture == null) paint(scene.layer)
        else Crossfade(scene.layer, animationSpec = tween(transition, easing = TrackMotion.fadeEase),
            label = "播放背景") { paint(it) }
    }
}

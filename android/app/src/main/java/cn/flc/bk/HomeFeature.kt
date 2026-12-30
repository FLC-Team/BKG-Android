package cn.flc.bk

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.flc.bk.player.LocalPlayerMotion
import cn.flc.bk.player.Track

internal data class FeatureLayout(val inset: Float, val record: Float, val stacked: Boolean, val headline: Float)

/** Budget six CJK characters on the second line. At larger scales the sleeve joins the
 * kicker instead of squeezing the headline or reducing the user's requested type size.
 */
internal fun featureLayout(width: Float, fontScale: Float, padding: Float, requestedSp: Float?): FeatureLayout {
    val scale = fontScale.coerceAtLeast(1f)
    val inset = padding.coerceIn(12f, if (width < 330f) 16f else 26f)
    val record = (width * .435f).coerceAtMost(252f)
    val available = width - record - inset - 5f
    val fit = available / (6.25f * scale)
    val stacked = fit < 21f
    val desired = requestedSp ?: (width * .078f).coerceIn(25f, 40f)
    return if (stacked) FeatureLayout(inset, (width * .34f).coerceAtMost(144f), true, desired)
    else FeatureLayout(inset, record, false, minOf(desired, fit))
}

/** Each card is a single accessible button. Only direct interaction animates the artwork.
 * With motion off, the focus outline and pressed background still give immediate feedback.
 */
@Composable
private fun FeatureCard(
    modifier: Modifier, daily: Boolean, description: String, label: String, action: () -> Unit,
    content: @Composable BoxWithConstraintsScope.(State<Float>) -> Unit
) {
    val style = LocalDesktopStyle.current
    val colors = MaterialTheme.colorScheme
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    val target = when { pressed -> -1f; focused || hovered -> 1f; else -> 0f }
    val duration = style.transitionMs ?: 220
    val motion = LocalWindowMotion.current && LocalPlayerMotion.current && LocalWindowInfo.current.isWindowFocused
    val interaction = if (motion && duration > 0)
        animateFloatAsState(target, tween(duration), label = "首页卡片")
    else rememberUpdatedState(0f)
    val shape = RoundedCornerShape(((style.sizes["radius-lg"] ?: 18f) + 6f).dp)
    val mix = when { pressed -> .08f; hovered || focused -> .035f; else -> 0f }
    val surface = lerp(colors.surface, colors.primary, mix + if (daily) .075f else 0f)
        .copy(alpha = colors.surface.alpha)
    val edge = when {
        focused -> colors.onSurface
        hovered -> colors.primary
        daily -> Color.Transparent
        else -> colors.outlineVariant
    }
    BoxWithConstraints(modifier.scrollReveal().clip(shape).background(surface).border(if (focused) 2.dp else 1.dp, edge, shape)
        .clickable(source, indication = if (daily) null else LocalIndication.current, role = Role.Button, onClickLabel = label, onClick = action)
        .semantics { contentDescription = description }, contentAlignment = Alignment.CenterStart) {
        CompositionLocalProvider(LocalPageSurface provides surface) { content(interaction) }
    }
}

@Composable
private fun Kicker(title: String, modifier: Modifier = Modifier, day: String? = null) {
    val colors = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).background(colors.primary, CircleShape))
        // CJK fallback and tracking can exceed the intrinsic paragraph estimate. Use the
        // whole caption column after the dot, excluding the separately measured sleeve.
        Text(title, Modifier.weight(1f).padding(start = 8.dp).dailyTitle(day), letterSpacing = 1.sp,
            color = colors.onSurface, fontSize = 10.sp, lineHeight = 15.sp)
    }
}

/** The signed-out shortcut opens a public chart. Its label never promises a personal mix. */
@Composable
internal fun DailyFeature(
    modifier: Modifier, title: String?, song: Track?, signedIn: Boolean, day: String? = null, action: () -> Unit
) {
    val name = if (signedIn) "每日推荐" else "热门榜单"
    val status = title?.trim()?.takeIf { it.isNotBlank() } ?: if (signedIn) "开启今日歌单" else "浏览热门榜单"
    FeatureCard(modifier.heightIn(min = 218.dp), true, "$name，$status", "打开$name", action) { interaction ->
        val colors = MaterialTheme.colorScheme
        val style = LocalDesktopStyle.current
        val scale = LocalDensity.current.fontScale
        val plan = featureLayout(maxWidth.value, scale, style.space("md", 20).value, style.sizes["font-size-2xl"])
        val art = minOf(plan.record.dp, maxHeight * .88f)
        val inset = plan.inset.dp
        val end = if (plan.stacked) inset else art + 5.dp
        val room = (maxWidth - inset - end).value / scale.coerceAtLeast(1f)
        val kicker = if (room >= 174 && !plan.stacked) "$name / " + (if (signedIn) "DAILY MIX" else "CHARTS") else name
        val showCaption = signedIn && room >= 234 &&
            maxHeight.value >= (2 * plan.inset + 120 + plan.headline * 2.7f) * scale.coerceAtLeast(1f)
        if (!plan.stacked) RecordSleeve(Modifier.align(Alignment.CenterEnd), art, song, signedIn, interaction, day)
        Column(Modifier.fillMaxWidth().padding(start = inset, end = end, top = inset, bottom = inset)) {
            if (plan.stacked) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Kicker(name, Modifier.weight(1f), day)
                    RecordSleeve(Modifier, art, song, signedIn, interaction, day)
                }
            } else Kicker(kicker, day = day)
            val gap = if (plan.stacked) 10.dp else 17.dp
            Text(if (signedIn) "今天，\n听点喜欢的。" else "今天，\n听点流行的。",
                Modifier.fillMaxWidth().padding(top = gap), fontWeight = FontWeight.Medium, color = colors.onSurface,
                fontSize = plan.headline.sp, lineHeight = (plan.headline * 1.35f).sp, letterSpacing = (-.6).sp)
            if (showCaption) {
                Text("熟悉的心动，也有意外的新发现。", Modifier.fillMaxWidth().padding(top = 8.dp), color = colors.onSurface,
                    fontSize = 12.sp, lineHeight = 18.sp)
            }
            Row(Modifier.fillMaxWidth().padding(top = gap), verticalAlignment = Alignment.CenterVertically) {
                PageIcon(ActionIcons.play, null, Modifier.graphicsLayer {
                    scaleX = 1f + interaction.value * .09f
                    scaleY = scaleX
                }.background(colors.onSurface, CircleShape).padding(5.dp), tint = colors.surface.copy(alpha = 1f))
                Text(status, Modifier.weight(1f).padding(start = 9.dp), color = colors.onSurface, fontSize = 13.sp,
                    lineHeight = 19.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Keep the printed sleeve beneath Coil's image until decode succeeds. A changed song
 * discards the old composition immediately. The existing loader owns the account and cache.
 */
@Composable
private fun RecordSleeve(
    modifier: Modifier, side: Dp, song: Track?, daily: Boolean, interaction: State<Float>, day: String?
) {
    val c = MaterialTheme.colorScheme
    Box(modifier.size(side).clearAndSetSemantics {}) {
        Canvas(Modifier.align(Alignment.CenterStart).offset(x = side * .19f).size(side * .91f)) {
            drawCircle(Color(0xff191922))
            // Keep the shader's angular seam under the printed sleeve. Some renderers
            // expose it as a bright radial line at odd device-pixel diameters.
            rotate(180f) {
                drawCircle(Brush.sweepGradient(listOf(Color.Transparent, Color.White.copy(.12f), Color.Transparent,
                    Color.Transparent, Color.White.copy(.17f), Color.Transparent, Color.Transparent)))
            }
            repeat(28) { i ->
                drawCircle(Color.Black.copy(if (i % 5 == 0) .66f else .35f), size.width * (.475f - i * .01f),
                    style = Stroke(size.width * .0045f))
            }
            drawCircle(c.primary, size.width * .18f)
            drawCircle(c.onPrimary, size.width * .018f)
        }
        val sleeve = side * .71f
        PrintedSleeve(Modifier.align(Alignment.CenterStart).offset(x = side * .065f).size(sleeve),
            sleeve, song, daily, day, interaction)
    }
}

/** The same printed cover is visible on both pages, even before the day's art loads. */
@Composable
internal fun PrintedSleeve(
    modifier: Modifier, width: Dp, song: Track?, daily: Boolean, day: String?, interaction: State<Float>? = null
) {
    val c = MaterialTheme.colorScheme
    val paper = lerp(c.surface.copy(alpha = 1f), c.primary, .22f)
    val density = LocalDensity.current
    val side = width / .71f
    val angle = if (interaction == null) 0f else -9f
    DailySleeve(day, angle, modifier, song) { moving, artwork ->
        val cover = if (interaction == null) moving else moving.graphicsLayer {
            rotationZ = angle + interaction.value * 4f
            translationY = -interaction.value * 4.dp.toPx()
        }.shadow(8.dp)
        Box(cover.clipToBounds().background(paper)) {
            Canvas(Modifier.fillMaxSize()) {
                repeat(6) {
                    drawCircle(c.primary.copy(.18f), size.width * (.39f + it * .11f),
                        Offset(size.width, size.height), style = Stroke(size.width * .012f))
                }
            }
            // The lettering is printed decoration and scales with the sleeve, independently of the UI labels.
            Text("好音乐\n日常听。", Modifier.align(Alignment.CenterStart).padding(start = side * .068f),
                color = c.onSurface, fontWeight = FontWeight.SemiBold, fontSize = with(density) { (side * .135f).toSp() },
                lineHeight = with(density) { (side * .16f).toSp() }, letterSpacing = 0.sp)
            artwork()
            Text(if (daily) "DAILY MIX      ↗" else "BK CHARTS    ↗",
                Modifier.align(Alignment.BottomStart).fillMaxWidth().background(c.onSurface)
                    .padding(horizontal = side * .05f, vertical = side * .022f),
                color = c.surface.copy(alpha = 1f),
                fontSize = with(density) { (side * .05f).toSp() }, lineHeight = with(density) { (side * .07f).toSp() },
                letterSpacing = 0.sp, maxLines = 1)
        }
    }
}

private val radioBars = intArrayOf(20, 34, 48, 30, 60, 42, 76, 54, 88, 100, 72, 50, 80, 40, 60, 28, 44, 32, 18)

/** Static editorial decoration. The bar envelope only responds to hover, focus or a press. */
@Composable
private fun RadioWave(modifier: Modifier, interaction: State<Float>) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val step = size.width / radioBars.size
        val height = minOf(size.height * .45f, 44.dp.toPx()) * (.86f + .14f * interaction.value)
        radioBars.forEachIndexed { i, h ->
            val x = (i + .5f) * step
            val y = height * h / 100f
            drawLine(color.copy(if (i % 3 == 2) .33f else .75f), Offset(x, center.y - y),
                Offset(x, center.y + y), minOf(step * .48f, 5.dp.toPx()), StrokeCap.Round)
        }
    }
}

/** A side-by-side card uses the shared row height. On phones the caption can grow freely. */
@Composable
internal fun RadioFeature(modifier: Modifier, tall: Boolean, signedIn: Boolean, action: () -> Unit) {
    val title = if (signedIn) "猜你喜欢" else "随心听"
    val subtitle = if (signedIn) "私人 FM · 随心听下去" else "从本地音乐开始"
    val label = if (signedIn) "打开私人 FM" else "打开音乐库"
    FeatureCard(modifier.heightIn(min = 126.dp), false, "$title，$subtitle", label, action) { interaction ->
        val style = LocalDesktopStyle.current
        val color = MaterialTheme.colorScheme.onSurface
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val padding = style.space("md", 20).coerceIn(14.dp, 24.dp)
        val room = maxWidth - padding * 2
        val stacked = tall || room.value < 208f * scale
        val wave = minOf(room * .32f, 155.dp)
        val words = if (stacked) room else room - wave - 8.dp
        val arrow = words.value / scale >= 178f
        val headline = style.sizes["font-size-xl"] ?: if (tall) 25f else 22f
        val stretch = tall && constraints.hasBoundedHeight
        Column(Modifier.fillMaxWidth().padding(padding).padding(end = if (stacked) 0.dp else wave + 8.dp)) {
            Kicker(if (signedIn) "PERSONAL RADIO" else "MY COLLECTION")
            if (stacked) {
                val size = if (stretch) Modifier.weight(1f) else Modifier.height(74.dp)
                RadioWave(size.fillMaxWidth().padding(vertical = 8.dp), interaction)
            } else Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), color = color, fontSize = headline.sp,
                    lineHeight = (headline * 1.35f).sp, fontWeight = FontWeight.Medium)
                if (arrow) PageIcon(ActionIcons.open, null, Modifier
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                    .padding(5.dp), tint = color)
            }
            Text(subtitle, Modifier.fillMaxWidth().padding(top = 4.dp), color = color, fontSize = 12.sp, lineHeight = 18.sp)
        }
        if (!stacked) RadioWave(Modifier.align(Alignment.CenterEnd).padding(end = padding).width(wave).height(76.dp), interaction)
    }
}

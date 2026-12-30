package cn.flc.bk

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.random.Random

private val LocalSky = staticCompositionLocalOf { false }

/** Keep the wash fixed behind the scrolling rows. Cache brushes and highlights by pane size. */
private fun Modifier.sky(base: Color) = drawWithCache {
    val wash = Brush.verticalGradient(
        0f to Color(0xFFF1FAFF), .29f to Color(0xFFE1F6FF),
        .64f to Color(0xFFE5FDFE), 1f to Color(0xFFF0FFFE)
    )
    val span = minOf(size.width, size.height).coerceAtLeast(1f)
    fun glow(x: Float, y: Float, radius: Float, tint: Color) = Brush.radialGradient(
        listOf(tint, tint.copy(alpha = 0f)), Offset(size.width * x, size.height * y), span * radius
    )
    val clouds = listOf(
        glow(.83f, .04f, .55f, Color(0xFF3FCBF9).copy(alpha = .15f)),
        glow(.46f, .17f, .29f, Color.White.copy(.83f)),
        glow(.08f, .27f, .46f, Color(0xFFC7DBFF).copy(.38f)),
        glow(.88f, .42f, .44f, Color.White.copy(.66f))
    )
    // The pane starts below the system inset. Blend into the app background at its edges.
    val edge = minOf(45.dp.toPx(), size.height / 4f)
    val top = Brush.verticalGradient(listOf(base, base.copy(0f)), endY = edge)
    val bottom = Brush.verticalGradient(listOf(base.copy(0f), base), startY = size.height - edge, endY = size.height)
    val random = Random(31)
    val lights = List(32) {
        val height = random.nextFloat()
        Offset(random.nextFloat() * size.width, 6.dp.toPx() + height * height * size.height * .39f) to
            (.7f + random.nextFloat() * 2.2f).dp.toPx()
    }
    onDrawBehind {
        drawRect(wash)
        clouds.forEach { drawRect(it) }
        for ((point, radius) in lights) {
            drawCircle(Color.White.copy(.24f), radius * 1.65f, point)
            drawCircle(Color.White.copy(.72f), radius, point)
        }
        if (edge > 0f) {
            val strip = size.copy(height = edge)
            drawRect(top, size = strip)
            drawRect(bottom, topLeft = Offset(0f, size.height - edge), size = strip)
        }
    }
}

/** Leave the app's own wallpaper, dark palette and imported theme in charge when selected. */
@Composable
internal fun SettingsSurface(sky: Boolean, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scheme = if (sky) colors.copy(
        onSurface = Color(0xFF294979), onSurfaceVariant = Color(0xFF557395),
        primary = Color(0xFF4262B3), outlineVariant = Color(0xFFB7D6EE)
    ) else colors
    Box(if (sky) Modifier.fillMaxSize().sky(colors.background) else Modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter) {
        MaterialTheme(colorScheme = scheme) {
            ButtonFeedback {
                CompositionLocalProvider(LocalSky provides sky, LocalContentColor provides scheme.onSurface, content = content)
            }
        }
    }
}

internal val settingsPanelColor: Color
    @Composable get() = if (LocalSky.current) Color(0x64BFE7FC) else MaterialTheme.colorScheme.surface

@Composable
internal fun SettingsDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(modifier, thickness = .5.dp, color = MaterialTheme.colorScheme.onSurface.copy(.105f))
}

/** Adjacent playback switches share one outline without changing the list indices used by search. */
@Composable
internal fun SettingsPanel(area: SettingsArea, located: Boolean, content: @Composable () -> Unit) {
    val middle = area == SettingsArea.VolumeCurve || area == SettingsArea.Gapless ||
        area == SettingsArea.SkipTrailingSilence || area == SettingsArea.Previous
    val joinedAbove = middle || area == SettingsArea.Playlist
    val joinedBelow = middle || area == SettingsArea.Smooth
    val radius = LocalDesktopStyle.current.sizes["radius-md"]?.dp ?: 16.dp
    val top = if (joinedAbove) 0.dp else radius
    val bottom = if (joinedBelow) 0.dp else radius
    val shape = RoundedCornerShape(top, top, bottom, bottom)
    val highlight = if (located) Modifier.background(MaterialTheme.colorScheme.primary.copy(.11f))
        .semantics { stateDescription = "已定位到${area.title}" } else Modifier
    val inset = when (area) {
        SettingsArea.Account, SettingsArea.Appearance, SettingsArea.Snapshot, SettingsArea.Artwork,
        SettingsArea.Privacy -> 14.dp
        else -> 0.dp
    }
    Column(Modifier.fillMaxWidth().padding(bottom = if (joinedBelow) 0.dp else 10.dp)
        .scrollReveal().clip(shape).background(settingsPanelColor).then(highlight).padding(horizontal = 16.dp, vertical = inset)) {
        if (joinedAbove) SettingsDivider()
        content()
    }
}

@Composable
internal fun SettingsChevron() {
    Icon(SettingsIcons.next, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(.6f))
}

@Composable
private fun RowScope.SettingLabel(label: String, detail: String?, valueBelow: String? = null) {
    Column(Modifier.weight(1f).padding(end = 10.dp, top = 9.dp, bottom = 9.dp)) {
        Text(label, style = MaterialTheme.typography.bodyLarge)
        if (!valueBelow.isNullOrEmpty()) Text(valueBelow, style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary)
        if (!detail.isNullOrBlank()) Text(detail, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun SettingsLink(
    label: String, value: String? = null, detail: String? = null, enabled: Boolean = true, open: () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = open)) {
        val stacked = maxWidth < 260.dp * LocalDensity.current.fontScale
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            SettingLabel(label, detail, if (stacked) value else null)
            if (!stacked && !value.isNullOrEmpty()) Text(value, Modifier.widthIn(max = 112.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SettingsChevron()
        }
    }
}

@Composable
internal fun SettingsChoice(
    label: String, choices: List<String>, index: Int, detail: String, enabled: Boolean = true, choose: (Int) -> Unit
) {
    var expanded by remember(enabled) { mutableStateOf(false) }
    SettingsLink(label, choices.getOrNull(index), detail, enabled) { expanded = true }
    if (expanded) ActionSheet(label, { expanded = false }) {
        MenuCard {
            choices.forEachIndexed { i, option ->
                MenuRow(MenuAction(option, MenuIcons.tune, enabled, checked = index == i) {
                    expanded = false
                    choose(i)
                })
            }
        }
    }
}

/** A single accessible switch target owns the entire row. Only confirmed state moves the thumb. */
@Composable
internal fun SettingsToggle(
    label: String, checked: Boolean, enabled: Boolean = true, detail: String? = null, update: (Boolean) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val sky = LocalSky.current
    val on = if (sky) Color(0xFF899CEC) else colors.primary
    val off = if (sky) Color(0xFFB9DFF6) else colors.onSurface.copy(.28f)
    val thumb = if (sky) Color.White else colors.onPrimary
    val position = animateFloatAsState(if (checked) 1f else 0f, tween(motionDuration(160)), label = "设置开关")
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Switch, update)
        .heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        SettingLabel(label, detail)
        Canvas(Modifier.size(48.dp, 26.dp)) {
            val progress = position.value
            val offset = if (layoutDirection == LayoutDirection.Rtl) 1f - progress else progress
            val alpha = if (enabled) 1f else .45f
            drawRoundRect(lerp(off, on, progress), cornerRadius = CornerRadius(center.y), alpha = alpha)
            drawCircle(thumb, 7.5.dp.toPx(), Offset(center.y + (size.width - size.height) * offset, center.y),
                alpha = alpha)
        }
    }
}

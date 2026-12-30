package cn.flc.bk

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.layout
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import cn.flc.bk.player.LocalPlayerMotion
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.max

internal const val BUTTON_RIPPLE_MS = 600

internal data class RippleFrame(val origin: Offset, val radius: Float, val alpha: Float)

/** Press positions belong to the clickable, including touches in its extended hit area.
 * The radius reaches the farthest corner even when tapping beside an edge in RTL.
 */
internal fun rippleFrame(size: Size, position: Offset, progress: Float): RippleFrame {
    val point = if (position.isSpecified && position.x.isFinite() && position.y.isFinite()) position else size.center
    val reach = hypot(max(point.x, size.width - point.x), max(point.y, size.height - point.y))
    val remaining = 1f - progress.coerceIn(0f, 1f)
    return RippleFrame(point, reach * (1f - remaining * remaining), .32f * remaining)
}

private data class ButtonRipple(val shape: Shape) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource) = RippleNode(interactionSource, shape)
}

/** Observe the existing click target without consuming gestures or adding another semantics node.
 * A release lets the wave finish. Drag cancellation, recycling or a new press retires it.
 */
private class RippleNode(
    private val source: InteractionSource, private val shape: Shape
) : Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode {
    private var focused = false
    private var hovered = false
    private var down: PressInteraction.Press? = null
    private var wave: Job? = null
    private var origin = Offset.Unspecified
    private var progress = 1f
    private var mask: Path? = null

    private fun motion() = currentValueOf(LocalWindowMotion) && currentValueOf(LocalPlayerMotion) &&
        currentValueOf(LocalDesktopStyle).transitionMs != 0 && currentValueOf(LocalWindowInfo).isWindowFocused

    override fun onAttach() {
        coroutineScope.launch {
            source.interactions.collect { event ->
                when (event) {
                    is FocusInteraction.Focus -> focused = true
                    is FocusInteraction.Unfocus -> focused = false
                    is HoverInteraction.Enter -> hovered = true
                    is HoverInteraction.Exit -> hovered = false
                    is PressInteraction.Press -> press(event)
                    is PressInteraction.Release -> if (event.press === down) down = null
                    is PressInteraction.Cancel -> if (event.press === down) clearPress()
                }
                invalidateDraw()
            }
        }
    }

    private fun press(event: PressInteraction.Press) {
        clearPress()
        down = event
        if (!motion()) return
        origin = event.pressPosition
        progress = 0f
        wave = coroutineScope.launch {
            animate(0f, 1f, animationSpec = tween(BUTTON_RIPPLE_MS, easing = LinearEasing)) { value, _ ->
                if (motion()) progress = value else clearPress()
                invalidateDraw()
            }
        }
    }

    private fun clearPress() {
        wave?.cancel()
        wave = null
        progress = 1f
        down = null
    }

    override fun onDetach() {
        clearPress()
        hovered = false
        focused = false
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (down == null && !focused && !hovered && progress >= 1f) return
        if (shape == RectangleShape) clipRect { paintFeedback() }
        else {
            // Only clip the indication. A button's elevation and external focus border stay intact.
            val path = mask ?: Path().also { mask = it }
            path.reset()
            path.addOutline(shape.createOutline(size, layoutDirection, this))
            clipPath(path) { paintFeedback() }
        }
    }

    private fun DrawScope.paintFeedback() {
        val tint = when {
            down != null && !motion() -> .15f
            focused -> .12f
            hovered -> .08f
            else -> 0f
        }
        if (tint > 0f) drawRect(currentValueOf(LocalContentColor), alpha = tint)
        if (progress >= 1f) return
        val frame = rippleFrame(size, origin, progress)
        // The faint rim keeps the white wave visible over an opaque white surface.
        drawCircle(Color.Black, frame.radius, frame.origin, frame.alpha * .28f, style = Stroke(1.dp.toPx()))
        drawCircle(Color.White, frame.radius, frame.origin, frame.alpha)
    }
}

private val rowRipple = ButtonRipple(RectangleShape)
private val menuRipple = ButtonRipple(CircleShape)

/** Let clickable allocate the interaction source and ripple observer on first use.
 * The fixed-size overflow buttons in recycled rows never share their interaction source.
 */
internal fun Modifier.rowMenuClick(enabled: Boolean = true, open: () -> Unit): Modifier =
    clickable(interactionSource = null, indication = menuRipple, enabled = enabled, role = Role.Button, onClick = open)

/** Install inside each MaterialTheme, which otherwise reinstalls its own LocalIndication. */
@Composable
internal fun ButtonFeedback(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalIndication provides rowRipple, content = content)
}

private typealias ButtonSlot = @Composable (@Composable () -> Unit) -> Unit

/** Material buttons supply their own ripple independently of LocalIndication. Share their
 * interaction source and keep the minimum touch padding outside the indication, so e.g.
 * a 40 dp icon centred in a 48 dp target uses the icon's actual press coordinates.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RippleButton(
    modifier: Modifier, shape: Shape, source: MutableInteractionSource? = null,
    button: @Composable (Modifier, MutableInteractionSource, ButtonSlot) -> Unit
) {
    val interactions = source ?: remember { MutableInteractionSource() }
    val minimum = LocalMinimumInteractiveComponentSize.current
    val ripple = LocalRippleConfiguration.current
    val target = if (!minimum.isSpecified || minimum <= 0.dp) modifier else modifier.layout { measurable, constraints ->
        val child = measurable.measure(constraints)
        val width = max(child.width, minimum.roundToPx())
        val height = max(child.height, minimum.roundToPx())
        layout(width, height) { child.place((width - child.width + 1) / 2, (height - child.height + 1) / 2) }
    }
    CompositionLocalProvider(LocalRippleConfiguration provides null, LocalMinimumInteractiveComponentSize provides 0.dp) {
        button(target.indication(interactions, ButtonRipple(shape)), interactions) { content ->
            CompositionLocalProvider(LocalRippleConfiguration provides ripple,
                LocalMinimumInteractiveComponentSize provides minimum, content = content)
        }
    }
}

@Composable
internal fun TextButton(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.textButtonColors(),
    contentPadding: PaddingValues = ButtonDefaults.TextButtonContentPadding,
    content: @Composable RowScope.() -> Unit
) {
    val action = LocalPromptButton.current
    RippleButton(modifier.then(action?.modifier ?: Modifier), ButtonDefaults.textShape) { target, source, slot ->
        androidx.compose.material3.TextButton(onClick, target, enabled, colors = action?.colors ?: colors,
            contentPadding = contentPadding, interactionSource = source) { slot { content() } }
    }
}

@Composable
internal fun Button(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding, content: @Composable RowScope.() -> Unit
) = RippleButton(modifier.then(LocalPromptButton.current?.modifier ?: Modifier), ButtonDefaults.shape) { target, source, slot ->
    androidx.compose.material3.Button(onClick, target, enabled, contentPadding = contentPadding,
        interactionSource = source) { slot { content() } }
}

@Composable
internal fun FilledTonalButton(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit
) = RippleButton(modifier, ButtonDefaults.filledTonalShape) { target, source, slot ->
    androidx.compose.material3.FilledTonalButton(onClick, target, enabled, interactionSource = source) { slot { content() } }
}

@Composable
internal fun OutlinedButton(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding, content: @Composable RowScope.() -> Unit
) = RippleButton(modifier, ButtonDefaults.outlinedShape) { target, source, slot ->
    androidx.compose.material3.OutlinedButton(onClick, target, enabled, contentPadding = contentPadding,
        interactionSource = source) { slot { content() } }
}

@Composable
internal fun IconButton(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    colors: IconButtonColors = IconButtonDefaults.iconButtonColors(),
    interactionSource: MutableInteractionSource? = null, content: @Composable () -> Unit
) = RippleButton(modifier, CircleShape, interactionSource) { target, source, slot ->
    androidx.compose.material3.IconButton(onClick, target, enabled, colors, source) { slot(content) }
}

@Composable
internal fun IconToggleButton(
    checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier, content: @Composable () -> Unit
) = RippleButton(modifier, CircleShape) { target, source, slot ->
    androidx.compose.material3.IconToggleButton(checked, onCheckedChange, target,
        interactionSource = source) { slot(content) }
}

@Composable
internal fun FilledTonalIconToggleButton(
    checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier, enabled: Boolean,
    content: @Composable () -> Unit
) = RippleButton(modifier, IconButtonDefaults.filledShape) { target, source, slot ->
    androidx.compose.material3.FilledTonalIconToggleButton(checked, onCheckedChange, target, enabled,
        interactionSource = source) { slot(content) }
}

@Composable
internal fun SmallFloatingActionButton(
    onClick: () -> Unit, modifier: Modifier, shape: Shape, content: @Composable () -> Unit
) = RippleButton(modifier, shape) { target, source, slot ->
    androidx.compose.material3.SmallFloatingActionButton(onClick, target, shape,
        interactionSource = source) { slot(content) }
}

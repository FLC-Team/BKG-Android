package cn.flc.bk

import android.view.Gravity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider

/** Android centers a floating window within the inset viewport. Offsets are absolute pixels,
 * independent of language direction or whether the activity occupies the whole display.
 */
internal fun DialogPane.dialogOffset(): IntOffset = area.center - viewport.center

/** A dialog lives in its own Android window, outside the activity's Compose clipping bounds.
 * Only modify position. The original window, focus manager, security flags and dismissal
 * handlers survive a posture change. Restore the original gravity and offsets on unfolding.
 */
@Composable
private fun PositionPaneWindow(pane: DialogPane?) {
    if (pane == null) return
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window ?: return
    fun position(gravity: Int, offset: IntOffset) {
        val attrs = window.attributes
        if (attrs.gravity == gravity && attrs.x == offset.x && attrs.y == offset.y) return
        attrs.gravity = gravity
        attrs.x = offset.x
        attrs.y = offset.y
        window.attributes = attrs
    }
    DisposableEffect(window) {
        val gravity = window.attributes.gravity
        val initial = IntOffset(window.attributes.x, window.attributes.y)
        onDispose { if (view.isAttachedToWindow) position(gravity, initial) }
    }
    SideEffect { position(Gravity.CENTER, pane.dialogOffset()) }
}

/** Let Compose size a folded dialog from its measured contents instead of the platform's
 * full-window minimum width. Keep every security, inset and dismissal option unchanged.
 */
internal fun DialogProperties.forPane(pane: DialogPane?): DialogProperties =
    if (pane == null || !usePlatformDefaultWidth) this else DialogProperties(
        dismissOnBackPress = dismissOnBackPress,
        dismissOnClickOutside = dismissOnClickOutside,
        securePolicy = securePolicy,
        usePlatformDefaultWidth = false,
        decorFitsSystemWindows = decorFitsSystemWindows
    )

@Composable
private fun Modifier.paneBounds(pane: DialogPane?): Modifier {
    if (pane == null) return this
    return with(LocalDensity.current) {
        this@paneBounds.sizeIn(
            maxWidth = (pane.area.width.toDp() - 16.dp).coerceAtLeast(1.dp),
            maxHeight = (pane.area.height.toDp() - 16.dp).coerceAtLeast(1.dp)
        )
    }
}

/** Keep Material's title, measured body, action wrapping, focus and accessibility semantics. */
@Composable
internal fun PaneAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties()
) {
    val pane = LocalDialogPane.current
    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = Modifier.paneBounds(pane),
        confirmButton = { PositionPaneWindow(pane); confirmButton() },
        dismissButton = dismissButton,
        title = title,
        text = text,
        properties = properties.forPane(pane)
    )
}

/** Full list dialogs retain their own size caps and scrolling inside the pane. */
@Composable
internal fun PaneDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    content: @Composable () -> Unit
) {
    val pane = LocalDialogPane.current
    Dialog(onDismissRequest, properties.forPane(pane)) {
        PositionPaneWindow(pane)
        Box(Modifier.paneBounds(pane), propagateMinConstraints = true) { content() }
    }
}

/** A short tabletop pane cannot show a square code between a title and action bar.
 * Keep the existing secure scanner body and controls, with separate scrolling for each side.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PaneLoginDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    properties: DialogProperties
) {
    val pane = LocalDialogPane.current
    val density = LocalDensity.current
    val height = with(density) { pane?.area?.height?.toDp() ?: 0.dp }
    if (pane == null || height >= 460.dp) {
        PaneAlertDialog(onDismissRequest, confirmButton, dismissButton, title, text, properties)
        return
    }
    BasicAlertDialog(onDismissRequest, modifier = Modifier.paneBounds(pane), properties = properties.forPane(pane)) {
        PositionPaneWindow(pane)
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val width = with(density) { pane.area.width.toDp() }
                val square = minOf(244.dp, height - 40.dp, (width - 48.dp) * .56f).coerceAtLeast(1.dp)
                Box(Modifier.width(square)) { text() }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    ProvideTextStyle(MaterialTheme.typography.titleMedium) { title() }
                    Spacer(Modifier.height(6.dp))
                    confirmButton()
                    dismissButton()
                }
            }
        }
    }
}

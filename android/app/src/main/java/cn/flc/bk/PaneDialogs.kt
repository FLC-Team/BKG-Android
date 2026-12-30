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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

/** The content owns its scroll position, including lazy grids, pinned previews and forms.
 * Only simple messages opt into a scrolling body here. Never give nested lists infinite height.
 */
@Composable
internal fun PaneAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
    scrollBody: Boolean = false, warning: Boolean = false
) {
    ModalSheet(onDismissRequest, properties) { cancel ->
        PromptContent(title, text, confirmButton, dismissButton, scrollBody, warning,
            cancel.takeIf { properties.dismissOnBackPress })
    }
}

@Composable
private fun PromptContent(
    title: (@Composable () -> Unit)?, body: (@Composable () -> Unit)?,
    confirm: @Composable () -> Unit, secondary: (@Composable () -> Unit)?,
    scrollBody: Boolean, warning: Boolean, cancel: (() -> Unit)?
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxHeight < 360.dp
        val gap = if (compact) 6.dp else 14.dp
        val inset = if (compact || maxWidth < 330.dp) 10.dp else 16.dp
        val headerLimit = maxOf(48.dp, maxHeight * .28f)
        val footerLimit = maxOf(52.dp, maxHeight * .35f)
        Column(Modifier.fillMaxWidth().padding(start = inset, end = inset, bottom = gap),
            verticalArrangement = Arrangement.spacedBy(gap)) {
            if (title != null) {
                Row(Modifier.fillMaxWidth().padding(start = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).heightIn(max = headerLimit)
                        .verticalScroll(rememberScrollState()).semantics { heading() }) {
                        ProvideTextStyle(MaterialTheme.typography.titleMedium.copy(fontSize = 19.sp, lineHeight = 26.sp)) {
                            title()
                        }
                    }
                    if (cancel != null) SheetCloseButton(cancel, "关闭面板")
                }
            }
            if (body != null) {
                Box(Modifier.fillMaxWidth().weight(1f, fill = false).sheetCard().padding(inset)) {
                    val scroll = if (scrollBody) Modifier.verticalScroll(rememberScrollState()) else Modifier
                    Column(Modifier.fillMaxWidth().then(scroll)) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium) { body() }
                    }
                }
            }
            PromptActions(confirm, secondary, Modifier.heightIn(max = footerLimit), warning)
        }
    }
}

/** Supply the style only to buttons directly in an action slot. A slot may be empty,
 * change while a request is running, or refresh content without leaving the sheet.
 */
internal class PromptButton(val modifier: Modifier, val colors: ButtonColors)
internal val LocalPromptButton = compositionLocalOf<PromptButton?> { null }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PromptActions(
    confirm: @Composable () -> Unit, secondary: (@Composable () -> Unit)?, modifier: Modifier = Modifier,
    warning: Boolean = false
) {
    val c = MaterialTheme.colorScheme
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val stack = maxWidth < 230.dp * scale && maxHeight >= 106.dp
        val scroll = if (constraints.hasBoundedHeight) Modifier.verticalScroll(rememberScrollState()) else Modifier
        FlowRow(Modifier.fillMaxWidth().then(scroll),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
            maxItemsInEachRow = if (stack) 1 else 2) {
            val target = Modifier.weight(1f).heightIn(min = 48.dp)
            fun style(primary: Boolean) = PromptButton(target, ButtonColors(
                containerColor = if (!primary) c.onSurface.copy(.075f) else if (warning) c.errorContainer else c.primary,
                contentColor = if (!primary) c.onSurface else if (warning) c.onErrorContainer else c.onPrimary,
                disabledContainerColor = c.onSurface.copy(.055f), disabledContentColor = c.onSurface.copy(.38f)
            ))
            if (secondary != null) CompositionLocalProvider(LocalPromptButton provides style(false)) { secondary() }
            CompositionLocalProvider(LocalPromptButton provides style(true)) { confirm() }
        }
    }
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

/** Short windows put the scanner and actions side by side. Measure the code against
 * the actual space below the grip and above system bars; keep the secure window intact.
 */
@Composable
internal fun PaneLoginDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    properties: DialogProperties
) {
    ModalSheet(onDismissRequest, properties) { cancel ->
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxHeight >= 420.dp) {
                PromptContent(title, text, confirmButton, dismissButton, false, false,
                    cancel.takeIf { properties.dismissOnBackPress })
            } else {
                val square = minOf(244.dp, maxHeight - 24.dp, (maxWidth - 32.dp) * .54f).coerceAtLeast(1.dp)
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.width(square)) { text() }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ProvideTextStyle(MaterialTheme.typography.titleMedium) { title() }
                        PromptActions(confirmButton, dismissButton)
                    }
                }
            }
        }
    }
}

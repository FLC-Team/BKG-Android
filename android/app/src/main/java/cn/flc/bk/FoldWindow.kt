package cn.flc.bk

import android.app.Activity
import android.util.Log
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Collect only while started. A flat, non-occluding fold preserves ordinary tablet layout. */
@Composable
internal fun rememberBarriers(activity: Activity): List<FoldBarrier> {
    val changes = remember(activity) {
        WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).map { layout ->
            layout.displayFeatures.filterIsInstance<FoldingFeature>().mapNotNull { feature ->
                if (!feature.isSeparating && feature.occlusionType != FoldingFeature.OcclusionType.FULL) null
                else with(feature.bounds) {
                    FoldBarrier(IntRect(left, top, right, bottom), feature.orientation == FoldingFeature.Orientation.VERTICAL)
                }
            }
        }.distinctUntilChanged().catch { error ->
            if (error is CancellationException || error !is Exception) throw error
            Log.w("FoldWindow", "posture unavailable: " + error.javaClass.simpleName)
            emit(emptyList())
        }
    }
    return changes.collectAsStateWithLifecycle(emptyList()).value
}

internal data class DialogPane(val viewport: IntRect, val area: IntRect)
internal val LocalDialogPane = compositionLocalOf<DialogPane?> { null }

/** Put both panes in the same subcomposition. Moving a live detail or queue between two
 * distinct BoxWithConstraints subcompositions can attach a node before its old parent releases it.
 * WindowManager reports absolute pixels. Place both panes relative to the inset parent.
 */
@Composable
internal fun FoldWindow(
    barriers: List<FoldBarrier>,
    modifier: Modifier = Modifier,
    secondary: @Composable (visible: Boolean) -> Unit,
    keepSecondaryHost: Boolean = false,
    main: @Composable BoxScope.(separated: Boolean, width: Dp, height: Dp) -> Unit
) {
    var origin by remember { mutableStateOf(IntOffset.Zero) }
    BoxWithConstraints(
        modifier.onGloballyPositioned { origin = it.positionInWindow().round() },
        contentAlignment = AbsoluteAlignment.TopLeft
    ) {
        val density = LocalDensity.current
        val size = IntSize(constraints.maxWidth, constraints.maxHeight)
        val viewport = IntRect(origin, size)
        val panes = remember(viewport, barriers, density.density) {
            safePanes(viewport, barriers, density.density)
        }
        fun place(area: IntRect): Modifier = with(density) {
            Modifier.absoluteOffset { area.topLeft - origin }
                .requiredSize(area.width.toDp(), area.height.toDp())
                .then(if (barriers.isEmpty()) Modifier else Modifier.clipToBounds())
        }
        val first = panes.primary
        val dialog = if (first == viewport) null else DialogPane(viewport, first)
        CompositionLocalProvider(LocalDialogPane provides dialog) {
            Box(place(first)) {
                main(panes.secondary != null, with(density) { first.width.toDp() }, with(density) { first.height.toDp() })
            }
        }
        val area = panes.secondary
        // Keep the outgoing detail's parent attached until movableContentOf releases it.
        // A dormant host has no children with data, focus, input or animation observers.
        if (area != null || keepSecondaryHost) {
            CompositionLocalProvider(LocalDialogPane provides area?.let { DialogPane(viewport, it) }) {
                Box(if (area == null) Modifier.size(0.dp) else place(area)) { secondary(area != null) }
            }
        }
    }
}

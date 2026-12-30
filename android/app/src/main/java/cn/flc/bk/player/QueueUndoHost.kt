package cn.flc.bk.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.ButtonDefaults
import cn.flc.bk.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.sameSongQueue

internal class QueueMessage(
    val text: String, val expected: PlaybackState?, val undo: QueueEdit.Undo?,
    val deferred: Boolean, val until: Long
) {
    val actionable get() = undo != null || deferred

    fun canFinish(live: PlaybackState): Boolean = expected != null &&
        expected.sameSongQueue(live) && expected.playWhenReady == live.playWhenReady &&
        expected.seekRevision == live.seekRevision && !live.interrupted && live.failed == null
}

/** The host outlives the sheet, including a swipe on the last visible row.
 * Outgoing content keeps its label during the fade but immediately loses its action.
 */
@Composable
internal fun QueueUndoHost(modifier: Modifier = Modifier, lowPower: Boolean = false) {
    val message by Playback.queueMessages.collectAsStateWithLifecycle()
    val event = message
    var lastText by remember { mutableStateOf("") }
    if (event != null) SideEffect { lastText = event.text }
    val motion = rememberPlayerMotion(lowPower, rememberTouchExploration())
    AnimatedVisibility(event != null, modifier.widthIn(max = 560.dp),
        enter = if (motion) fadeIn() + slideInVertically { it / 2 } else EnterTransition.None,
        exit = if (motion) fadeOut() else ExitTransition.None) {
        Snackbar(modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            action = if (event?.actionable == true) ({
                TextButton(onClick = { Playback.undoQueue(event) },
                    colors = ButtonDefaults.textButtonColors(contentColor = SnackbarDefaults.actionColor)) { Text("撤销") }
            }) else null) {
            Text(event?.text ?: lastText)
        }
    }
}

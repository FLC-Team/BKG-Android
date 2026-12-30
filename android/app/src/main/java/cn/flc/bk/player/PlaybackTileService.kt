package cn.flc.bk.player

import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import cn.flc.bk.Catalog
import cn.flc.bk.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

internal enum class TileAction(val label: String) {
    PLAY("继续播放"), PAUSE("暂停播放"), CANCEL_WAIT("取消等待"), CANCEL_RESUME("取消自动恢复")
}

/** Process-local click target. Never send account identities, queue data or track
 * metadata to SystemUI. Position ticks on the same occurrence keep the same action.
 */
internal data class PlaybackTileCommand(
    val scope: PlaybackScope,
    val selected: SeekTarget,
    val revision: Long,
    val action: TileAction,
    val resumeIndex: Int = -1,
    val pending: Track? = null
)

/** A passive tile observes the existing player only while SystemUI is listening.
 * Binding, adding or removing the tile never opens a media session or requests focus.
 */
class PlaybackTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listening: Job? = null
    private var shown: PlaybackTileCommand? = null

    override fun onStartListening() {
        super.onStartListening()
        listening?.cancel()
        listening = scope.launch {
            combine(Playback.restoredScope, Playback.state, Catalog.active) { _, _, _ ->
                Playback.tileCommand()
            }.distinctUntilChanged().collect { render(it) }
        }
    }

    override fun onClick() {
        super.onClick()
        val expected = shown ?: return
        if (Playback.tileCommand() != expected) {
            render(Playback.tileCommand())
            return
        }
        val accepted = if (Build.VERSION.SDK_INT >= 35 && expected.action == TileAction.PLAY) {
            TilePlaybackActivity.show(this, expected)
        } else Playback.executeTile(this, expected)
        if (!accepted) {
            Toast.makeText(this, "请在 BetterKuGou 中继续播放", Toast.LENGTH_SHORT).show()
        }
        render(Playback.tileCommand())
    }

    /** Push only the generic action and a monochrome icon. The same tile may
     * appear above a locked screen or stay cached after the process exits.
     */
    private fun render(command: PlaybackTileCommand?) {
        shown = null
        try {
            val tile = qsTile ?: return
            val action = command?.action
            val active = action != null && action != TileAction.PLAY
            val label = action?.label ?: "暂无可续播的歌曲"
            tile.state = when {
                action == null -> Tile.STATE_UNAVAILABLE
                active -> Tile.STATE_ACTIVE
                else -> Tile.STATE_INACTIVE
            }
            tile.label = "BetterKuGou"
            tile.icon = Icon.createWithResource(this, if (active) R.drawable.bk_tile_pause else R.drawable.bk_tile)
            if (Build.VERSION.SDK_INT >= 29) tile.subtitle = label
            tile.contentDescription = "BetterKuGou，$label"
            tile.updateTile()
            shown = command
        } catch (e: IllegalStateException) {
            Log.w("PlaybackTile", "system panel unavailable: ${e.javaClass.simpleName}")
        } catch (e: SecurityException) {
            Log.w("PlaybackTile", "system panel access denied: ${e.javaClass.simpleName}")
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        shown = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

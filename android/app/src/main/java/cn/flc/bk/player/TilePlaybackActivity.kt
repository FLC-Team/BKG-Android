package cn.flc.bk.player

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import cn.flc.bk.AppPalette
import cn.flc.bk.AppearanceChoice
import cn.flc.bk.MenuIcons
import cn.flc.bk.PageIcon
import cn.flc.bk.readAppearance
import cn.flc.bk.sheetBackground
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Some Android 15 builds allow a tile to start a media service but deny its
 * audio focus. Show progress for that explicit play click in a small foreground
 * window. No activity is launched for a headset key, cancellation or pause.
 */
class TilePlaybackActivity : ComponentActivity() {
    companion object {
        private const val TIMEOUT = 5_000L
        private class Click(val command: PlaybackTileCommand) {
            val id = UUID.randomUUID().toString()
            val time = SystemClock.elapsedRealtime()
        }
        private var pending: Click? = null

        /** SystemUI receives a one-shot identifier only. A second click replaces
         * the first, and process death or an expired click cannot restore a song.
         */
        @RequiresApi(35)
        internal fun show(tile: TileService, command: PlaybackTileCommand): Boolean {
            val click = Click(command)
            val intent = Intent(tile, TilePlaybackActivity::class.java)
                .setAction(click.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            pending = click
            try {
                tile.startActivityAndCollapse(PendingIntent.getActivity(tile, 0, intent,
                    PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE))
                Handler(Looper.getMainLooper()).postDelayed({
                    if (pending?.id == intent.action) pending = null
                }, TIMEOUT)
                return true
            } catch (e: RuntimeException) {
                pending = null
                Log.w("PlaybackTile", "cannot show playback status: ${e.javaClass.simpleName}")
                return false
            }
        }
    }

    private var message by mutableStateOf("正在继续播放…")
    private var consumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setGravity(Gravity.BOTTOM)
        val unit = resources.displayMetrics.density
        window.attributes = window.attributes.apply { y = (48 * unit).toInt() }
    }

    override fun onResume() {
        super.onResume()
        if (consumed) return
        consumed = true
        val click = pending?.takeIf { it.id == intent.action } ?: return finish()
        pending = null
        if (SystemClock.elapsedRealtime() - click.time > TIMEOUT ||
            !Playback.executeTile(this, click.command)) return finish()
        lifecycleScope.launch {
            val result = withTimeoutOrNull(1_500) {
                Playback.state.first { it.playing || it.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK }
            }
            message = when {
                result?.playing == true -> "已继续播放"
                result != null -> "等待网络"
                Playback.state.value.playWhenReady -> "正在加载"
                else -> "未恢复播放"
            }
            delay(850)
            finish()
        }
        // Consume the click before composing. This short-lived window needs no cover or wallpaper.
        setContent {
            val choice by produceState(AppearanceChoice()) {
                value = withContext(Dispatchers.IO) { readAppearance() }
            }
            val dark = isSystemInDarkTheme()
            val colors = remember(choice, dark) { choice.resolved(dark) }
            AppPalette(colors, 1f) { TilePlaybackStatus(message) }
        }
    }
}

/** A passive live announcement. Keep the underlying app visible as playback resumes. */
@Composable
internal fun TilePlaybackStatus(message: String) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).widthIn(max = 560.dp)
        .shadow(6.dp, RoundedCornerShape(26.dp)).sheetBackground()
        .padding(start = 12.dp, end = 20.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(36.dp).background(colors.primary, CircleShape), contentAlignment = Alignment.Center) {
            PageIcon(MenuIcons.music, null, tint = colors.onPrimary)
        }
        Text("BetterKuGou · $message", Modifier.weight(1f, fill = false)
            .semantics { liveRegion = LiveRegionMode.Polite },
            color = colors.onSurface, style = MaterialTheme.typography.bodyMedium)
    }
}

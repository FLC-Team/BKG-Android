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
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.lifecycle.lifecycleScope
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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

    private lateinit var label: TextView
    private var consumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setGravity(Gravity.BOTTOM)
        val unit = resources.displayMetrics.density
        window.attributes = window.attributes.apply { y = (48 * unit).toInt() }
        label = TextView(this).apply {
            val padding = (18 * unit).toInt()
            setPadding(padding, padding, padding, padding)
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            text = "BetterKuGou · 正在继续播放…"
        }
        setContentView(label)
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
            label.text = when {
                result?.playing == true -> "BetterKuGou · 已继续播放"
                result != null -> "BetterKuGou · 等待网络"
                Playback.state.value.playWhenReady -> "BetterKuGou · 正在加载"
                else -> "BetterKuGou · 未恢复播放"
            }
            delay(850)
            finish()
        }
    }
}

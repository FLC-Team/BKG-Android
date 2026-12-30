package cn.flc.bk.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.content.IntentCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaButtonReceiver
import androidx.media3.session.MediaSession
import cn.flc.bk.R
import java.security.MessageDigest

/** Media3 registers this receiver with Android for a session which has gone away.
 * Only a fresh system play gesture may start the private service. A notification's
 * session-specific pending intent never passes through this receiver.
 */
@OptIn(UnstableApi::class)
class ResumeButtonReceiver : MediaButtonReceiver() {
    override fun shouldStartForegroundService(intent: Intent): Boolean {
        val event = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            ?: return false
        if (event.isCanceled || event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0 ||
            event.keyCode !in listOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_HEADSETHOOK) || !Playback.hasResumeTarget()) return false
        // Android may still route to this receiver while a paused service is alive.
        // Starting it again would create a second foreground-service obligation.
        val toggle = event.keyCode != KeyEvent.KEYCODE_MEDIA_PLAY
        if (Playback.handleLiveResumeButton(toggle)) return false
        // Media3 1.5 forwards the old session URI on older Android versions. The
        // queue owns source resolution, so never pass that URI to the new player.
        intent.data = null
        intent.action = RESUME_BUTTON
        // Two presses can both pass the live-service check before Android
        // delivers either start. Preserve the validated gesture for the second.
        intent.putExtra(RESUME_TOGGLE, toggle)
        return true
    }
}

internal const val RESUME_BUTTON = "cn.flc.bk.RESUME_BUTTON"
internal const val RESUME_TOGGLE = "cn.flc.bk.RESUME_TOGGLE"
internal const val RECENT_TURN = "cn.flc.bk.RECENT_TURN"
internal const val RECENT_INDEX = "cn.flc.bk.RECENT_INDEX"
internal const val TILE_PREVIOUS_INDEX = "cn.flc.bk.TILE_PREVIOUS_INDEX"

/** Remember only which confirmed recording actually played. A generic play button
 * cannot grant access to a different account, a different row or a different source policy.
 */
internal class ResumeTarget(context: Context) {
    private val prefs = context.getSharedPreferences("media_resume", Context.MODE_PRIVATE)

    @kotlin.OptIn(ExperimentalStdlibApi::class)
    private fun key(owner: String, track: Track, localOnly: Boolean): String {
        val identity = listOf(owner, localOnly.toString(), track.id).joinToString("\u0000")
        return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).toHexString()
    }

    fun remember(owner: String, order: PlayQueue) {
        val target = key(owner, order.current ?: return, order.localOnly)
        if (!matches(target)) prefs.edit().putString("recording", target).apply()
    }

    private fun matches(value: String) = prefs.getString("recording", null) == value
    fun permits(owner: String, order: PlayQueue) =
        order.current?.let { permits(owner, it, order.localOnly) } == true
    fun permits(owner: String, track: Track, localOnly: Boolean) = matches(key(owner, track, localOnly))
    fun available() = prefs.contains("recording")
    fun clear() { prefs.edit().remove("recording").apply() }
}

/** A cold receiver and a stalled stream have no READY player for Media3 to notify about.
 * Use the same notification ID and token until the first real playback update takes over.
 */
@OptIn(UnstableApi::class)
internal fun PlaybackService.promoteForPlayback(session: MediaSession): Boolean {
    val manager = getSystemService(NotificationManager::class.java) ?: return false
    val id = DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID
    val channel = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
    return try {
        val existing = manager.activeNotifications.firstOrNull { it.id == id }?.notification
        val notice = existing ?: run {
            if (manager.getNotificationChannel(channel) == null) {
                manager.createNotificationChannel(NotificationChannel(channel,
                    getString(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_NAME_RESOURCE_ID),
                    NotificationManager.IMPORTANCE_LOW))
            }
            Notification.Builder(this, channel)
                .setSmallIcon(R.drawable.bk_music)
                .setContentTitle("BetterKuGou")
                .setContentText("正在准备播放…")
                .setStyle(Notification.MediaStyle().setMediaSession(session.platformToken))
                .setContentIntent(session.sessionActivity)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .build()
        }
        startForeground(id, notice)
        true
    } catch (error: IllegalStateException) {
        Log.w("Playback", "media foreground unavailable: ${error.javaClass.simpleName}")
        false
    } catch (error: SecurityException) {
        Log.w("Playback", "media foreground denied: ${error.javaClass.simpleName}")
        false
    }
}

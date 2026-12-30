package cn.flc.bk.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.annotation.OptIn
import androidx.core.content.IntentCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One callback per session. Unplugging also vetoes a slow load or an outstanding focus regain. */
@OptIn(UnstableApi::class)
internal class HeadsetControls(
    private val intent: PlaybackIntent,
    private val scope: CoroutineScope,
    private val next: () -> Unit,
    private val transport: (Boolean) -> Unit,
    private val doubleTapEnabled: Boolean = true,
    private val resumePrevious: () -> Boolean = { false },
    private val duringRestore: (cancel: Boolean) -> Boolean = { false },
    private val pause: (PlaybackReason) -> Unit
) : BroadcastReceiver(), MediaSession.Callback {
    private var closed = false
    private var delayed: Job? = null

    override fun onReceive(context: Context, event: Intent) {
        if (!closed && event.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
            pause(PlaybackReason.OUTPUT_DISCONNECTED)
        }
    }

    override fun onMediaButtonEvent(
        session: MediaSession,
        controllerInfo: MediaSession.ControllerInfo,
        mediaButtonIntent: Intent
    ): Boolean {
        if (closed) return true
        val key = IntentCompat.getParcelableExtra(mediaButtonIntent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            ?: return false
        val legacy = controllerInfo.controllerVersion == MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION
        // A session-specific notification button refers to its displayed row.
        // Only a generic media key may ask for the previous audible selection.
        val generic = legacy && mediaButtonIntent.data == null
        // The cold session has no decoder yet. Its first press already requested
        // Play, so consulting the idle player's toggle state would reverse Cancel.
        if (generic && key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0 && !key.isCanceled) {
            when (key.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY -> if (duringRestore(false)) return true
                KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_HEADSETHOOK -> if (duringRestore(true)) return true
            }
        }
        if (generic && key.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY &&
            key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0 && !key.isCanceled && resumePrevious()) return true
        return handleToggle(key, legacy, generic)
    }

    /** Media3 normally decides the result of a handset single tap *after* the double-tap
     * timeout. Own just that wait so a newer pause or unplug cannot turn it into a play.
     * Notification controls, TV and explicit transport keys retain their Media3 routing.
     */
    internal fun handleToggle(key: KeyEvent, legacy: Boolean = true, generic: Boolean = legacy): Boolean {
        if (key.keyCode != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && key.keyCode != KeyEvent.KEYCODE_HEADSETHOOK) return false
        if (closed || key.repeatCount > 0 || key.isCanceled) return true
        if (key.action != KeyEvent.ACTION_DOWN) return false
        if (intent.interrupted) {
            pause(PlaybackReason.HEADSET_PAUSE)
            return true
        }
        if (!legacy || !doubleTapEnabled) return false
        delayed?.cancel()
        val tap = intent.press(key.deviceId)
        if (tap == null) next()
        else delayed = scope.launch {
            delay(ViewConfiguration.getDoubleTapTimeout().toLong())
            if (!closed && intent.consume(tap) && !(tap.play && generic && resumePrevious())) transport(tap.play)
        }
        return true
    }

    fun close() {
        closed = true
        delayed?.cancel()
        intent.cancelTap()
    }
}

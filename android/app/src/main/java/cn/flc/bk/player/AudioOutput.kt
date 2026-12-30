package cn.flc.bk.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.SystemClock
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Keep the decoder's transport intent separate from a pending song's play request. During
 * a pause fade Media3 still reports playWhenReady until the final sample has faded out.
 */
internal class OutputFade(private val scope: CoroutineScope) {
    private var task: Job? = null
    private var pausing = false

    fun continues(playWhenReady: Boolean) = playWhenReady && !(pausing && task?.isActive == true)

    fun cancel() {
        task?.cancel()
        task = null
    }

    /** Publish ownership before starting. A synchronous Media3 callback can reverse even
     * a zero-duration ramp and must prevent its predecessor from abandoning the new focus.
     */
    fun start(pausing: Boolean, change: suspend CoroutineScope.() -> Unit, finish: () -> Unit) {
        cancel()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            task = coroutineContext[Job]
            this@OutputFade.pausing = pausing
            ensureActive()
            change()
            ensureActive()
            finish()
        }
    }
}

/** Ramps operate on the undimmed envelope. A notification can arrive or finish at
 * any frame of a crossfade, so neither deck may cache an already attenuated gain.
 */
internal class OutputGain {
    private var scale = 1f

    fun level(volume: Float) = (volume / scale).coerceIn(0f, 1f)
    fun volume(level: Float) = level.coerceIn(0f, 1f) * scale

    fun duck(enabled: Boolean) {
        scale = if (enabled) .2f else 1f
    }
}

/** One focus owner for both decks. A muted or paused candidate never requests audio focus. */
internal class AudioOutput(
    context: Context,
    scope: CoroutineScope,
    private val onFocus: (Int) -> Unit,
    private var master: Float = 1f
) {
    private val manager = requireNotNull(context.getSystemService(AudioManager::class.java))
    private val focus = AudioLease<AudioFocusRequest>()
    val focusRegistered get() = focus.registered
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()
    private var outgoing: ExoPlayer? = null
    val crossfading get() = outgoing != null
    private val fade = OutputFade(scope)
    private val gain = OutputGain()
    // Keep the two fade envelopes independent of master volume. A crossfade can
    // continue while muted, when the players' actual volumes are both zero.
    private var activeLevel = 0f
    private var outgoingLevel = 0f
    private var lastVolumeRead = Long.MIN_VALUE
    private var audible = false

    fun continues(active: ExoPlayer) = fade.continues(active.playWhenReady)

    /** Poll at most once per second during steady playback, rechecking boundaries before a claim. */
    fun audible(now: Long, boundary: Boolean = false, nearClaim: Boolean = false): Boolean {
        // While muted, an imminent threshold must not keep polling the system ten times a second.
        if (boundary || (nearClaim && audible) || lastVolumeRead == Long.MIN_VALUE || now - lastVolumeRead >= 1000) {
            audible = !manager.isStreamMute(AudioManager.STREAM_MUSIC)
            lastVolumeRead = now
        }
        return audible
    }

    /** A delayed LOSS or GAIN from a previous request cannot affect the new listening session. */
    fun acquire(beforeRequest: () -> Unit): Boolean = focus.acquire {
        beforeRequest()
        lateinit var request: AudioFocusRequest
        request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            // This is music. Let Android lower the output for brief notifications.
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener { change ->
                if (focus.owns(request)) onFocus(change)
            }.build()
        if (manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) request
        else {
            manager.abandonAudioFocusRequest(request)
            null
        }
    }

    fun abandon() {
        focus.release()?.let { manager.abandonAudioFocusRequest(it) }
        gain.duck(false)
    }

    private fun applyLevels(active: ExoPlayer) {
        active.volume = gain.volume(activeLevel * master)
        outgoing?.volume = gain.volume(outgoingLevel * master)
    }

    fun setMaster(active: ExoPlayer, level: Float) {
        master = level
        applyLevels(active)
    }

    /** A newly confirmed paused deck must not inherit the previous deck's gain. */
    fun silenceDeck(active: ExoPlayer) {
        activeLevel = 0f
        active.volume = 0f
    }

    /** A focus change adjusts both decks without changing transport intent. */
    fun duck(active: ExoPlayer, enabled: Boolean) {
        gain.duck(enabled)
        applyLevels(active)
    }

    /** Only one fading deck may survive a confirmed switch. A newer command supersedes its ramp. */
    fun settle() {
        fade.cancel()
        outgoing?.release()
        outgoing = null
    }

    /** Finish only a two-deck overlap. Never interrupt a user pause ramp on the active deck. */
    fun finishTransition(active: ExoPlayer) {
        if (!crossfading) return
        settle()
        activeLevel = 1f
        applyLevels(active)
    }

    fun transition(old: ExoPlayer, active: ExoPlayer, duration: Long) {
        settle()
        if (old.isPlaying && duration > 0) {
            outgoing = old
            outgoingLevel = activeLevel
        } else old.release()
        silenceDeck(active)
        play(active, duration)
    }

    private suspend fun CoroutineScope.ramp(duration: Long, step: (Float) -> Unit) {
        val started = SystemClock.elapsedRealtime()
        // The first frame must preserve the exact starting gain. Sampling the
        // clock twice here could credit the still-silent deck as the last heard.
        var amount = if (duration <= 0) 1f else 0f
        while (true) {
            ensureActive()
            step(amount)
            if (amount >= 1f) break
            delay(16)
            amount = ((SystemClock.elapsedRealtime() - started).toFloat() / duration).coerceAtMost(1f)
        }
        ensureActive()
    }

    fun play(active: ExoPlayer, duration: Long = 150) {
        val from = activeLevel
        val before = if (outgoing != null) outgoingLevel else 0f
        fade.start(pausing = false, change = {
            active.play()
            ramp((duration * (1f - from)).toLong()) { amount ->
                activeLevel = from + (1f - from) * amount
                outgoingLevel = before * (1f - amount)
                applyLevels(active)
            }
        }) {
            outgoing?.release()
            outgoing = null
        }
    }

    /** Reversing a pause starts at the current gain, without a delayed stale pause callback. */
    fun pause(active: ExoPlayer, smooth: Boolean, abandonFocus: Boolean = true) {
        settle()
        val from = activeLevel
        val duration = if (smooth && active.isPlaying) (150 * abs(from)).toLong() else 0
        fade.start(pausing = true, change = {
            ramp(duration) {
                activeLevel = from * (1f - it)
                applyLevels(active)
            }
            active.pause()
        }) {
            if (abandonFocus) abandon()
        }
    }
}

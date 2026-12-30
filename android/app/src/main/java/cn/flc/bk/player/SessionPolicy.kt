package cn.flc.bk.player

import cn.flc.bk.conflictsWith
import cn.flc.bk.localContentUri
import cn.flc.bk.localReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/** A bound Android service may outlive its playback session. Only an explicit app request opens a new one. */
internal class SessionLifetime {
    var running = false
        private set

    fun open(waitingForCommand: Boolean): Boolean {
        if (running || !waitingForCommand) return false
        running = true
        return true
    }

    fun close(): Boolean {
        if (!running) return false
        running = false
        return true
    }

    fun accepts(source: Any, current: Any) = running && source === current

    fun canFallback(targetedButton: Boolean) = running && !targetedButton
}

/** A real horizontal drag owns only the current turn and seek revision. The newest window
 * wins without retaining a View, queue, decoder or account. Its cancellation never seeks.
 */
internal class ScrubGuard {
    class Drag(val target: SeekTarget, val revision: Long) {
        fun matches(turn: Long, index: Int, seekRevision: Long) =
            revision == seekRevision && target.matches(turn, index)
    }
    private var latest: Drag? = null
    val held get() = latest != null

    fun begin(target: SeekTarget, revision: Long) = Drag(target, revision).also { latest = it }

    fun release(drag: Drag): Boolean {
        if (latest !== drag) return false
        latest = null
        return true
    }

    fun cancel() { latest = null }
}

/** A temporary interruption suppresses sound without changing the requested transport state. */
internal class PlaybackIntent {
    var requested = false
        private set
    private val interruption = MutableStateFlow(false)
    val focusInterruption = interruption.asStateFlow()
    val interrupted get() = interruption.value

    /** A network handover can finish while a different app still holds transient focus. */
    suspend fun awaitFocusReturn() {
        interruption.first { !it }
    }

    /** The pending key is an absolute instruction from the press, never a future toggle.
     * Identity matters even if a newer press came from the same device with the same goal.
     */
    class Tap(val device: Int, val play: Boolean)
    private var pending: Tap? = null
    val pendingPause get() = pending?.play == false

    /** Two presses from one device mean "next". Another device starts a separate gesture. */
    fun press(device: Int): Tap? {
        val doubleTap = pending?.device == device
        pending = if (doubleTap) null else Tap(device, !requested)
        return pending
    }

    fun consume(tap: Tap): Boolean {
        if (pending !== tap) return false
        pending = null
        return true
    }

    fun cancelTap() { pending = null }

    fun request(play: Boolean) {
        cancelTap()
        requested = play
        if (!play) interruption.value = false
    }

    /** A focus loss during a user pause fade must complete the pause and abandon focus. */
    fun interrupt(): Boolean {
        cancelTap()
        interruption.value = requested
        return interrupted
    }

    fun regain(): Boolean {
        val resume = interrupted && requested
        interruption.value = false
        return resume
    }

    val allowsResume get() = requested && !interrupted && !pendingPause

    /** A focus gain or explicit resume can target a pending successor while its
     * predecessor is already at ENDED. A seek which keeps the predecessor inherits
     * that intent only when there is no remaining owner or pending headset pause.
     */
    fun resumeOnTailSeek(ended: Boolean, hasPending: Boolean, decoderRequested: Boolean) =
        ended && !hasPending && !decoderRequested && allowsResume
}

/** Every request uses a distinct listener. Compare by identity, including after reacquiring the same focus type. */
internal class AudioLease<T : Any> {
    private var owner: T? = null
    val registered get() = owner != null

    fun acquire(request: () -> T?): Boolean {
        if (owner == null) owner = request()
        return owner != null
    }

    fun owns(value: T) = owner === value

    fun release(): T? = owner.also { owner = null }
}

/** Keep the exact confirmed cursor, insertion order and shuffle history when a document is reauthorized. */
internal fun PlayQueue.withLocalGrant(uri: String?): PlayQueue {
    val song = current ?: return this
    if (uri == null || uri == song.uri || !localContentUri(uri) || !song.localReference()) return this
    return copy(tracks = tracks.map {
        if (it.id == song.id && it.localReference() && !it.conflictsWith(song)) {
            it.copy(uri = uri, artwork = "")
        } else it
    })
}

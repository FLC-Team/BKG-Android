package cn.flc.bk.player

/** Only a pending selection has a stage. Rebuffering a confirmed source is unrelated. */
enum class PlaybackLoadStage { RESOLVING, BUFFERING, WAITING_FOR_NETWORK, CHECKING_LOCAL, WAITING_FOR_FOCUS }

/** A decoder candidate owns its phase even while speculative. Changing its queue coordinates
 * or promoting a preload keeps the phase, but a new attempt at the same track starts over.
 */
internal open class CandidateLoad<R : Any>(var request: R, preview: Boolean) {
    var preview = preview
        private set
    private var phase = PlaybackLoadStage.RESOLVING
    val pending get() = request.takeUnless { preview }
    val loadStage get() = phase.takeUnless { preview }

    fun promote(selection: R = request) {
        request = selection
        preview = false
    }

    fun waitingForNetwork(waiting: Boolean) {
        check(!preview && phase != PlaybackLoadStage.BUFFERING)
        phase = if (waiting) PlaybackLoadStage.WAITING_FOR_NETWORK else PlaybackLoadStage.RESOLVING
    }

    /** An old lookup cannot prepare its decoder after a replacement, cancellation or exit. */
    fun sourceReady(current: CandidateLoad<R>?): Boolean {
        if (this !== current || phase != PlaybackLoadStage.RESOLVING) return false
        phase = PlaybackLoadStage.BUFFERING
        return true
    }
}

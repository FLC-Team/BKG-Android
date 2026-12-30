package cn.flc.bk.player

import android.content.Context
import android.os.PowerManager
import android.util.Log
import androidx.media3.common.PlaybackException
import cn.flc.bk.isCloud
import cn.flc.bk.localMatchHash
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.bk_core.ApiException

/** Without an actual HTTP response only explicit connection failures qualify. */
internal fun streamInterrupted(code: Int) =
    code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
        code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT

internal const val MAX_PLAYBACK_BUFFER_MS = 20_000

/** Wait out brief rebuffering and require a distinct usable default route.
 * Either condition may arrive first. The decoder owns cancellation, so a
 * return to playback never leaves a network waiter or a polling timer.
 */
internal suspend fun PreloadRoute<*>.awaitStallHandover(origin: Any, stallMs: Long = 4_000L) {
    delay(stallMs)
    awaitUsable(repairing = true, excluding = origin)
}

/** A restored decoder must have played a full buffer before a new connection
 * failure can wait for a different network. Seeking, silence while paused and
 * other songs cannot supply that playback credit. Keep the Network in memory.
 */
internal class RepairedStream(val route: Any, private val startedAtMs: Long) {
    fun stable(elapsedMs: Long) = elapsedMs - startedAtMs >= MAX_PLAYBACK_BUFFER_MS

    fun canHandover(elapsedMs: Long, code: Int) =
        stable(elapsedMs) && streamInterrupted(code)
}

/** Keep grant errors separate from media responses and generic network failures. */
internal fun grantInterrupted(error: Throwable) =
    error is IllegalStateException &&
        (error.cause is ApiException.Timeout || error.cause is ApiException.PlaybackUnavailable ||
            error.cause is ApiException.PlaybackConnectionInterrupted)

/** The native client distinguishes a reset before response headers from a rejected
 * grant or a media read failure. Use the automatic handoff's existing retry for a
 * fresh connection, after route, focus and any new local match have been checked.
 */
internal fun PlaybackService.Request.freshHandoverGrant(failure: Throwable?): Boolean =
    automatic && recovered && !resume && !localOnly && choice.track.supportsQuality && !choice.track.isCloud &&
        failure is IllegalStateException && failure.cause is ApiException.PlaybackConnectionInterrupted

/** The native transport marks only early failures before catalogue response headers.
 * The original grant and the new connection share the desktop's 7.5 second deadline.
 * Network validation before the first request is outside this window. A repair
 * qualifies only when we know which route reset and can require a new one.
 */
internal fun PlaybackService.Request.reconnectBudget(
    failure: Throwable, elapsedMs: Long, sameQuality: Boolean, desired: PlaybackIntent, resetRoute: Any? = null
): Long? {
    val selection = manualSelection && !resume && !reopening && !recovered && !onlineOnly &&
        previousListen == null && replayAt == null && resetRoute == null && navigation?.canRecover != false
    val cold = resume && reopening && !recovered && !onlineOnly && resetRoute == null
    val repair = resume && recovered && !reopening && previousListen == null && resetRoute != null
    if (failure !is IllegalStateException || failure.cause !is ApiException.PlaybackConnectionInterrupted ||
        (!selection && !cold && !repair) || automatic || localOnly || !sameQuality ||
        !desired.requested || desired.pendingPause || elapsedMs !in 0L until 7_500L) return null
    val track = choice.track
    if (!track.supportsQuality || track.isCloud) return null
    if (!selection && choice.index != (previousListen?.index ?: choice.base.index)) return null
    return 7_500L - elapsedMs
}

/** Repeating one occurrence has no navigation cursor. Its replacement carries the
 * recovered flag itself and cannot skip to a different song or spend a second retry.
 */
private val PlaybackService.Request.automaticReplay: Boolean
    get() = automatic && !resume && replayAt != null && navigation == null

/** A paused decoder can report a network error after transient focus loss. Keep the
 * same repair pending in either event order, without spending its budget or requesting
 * a grant until both audio focus and an eligible route have returned. The index
 * may have changed while a stream was playing or its successor was preloading.
 * An index hint permits verification only. Single-row repeats open a fresh source.
 */
internal fun PlaybackService.Request.planRecovery(
    confirmed: Boolean, local: Boolean, sameQuality: Boolean, desired: PlaybackIntent,
    indexed: (Track) -> Boolean = { false }
): PlaybackService.Request? {
    if (recovered || localOnly || local || (allowsQuality && !sameQuality) ||
        !desired.requested || desired.pendingPause) return null
    if (confirmed) {
        if (!resume) return null
    } else if (!automatic || resume || (!automaticReplay && navigation?.canRecover != true)) return null
    val track = choice.track
    if (track.uri != null || !track.supportsQuality && !track.isCloud) return null
    val verify = (confirmed || navigation != null) && !onlineOnly && track.localMatchHash() != null && indexed(track)
    return copy(recovered = true, onlineOnly = !verify)
}

/** Called after local lookup, before the first online grant or the one allowed repair.
 * Reopening a confirmed song without a decoder is a first grant. The network deadline
 * never restarts. A validated route can outlive it only while the OS holds temporary
 * focus and our original listener is still registered to receive the return.
 */
internal suspend fun CandidateLoad<PlaybackService.Request>.awaitContinuation(
    route: PreloadRoute<*>?, desired: PlaybackIntent, repairing: Boolean,
    timeoutMs: Long = 10_000L, publish: () -> Unit,
    focusRegistered: () -> Boolean = { false }, excluding: Any? = null, resetRoute: Any? = null,
    current: () -> Boolean
): Boolean {
    if ((excluding != null || resetRoute != null) &&
        (preview || !repairing || !request.resume || !request.recovered || request.reopening)) return false
    val automaticGrant = request.automaticReplay || request.automatic && request.navigation != null
    if (preview || (!repairing && !automaticGrant && !request.reopening)) return true
    if (route == null) return !repairing
    if (!repairing && route.allowsPlayback(false)) return true
    if (!desired.requested || desired.pendingPause) return false
    // Media3 can fail before the connectivity callback invalidating the old route
    // reaches the main looper. Only a repair on an apparently healthy route waits
    // briefly for that callback. First grants never pay this cost. Include the
    // grace period in the same deadline, and expose a cancellable pending phase.
    fun usable() = route.allowsPlayback(repairing, excluding, resetRoute)
    val checkOldRoute = repairing && resetRoute == null && timeoutMs > 0 && usable() && !desired.interrupted
    if (checkOldRoute || !usable() || (repairing && desired.interrupted)) {
        waitingForNetwork(true)
        publish()
        val ready = withTimeoutOrNull(timeoutMs) {
            if (checkOldRoute) delay(minOf(250L, timeoutMs / 2))
            do {
                route.awaitUsable(repairing, excluding, resetRoute)
                desired.awaitFocusReturn()
            } while (!usable())
            true
        }
        if (ready != true) {
            // No polling or wake lock during a call. A pause cancels the candidate,
            // and losing the validated network after the deadline ends the attempt.
            if (timeoutMs <= 0L || !current() || !desired.requested || desired.pendingPause ||
                !desired.interrupted || !focusRegistered() || !usable()) return false
            if (!route.waitWhileInterrupted(repairing, desired, excluding, resetRoute)) return false
        }
        if (!current() || !desired.allowsResume || !usable()) return false
        waitingForNetwork(false)
        publish()
    }
    if (!current() || !usable() || !desired.allowsResume) return false
    // Direct picks have no navigation cursor. Previous/next share one retry
    // across every occurrence considered by the same command.
    return !repairing || request.resume || request.automaticReplay && request.recovered ||
        request.manualSelection && request.navigation == null ||
        request.navigation?.claimRecovery() == true
}

/** The command still owns its navigation budget. A newly selected row retains
 * neither the rejected row's online-only requirement nor its repair history.
 */
internal fun PlaybackService.Request.afterSkip(next: Choice) =
    copy(choice = next, onlineOnly = false, recovered = false)

/** Keep only the automatic command's budget after READY. A same-turn repair can carry
 * that budget through a second decoder. Selections, quality changes and retries have none.
 */
internal val PlaybackService.Request.confirmedNavigation: NavigationAttempts?
    get() = navigation?.takeIf { (automatic || resume) && !localOnly }

/** A repair of the confirmed row uses the live queue, whose priority prefix and shuffle
 * history were already committed. Never replay the previous transition's listening vote.
 */
internal fun PlaybackService.Request.afterTrackFailure(
    votes: ShuffleVotes, desired: PlaybackIntent
): PlaybackService.Request? {
    val attempts = navigation ?: return null
    if (localOnly || !desired.allowsResume) return null
    val failed = if (resume) {
        if (choice.index != choice.base.index) return null
        Choice(choice.base, choice.index, direction = 1)
    } else choice
    val next = attempts.next(failed, votes, trackFailure = true, wantsPlay = desired.requested,
        interrupted = desired.interrupted, automatic = automatic || resume) ?: return null
    return if (resume) PlaybackService.Request(next, automatic = true, navigation = attempts)
        else afterSkip(next)
}

internal val PlaybackService.Request.manualNavigation: Boolean
    get() = manualSelection && navigation != null && !automatic && !resume

/** The old deck releases its Media3 wake lock at pause, ENDED or failure. The next deck
 * prepares while paused. Cover only that gap, with one bounded lease per handoff.
 * Publication of new status or a retry must not extend the watchdog.
 */
internal class ContinuationLease(
    private val acquire: (Long) -> Unit,
    private val release: () -> Unit
) {
    private var waiting = false

    fun update(request: PlaybackService.Request?, needsBridge: Boolean, desired: PlaybackIntent) {
        val required = needsBridge && request != null &&
            (request.automatic || request.recovered || request.reopening || request.manualNavigation) &&
            desired.requested && !desired.interrupted && !desired.pendingPause
        if (waiting == required) return
        waiting = required
        if (required) acquire(40_000L) else release()
    }

    fun close() {
        if (waiting) release()
        waiting = false
    }

    companion object {
        fun create(context: Context): ContinuationLease {
            val power = context.getSystemService(PowerManager::class.java)
            val lock = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BetterKuGou:Continuation")
                ?.apply { setReferenceCounted(false) }
            return ContinuationLease(
                acquire = { timeout ->
                    try {
                        lock?.acquire(timeout)
                    } catch (e: SecurityException) {
                        Log.w("Playback", "continuation wake unavailable: ${e.javaClass.simpleName}")
                    }
                },
                release = { if (lock?.isHeld == true) lock.release() }
            )
        }
    }
}

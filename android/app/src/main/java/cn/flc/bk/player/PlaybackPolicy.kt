package cn.flc.bk.player

import cn.flc.bk.safeId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlin.math.abs

/** Ephemeral resolved media. Never put the signed URL into state, diagnostics or queue snapshots. */
class PlaybackSource(val url: String, val quality: String = "", internal val localMatch: Boolean = false) {
    override fun toString() = "PlaybackSource(redacted)"
}

internal val qualityOptions = linkedMapOf("128" to "标准 128 kbps", "320" to "高品 320 kbps",
    "flac" to "无损 FLAC", "high" to "高解析 HIGH")

internal val Track.supportsQuality: Boolean
    get() = uri == null && id.startsWith("kg:") && (!hash.isNullOrBlank() || safeId(audioId))

/** Name the candidate only on surfaces that keep the confirmed title. When
 * the current stream stalls, its name and format are already on screen.
 */
internal fun PlaybackState.loadingNotice(withTitle: Boolean = false): String? {
    val candidate = pending ?: return if (rebuffering && current != null && !interrupted && failed == null)
        "正在缓冲…" else null
    val stage = when (loadStage) {
        PlaybackLoadStage.WAITING_FOR_FOCUS -> "等待音频焦点恢复"
        PlaybackLoadStage.CHECKING_LOCAL -> "正在核对本机文件"
        PlaybackLoadStage.WAITING_FOR_NETWORK -> if (interrupted) "等待音频焦点恢复" else "等待网络恢复"
        PlaybackLoadStage.RESOLVING -> if (candidate.uri != null || pendingLocalOnly) "正在读取文件" else "正在获取音源"
        PlaybackLoadStage.BUFFERING -> "正在缓冲音频"
        null -> "正在准备"
    }
    if (changingQuality) return if (!withTitle || loadStage == null) "正在切换音质…" else "正在切换音质 · $stage"
    return if (withTitle && candidate.title.isNotBlank()) "$stage · ${candidate.title}" else "$stage…"
}

/** A pending choice may already have its own resource information, but the decoder
 * still describes the confirmed source. Do not present one recording's format on another.
 */
internal fun PlaybackState.qualityStatus(target: Track): String = when {
    changingQuality -> loadingNotice(withTitle = true) ?: "正在切换音质…"
    target == pending -> loadingNotice().orEmpty().removeSuffix("…") + "，实际音质待确认"
    target.id != current?.id -> "正在准备，实际音质待确认"
    localMatch -> "本机文件 · " + actualFormat.ifEmpty { "实际音质待确认" }
    else -> "实际音质 · " + actualFormat.ifEmpty { "待确认" }
}

/** The storage owner survives reauthentication. In-flight playback belongs to one login instance. */
internal class PlaybackScope(val owner: String, private val login: Any?) {
    fun matches(owner: String, login: Any?) = this.owner == owner && this.login === login
}

/** Confirmed decoder data takes priority over grant metadata. Neither is the requested quality. */
internal fun actualQuality(mime: String?, bitrate: Int, sampleRate: Int, grant: String): String {
    val format = when (mime) {
        "audio/mpeg" -> "MP3"
        "audio/mp4a-latm" -> "AAC"
        "audio/raw" -> "PCM"
        else -> mime?.takeIf { it.startsWith("audio/") }?.removePrefix("audio/")?.uppercase()
    } ?: grant.takeIf { it in setOf("mp3", "flac", "wav", "ape", "alac", "aac", "m4a", "ogg", "opus", "wma") }
        ?.uppercase().orEmpty()
    val grantRate = grant.toIntOrNull()?.takeIf { it in 1..9999 }
    val detail = when {
        bitrate >= 1000 -> "${(bitrate + 500L) / 1000} kbps"
        grantRate != null -> "$grantRate kbps"
        sampleRate > 0 -> "$sampleRate Hz"
        else -> ""
    }
    return listOf(format, detail).filter { it.isNotEmpty() }.joinToString("  ")
}

internal enum class Network { OFFLINE, METERED, UNMETERED }

/** A usable default route needs both its own capabilities and the app's access status.
 * Never carry a previous route's permission through a handover or a late callback.
 */
internal class PreloadRoute<T : Any>(private val reportsBlocked: Boolean) {
    private data class Link<T : Any>(
        val network: Network = Network.OFFLINE, val congested: Boolean = false, val route: T? = null
    ) {
        val usable get() = if (congested) Network.OFFLINE else network
        // A stalled stream and the grant that was reset during its repair can have
        // failed on different networks. Revalidating either one cannot start a third call.
        fun allowsPlayback(repairing: Boolean, excluding: Any?, resetRoute: Any?) =
            (if (repairing) usable else network) != Network.OFFLINE && route != excluding && route != resetRoute
    }

    private var current: T? = null
    private var blocked = reportsBlocked
    private var link = Link<T>()
    private val live = MutableStateFlow(link)
    val usable get() = live.value.usable
    // Include identity in each emission. Two successive Wi-Fi networks can have
    // identical capabilities, while revalidation alone can keep the same Network.
    val validatedRoute get() = live.value.takeIf { it.usable != Network.OFFLINE }?.route

    /** Congestion restricts extra reads, but an ordinary first grant can still use this link. */
    fun allowsPlayback(repairing: Boolean, excluding: Any? = null, resetRoute: Any? = null) =
        live.value.allowsPlayback(repairing, excluding, resetRoute)

    /** Playback waits on the actual default route, independently of preload debounce. */
    suspend fun awaitUsable(repairing: Boolean, excluding: Any? = null, resetRoute: Any? = null) {
        live.first { it.allowsPlayback(repairing, excluding, resetRoute) }
    }

    /** Once the network deadline has elapsed only a still-usable link can wait
     * for the OS to return temporary focus. A new outage ends that same wait.
     */
    suspend fun waitWhileInterrupted(
        repairing: Boolean, intent: PlaybackIntent, excluding: Any? = null, resetRoute: Any? = null
    ): Boolean =
        live.combine(intent.focusInterruption) { link, interrupted ->
            when {
                !link.allowsPlayback(repairing, excluding, resetRoute) -> false
                !interrupted -> true
                else -> null
            }
        }.first { it != null } == true

    fun available(route: T) {
        current = route
        blocked = reportsBlocked
        link = Link()
        live.value = link
    }

    fun access(route: T, denied: Boolean) {
        if (current != route) return
        blocked = denied
        live.value = if (blocked) Link() else link
    }

    fun capabilities(route: T, online: Boolean, unmetered: Boolean, suspended: Boolean, congested: Boolean) {
        if (current != route) return
        link = Link(when {
            !online || suspended -> Network.OFFLINE
            unmetered -> Network.UNMETERED
            else -> Network.METERED
        }, congested, route)
        live.value = if (blocked) Link() else link
    }

    fun lost(route: T) {
        if (current != route) return
        current = null
        link = Link()
        live.value = link
    }
}

/** Trust the system's low-battery hysteresis where supplied, including during charging.
 * Older devices report raw units rather than necessarily a percentage.
 */
internal fun batteryLow(reported: Boolean?, level: Int, scale: Int): Boolean =
    reported ?: (scale > 0 && level >= 0 && level * 100L <= scale * 15L)

internal data class PreloadConditions(val network: Network = Network.OFFLINE, val lowPower: Boolean = false) {
    /** A local-only listen can prepare another file, but cannot spend network bandwidth
     * on it. Keep the actual battery state and leave the successor's own choice untouched.
     */
    fun forPreview(queue: PlayQueue) =
        if (queue.localOnly && network != Network.OFFLINE) copy(network = Network.OFFLINE) else this
}

/** Third-party document providers can fetch from a remote drive even for a content URI. */
internal fun Track.preloadsLocally(): Boolean {
    val value = uri?.takeIf { it.startsWith("content://") } ?: return false
    return when (value.substringAfter("content://").substringBefore('/')) {
        "media", "com.android.providers.media.documents", "com.android.externalstorage.documents" -> true
        else -> false
    }
}

internal data class PreloadPolicy(
    val enabled: Boolean = true,
    val unmeteredOnly: Boolean = true,
    val saveBattery: Boolean = true
) {
    fun allowsLocal(conditions: PreloadConditions) = enabled && (!saveBattery || !conditions.lowPower)

    fun permitsRoute(network: Network) = when (network) {
        Network.OFFLINE -> false
        Network.METERED -> !unmeteredOnly
        Network.UNMETERED -> true
    }

    fun allowsNetwork(conditions: PreloadConditions) = allowsLocal(conditions) && permitsRoute(conditions.network)

    /** Budget speculative audio and shuffle tags. Direct play or automatic continuation stays user-directed. */
    fun allows(track: Track, conditions: PreloadConditions) =
        if (track.preloadsLocally()) allowsLocal(conditions) else allowsNetwork(conditions)
}

/** Reserve only once per queue turn. Only a policy veto may reopen a turn on a system
 * event. A failed decoder or grant stays retired even when unrelated settings change.
 */
internal class PreloadTurn {
    private var considered = false
    private var waiting: Track? = null
    private var waitingForMatch = false
    private var awaitRouteLoss = false

    fun select(
        queue: PlayQueue, votes: ShuffleVotes, policy: PreloadPolicy, conditions: PreloadConditions,
        mayMatch: (Track) -> Boolean = { false }
    ): Choice? {
        if (considered) return null
        considered = true
        val next = votes.reserve(queue)?.takeIf { it.index != queue.index } ?: return null
        if (policy.allows(next.track, conditions)) return next
        val match = mayMatch(next.track)
        if (match && policy.allowsLocal(conditions)) return next
        defer(next.track, match = match)
        return null
    }

    /** Buffering can precede the platform's loss callback. A stalled stream alone is
     * not evidence of a recovered network, even after unrelated preference updates.
     */
    fun defer(track: Track, buffering: Boolean = false, match: Boolean = false) {
        considered = true
        waiting = track
        waitingForMatch = match
        awaitRouteLoss = buffering
    }

    fun reconsider(policy: PreloadPolicy, conditions: PreloadConditions) {
        val track = waiting ?: return
        if (awaitRouteLoss && policy.permitsRoute(conditions.network)) return
        awaitRouteLoss = false
        if (policy.allows(track, conditions) || waitingForMatch && policy.allowsLocal(conditions)) reset()
    }

    fun reset() {
        considered = false
        waiting = null
        waitingForMatch = false
        awaitRouteLoss = false
    }
}

/** Latest intent, an advancing clock and a ready candidate are all required for an early handoff. */
internal fun canCrossfade(
    duration: Long, position: Long, previous: Long?, wantsPlay: Boolean,
    interrupted: Boolean, ready: Boolean, smooth: Boolean
) = smooth && ready && wantsPlay && !interrupted && duration > 1_200L &&
    duration - position in 1L..600L && previous != null && position - previous in 1L..500L

internal enum class AlignmentDecision { CONFIRM, SEEK, REJECT }

/** The optional previous-button shortcut depends on the confirmed decoder clock, never an
 * estimated duration from the catalogue or a position in the next track's pending request.
 */
internal fun restartsOnPrevious(
    enabled: Boolean, confirmed: Boolean, busy: Boolean, durationMs: Long, positionMs: Long
) = enabled && confirmed && !busy && durationMs > 0L && positionMs in 0L..durationMs &&
    durationMs - positionMs <= 10_000L

/** A stale saved position beyond the new duration can restart. A live quality change must never rewind. */
internal fun resumeTarget(saved: Long, active: Long?, duration: Long): Long = when {
    active != null -> active.coerceAtLeast(0)
    duration > 0 && saved >= duration -> 0L
    else -> saved.coerceAtLeast(0)
}

/** Keep the previous deck until the replacement has buffered at the latest position, even after a seek. */
internal fun alignmentDecision(
    desiredMs: Long, candidateMs: Long, durationMs: Long, playing: Boolean, attempts: Int
): AlignmentDecision = when {
    durationMs > 0 && desiredMs >= durationMs -> AlignmentDecision.REJECT
    abs(candidateMs - desiredMs) <= if (playing) 100L else 1L -> AlignmentDecision.CONFIRM
    attempts >= 4 -> AlignmentDecision.REJECT
    else -> AlignmentDecision.SEEK
}

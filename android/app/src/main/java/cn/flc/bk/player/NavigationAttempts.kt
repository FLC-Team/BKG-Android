package cn.flc.bk.player

import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import cn.flc.bk.isCloud
import cn.flc.bk.recordingId

/** Only explicit per-recording results may advance navigation. A transport, account
 * or generic permission failure must not spend the rest of the queue's attempts.
 */
internal sealed class TrackRestriction(message: String) : IllegalStateException(message)
internal class PreviewOnlySource : TrackRestriction("只提供试听，暂无完整播放授权")
internal class RestrictedTrackSource : TrackRestriction("该歌曲需要会员权限或受版权限制")

/** Use only the decoder's structured response. Never inspect the address, body or error text. */
@androidx.annotation.OptIn(UnstableApi::class)
private fun PlaybackException.mediaResponse() = generateSequence(cause) { it.cause }.take(8)
    .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()

/** A response overrides a generic connection failure. In particular a wrapped challenge
 * or Retry-After must not be mistaken for an interrupted socket and replayed.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun streamInterrupted(failure: PlaybackException): Boolean {
    val http = failure.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
    if (!http && !streamInterrupted(failure.errorCode)) return false
    val response = failure.mediaResponse() ?: return !http
    return http && temporaryMediaFailure(response.responseCode, response.headerFields.keys)
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun trackPlaybackFailure(track: Track, failure: PlaybackException): Boolean {
    if (failure.errorCode != PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) {
        return trackPlaybackFailure(track, failure.errorCode)
    }
    if (track.uri != null || !track.supportsQuality && !track.isCloud) return false
    val response = failure.mediaResponse() ?: return false
    return missingMedia(response.responseCode, response.headerFields.keys)
}

/** A server-imposed wait or challenge vetoes both skipping and automatic recovery. */
private fun Set<String?>.restrictsPlayback() = any {
    it.equals("Retry-After", true) || it.equals("ssa-code", true) ||
        it.equals("WWW-Authenticate", true) || it.equals("Proxy-Authenticate", true)
}

internal fun missingMedia(status: Int, headers: Set<String?>): Boolean =
    (status == 404 || status == 410) && !headers.restrictsPlayback()

internal fun temporaryMediaFailure(status: Int, headers: Set<String?>): Boolean =
    (status == 408 || status == 502 || status == 503 || status == 504) && !headers.restrictsPlayback()

/** Only positive evidence that this recording cannot play permits another selection. Generic
 * HTTP or IO errors, missing permission, exhausted decoders and lost sessions stop here.
 */
internal fun trackPlaybackFailure(track: Track, errorCode: Int): Boolean = when (errorCode) {
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES -> true
    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> when (track.uri?.substringAfter("content://", "")?.substringBefore('/')) {
        "media", "com.android.providers.media.documents", "com.android.externalstorage.documents" -> true
        else -> false
    }
    else -> false
}

/** The same hash can be available in the cloud but unavailable in the catalogue. A local grant may
 * change after re-selection, so use its stable row ID. No temporary address is retained here.
 */
internal val Track.navigationKey: String
    get() {
        if (uri != null) return "local:$id"
        val digest = hash?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return "id:$recordingId"
        return if (isCloud) "cloud:${id.substringAfter(':').substringBefore(':')}:$digest"
        else "catalogue:$digest"
    }

/** Only transport commands own this short-lived budget. A rejected proposal does not call confirm,
 * advance the cursor or teach the shuffle model. A fresh command never inherits these failures.
 */
internal class NavigationAttempts(private val predecessor: String? = null) {
    private val rejected = mutableSetOf<String>()
    private var recovered = false
    val canRecover get() = !recovered

    /** One network repair per command, even when a bad recording then sends us
     * to another row. The newly confirmed row starts its own playback turn.
     */
    fun claimRecovery(): Boolean {
        if (recovered) return false
        recovered = true
        return true
    }

    fun next(
        failed: Choice,
        votes: ShuffleVotes,
        trackFailure: Boolean,
        wantsPlay: Boolean,
        interrupted: Boolean,
        automatic: Boolean
    ): Choice? {
        if (!trackFailure || !wantsPlay || interrupted || failed.direct || failed.direction == 0) return null
        if (automatic && failed.base.mode == PlayMode.SINGLE) return null
        if (!rejected.add(failed.track.navigationKey) || rejected.size >= 5) return null
        // Before READY the cursor can still point to the song that ended. Let navigate
        // honor an explicit priority replay of it, while predecessor still prevents
        // ordinary wraparound. A rejected recording remains excluded in every mode.
        val current = failed.base.current?.navigationKey?.takeUnless {
            automatic && failed.direction == 1 && it == predecessor
        }
        return failed.base.navigate(
            failed.direction, auto = automatic, pending = failed, votes = votes,
            excluded = rejected + listOfNotNull(current), predecessor = predecessor
        )
    }
}

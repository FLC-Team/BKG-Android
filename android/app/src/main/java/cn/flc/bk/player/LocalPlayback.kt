package cn.flc.bk.player

import cn.flc.bk.fingerprintUri
import cn.flc.bk.localMatchHash
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val LOCAL_MATCH_PROBLEM = "本机匹配文件不可用，请检查文件权限或重新建立匹配"

/** A rejected decoder identifies the indexed bytes, never a path or playlist occurrence.
 * Keep rejections across service recreation, but retire them on login or index replacement.
 */
internal class LocalMatches {
    private val rejected = mutableSetOf<String>()

    fun canTry(track: Track, onlineOnly: Boolean = false): Boolean =
        !onlineOnly && track.localMatchHash()?.let { it !in rejected } == true

    fun reject(track: Track): Boolean = track.localMatchHash()?.let(rejected::add) == true

    fun reset() = rejected.clear()
}

/** Only explicit local files can reuse the decoder. Catalogue and cloud grants have
 * no guaranteed lifetime, and matched files must be checked again. Reopen the same
 * occurrence without consuming an insertion or advancing the shuffle cursor.
 */
internal fun PlayQueue.replayRequest(
    automatic: Boolean = false, at: Long = 0L, signal: Double? = null
): PlaybackService.Request? {
    val track = current ?: return null
    if (track.uri != null) return null
    val choice = Choice(this, index, historyIndex = cursor.takeIf { mode == PlayMode.SHUFFLE })
    return PlaybackService.Request(choice, automatic, signal = signal, replayAt = at)
}

/** An index hint authorizes only an attempt to verify a file. Return to the service looper
 * after verification to check the latest intent and network budget before resolving online.
 * Nothing from the matched row except its checked content URI leaves this function.
 * A local-only selection always verifies again, even after a previous decoder rejection.
 * It must return before consulting a network budget or contacting a grant resolver.
 */
internal suspend fun catalogueSource(
    track: Track, quality: String, checkLocal: Boolean,
    lookup: suspend (Track) -> Track?,
    allowNetwork: suspend () -> Boolean,
    resolve: suspend (Track, String) -> PlaybackSource,
    localOnly: Boolean = false
): PlaybackSource? {
    val uri = if ((checkLocal || localOnly) && track.localMatchHash() != null) lookup(track)?.fingerprintUri() else null
    currentCoroutineContext().ensureActive()
    if (uri != null) return PlaybackSource(uri, localMatch = true)
    if (localOnly || !allowNetwork()) return null
    return resolve(track, quality)
}

package cn.flc.bk.player

import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException

/** The automatic transition callback reports the old item's duration even on a
 * renderer failure. Keep a real, recent sample. Only normal-speed playback with
 * more than one extra UI tick left after elapsed time can prove the exit was early.
 */
internal class PredecessorClock(private val durationMs: Long) {
    private var at = -1L
    private var observed = -1L

    fun invalidate() { observed = -1L }

    fun sample(position: Long, now: Long, speed: Float) {
        at = position
        observed = if (speed == 1f && position in 0L until durationMs) now else -1L
    }

    fun retained(errorTime: Long, speed: Float): Long? {
        val elapsed = errorTime - observed
        return at.takeIf { observed >= 0L && speed == 1f && elapsed in 0L..1_000L &&
            durationMs - at > elapsed + 100L }
    }
}

/** A two-item Media3 timeline carries one speculative successor. IDs are opaque, unique per
 * resolution, so a late transition cannot commit another occurrence of the same recording.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class TimelineJoin private constructor(
    private val before: String, private val after: String, val durationMs: Long,
    private val metadata: MediaMetadata
) {
    private val clock = PredecessorClock(durationMs)
    private var forced: PlaybackException? = null
    private var trimming = false

    companion object {
        /** Append only to a still playing single-source deck. Nothing here advances the app queue. */
        fun append(player: Player, item: MediaItem): TimelineJoin? {
            if (!player.isPlaying || player.mediaItemCount != 1 || player.currentMediaItemIndex != 0 ||
                player.duration <= player.currentPosition) return null
            val playing = player.currentMediaItem ?: return null
            val id = playing.mediaId
            if (id == item.mediaId) return null
            val result = TimelineJoin(id, item.mediaId, player.duration, item.mediaMetadata)
            result.observe(player, player.currentPosition)
            // A controller can observe the new item while it is still buffering. Carry forward
            // the already public metadata until the service accepts the new source.
            player.addMediaItem(item.buildUpon().setMediaMetadata(playing.mediaMetadata).build())
            return result
        }
    }

    /** Skip only the analysed suffix. Keep the existing second period and wait for
     * its real position discontinuity before committing the queue and metadata.
     */
    fun skipTail(player: Player): Boolean {
        if (!linked(player) || current(player) || !player.isPlaying || trimming) return false
        trimming = true
        player.seekTo(1, 0L)
        return true
    }

    fun crossed(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int): Boolean =
        (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION ||
            trimming && reason == Player.DISCONTINUITY_REASON_SEEK) &&
            old.mediaItem?.mediaId == before && new.mediaItem?.mediaId == after

    fun current(player: Player) = player.currentMediaItem?.mediaId == after

    fun observe(player: Player, position: Long) {
        if (player.isPlaying && player.currentMediaItem?.mediaId == before && player.duration == durationMs) {
            clock.sample(position, SystemClock.elapsedRealtime(), player.playbackParameters.speed)
        } else clock.invalidate()
    }

    fun invalidateClock() = clock.invalidate()

    /** Media3 1.5 advances to the renderer's reading period before reporting a
     * renderer error. Do not classify that synthetic AUTO_TRANSITION as ENDED.
     * Wait for onPlayerError itself before changing the player's timeline.
     */
    fun forcedByRenderer(player: Player, new: Player.PositionInfo): Boolean {
        val error = player.playerError as? ExoPlaybackException ?: return false
        if (error.type != ExoPlaybackException.TYPE_RENDERER || new.positionMs != 0L ||
            new.mediaItem?.mediaId != after || new.periodUid == null ||
            new.periodUid != error.mediaPeriodId?.periodUid || !linked(player) ||
            !current(player) || player.playbackState != Player.STATE_IDLE ||
            clock.retained(error.timestampMs, player.playbackParameters.speed) == null) return false
        forced = error
        return true
    }

    /** Consume the one matching failure before seeking, so no synchronous callback
     * can reclaim it. A real transition, user seek or changed timeline is final.
     */
    fun returnFromForcedAdvance(player: Player, error: PlaybackException) {
        if (forced !== error) return
        forced = null
        if (player.playerError !== error || player.playbackState != Player.STATE_IDLE ||
            !linked(player) || !current(player) || player.currentPosition != 0L) return
        val at = clock.retained(error.timestampMs, player.playbackParameters.speed) ?: return
        clock.invalidate()
        player.seekTo(0, at)
    }

    /** A rejected future period can precede the visible timeline transition. Do not classify an
     * unrelated failure of the audible track as evidence that its successor is broken.
     */
    fun failedNext(player: Player, error: Throwable): Boolean {
        if (current(player)) return true
        val uid = (error as? ExoPlaybackException)?.mediaPeriodId?.periodUid ?: return false
        val timeline = player.currentTimeline
        val period = timeline.getIndexOfPeriod(uid)
        if (period < 0) return false
        val window = timeline.getPeriod(period, Timeline.Period()).windowIndex
        return window in 0 until player.mediaItemCount && player.getMediaItemAt(window).mediaId == after
    }

    private fun linked(player: Player) = player.mediaItemCount == 2 &&
        player.getMediaItemAt(0).mediaId == before && player.getMediaItemAt(1).mediaId == after

    /** Only the unplayed part of A can still be repaired. Once the sink crosses into B,
     * the handoff owns the new clock, even if the app has not published B yet.
     */
    fun onPredecessor(player: Player) = linked(player) && player.currentMediaItem?.mediaId == before &&
        player.currentPosition in 0L until durationMs

    /** A renderer can already be reading B while the playing period is still A.
     * Recover only when Media3 identifies the failed period as B and the same
     * two-item timeline still contains unplayed samples of the original item.
     */
    fun unfinishedPredecessor(player: Player, error: PlaybackException): Boolean =
        player.playerError === error && player.playbackState == Player.STATE_IDLE &&
            onPredecessor(player) && failedNext(player, error)

    /** Called after detaching the failed future period. Re-prepare the existing
     * item at its retained clock. Never issue Play or re-open a cancelled successor.
     */
    fun preparePredecessor(player: Player, intent: PlaybackIntent) {
        if (player.mediaItemCount != 1 || player.currentMediaItem?.mediaId != before ||
            player.playbackState != Player.STATE_IDLE) return
        if (!intent.allowsResume) player.pause()
        player.prepare()
    }

    /** Remove only the non-playing side. An obsolete handle can never remove a newer preload. */
    fun trim(player: Player) {
        if (!linked(player)) return
        if (current(player)) {
            val item = player.getMediaItemAt(1)
            player.removeMediaItem(0)
            player.replaceMediaItem(0, item.buildUpon().setMediaMetadata(metadata).build())
        } else player.removeMediaItem(1)
    }
}

/** The old deck must still have audible samples to overlap. An ended source must not fade
 * the first 600 ms of a new song in from silence. Same-recording repeats never crossfade.
 */
internal fun transitionDuration(
    smooth: Boolean, automatic: Boolean, resume: Boolean, gapless: Boolean,
    oldPlaying: Boolean, ended: Boolean, sameRecording: Boolean
): Long = when {
    !smooth || resume && oldPlaying || sameRecording && oldPlaying -> 0L
    !automatic -> 150L
    gapless || ended || !oldPlaying -> 0L
    else -> 600L
}

package cn.flc.bk.lyrics

import cn.flc.bk.isCloud
import cn.flc.bk.player.Track
import cn.flc.bk.recordingId
import cn.flc.bk.unavailable

/** One visit, even when the same menu item opens twice. Only the player entry follows
 * playback. Playlist occurrences deliberately address the same private recording book.
 */
internal class LyricTarget private constructor(val track: Track, val followsPlayback: Boolean) {
    fun valid(owner: String, current: Track?): Boolean {
        if (owner.isBlank() || track.unavailable || track.recordingId.isBlank()) return false
        if (track.isCloud && (owner == "guest" || !track.id.startsWith("cloud:$owner:"))) return false
        return !followsPlayback || matches(current)
    }

    fun matches(current: Track?) = track.recordingId == current?.recordingId

    /** A retained picker must still belong to the same login and opening, even if
     * the replacement dialog is editing exactly the same recording.
     */
    fun active(owner: String, current: Track?, visit: LyricTarget?, sameLogin: Boolean) =
        sameLogin && visit === this && valid(owner, current)

    companion object {
        fun playing(track: Track) = LyricTarget(track, true)
        fun fixed(track: Track) = LyricTarget(track, false)
    }
}

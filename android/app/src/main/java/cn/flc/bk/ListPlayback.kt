package cn.flc.bk

import cn.flc.bk.player.Track

/** Only playlist, daily and chart screens build a full collection for a row click.
 * Search results, albums, local files and the adjacent library pane retain their own actions.
 */
internal fun usesCollectionPlayback(kind: Kind?, hearts: Boolean): Boolean = hearts || when (kind) {
    Kind.PLAYLIST, Kind.USER, Kind.RANK, Kind.DAILY, Kind.ARCHIVE -> true
    else -> false
}

internal sealed interface ListStart {
    data class Collection(val queue: List<Track>, val index: Int) : ListStart
    data class Single(val track: Track, val partial: Boolean) : ListStart
}

/** Resolve the selected occurrence in the original playable order, independent of display
 * sorting and filtering. A stale click must not silently select a different copy.
 */
internal fun listStart(
    original: List<Track>, clicked: Track, enqueueFullPlaylist: Boolean, partial: Boolean
): ListStart? {
    if (clicked.unavailable) return null
    val queue = if (enqueueFullPlaylist && !partial) original.playableRows() else original
    val index = queue.indexOfFirst { it.id == clicked.id }
    if (index < 0 || queue[index] != clicked || queue.indexOfLast { it.id == clicked.id } != index) return null
    return if (enqueueFullPlaylist && !partial) ListStart.Collection(queue, index)
    else ListStart.Single(clicked, partial && enqueueFullPlaylist)
}

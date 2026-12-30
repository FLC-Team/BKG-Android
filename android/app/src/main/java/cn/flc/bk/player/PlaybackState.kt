package cn.flc.bk.player

import androidx.room.ColumnInfo
import cn.flc.bk.SongArtist

/** Stable identity and display metadata. Only a user-granted content URI belongs in uri. */
data class Track(
    val id: String,
    val title: String,
    val artist: String = "",
    val album: String = "",
    val artwork: String = "",
    val durationMs: Long = 0,
    val uri: String? = null,
    val hash: String? = null,
    val albumId: String = "",
    val audioId: String = "",
    val privilege: Int = 0,
    val fileId: String = "",
    val cloudAudioId: String = "",
    val cloudName: String = "",
    val artists: List<SongArtist> = emptyList(),
    val vip: Boolean = false,
    @ColumnInfo(defaultValue = "''") val officialPage: String = ""
)

enum class PlayMode(val label: String) {
    LOOP("列表循环"), SINGLE("单曲循环"), SHUFFLE("随机播放")
}

enum class TrackChange { SELECT, PREVIOUS, NEXT, SHUFFLE, AUTO }

/** current, positionMs and durationMs always describe the same confirmed source. */
data class PlaybackState(
    val queue: List<Track> = emptyList(),
    val currentIndex: Int = -1,
    val pending: Track? = null,
    val playing: Boolean = false,
    val playWhenReady: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val mode: PlayMode = PlayMode.LOOP,
    val error: String? = null,
    val upcoming: List<Track> = emptyList(),
    val failed: Track? = null,
    val change: TrackChange = TrackChange.SELECT,
    val previewChange: TrackChange = change,
    val actualFormat: String = "",
    val changingQuality: Boolean = false,
    val lowPower: Boolean = false,
    val sessionActive: Boolean = false,
    val interrupted: Boolean = false,
    /** A verified file backs this catalogue row only for the lifetime of the confirmed decoder. */
    val localMatch: Boolean = false,
    /** In-memory acknowledgement of an explicit seek. Sampling a new position does not imply a seek. */
    val seekRevision: Long = 0L,
    /** Process-local identity of the confirmed listen. Repeated songs can have identical IDs and indices. */
    val playbackTurn: Long = 0L,
    /** In memory only, published with pending and cleared when that candidate retires. */
    val loadStage: PlaybackLoadStage? = null,
    /** A remove and reinsert can have identical rows even before the next UI frame. */
    val queueRevision: Long = 0L,
    /** The confirmed occurrence must be verified locally again, including after a cold restore. */
    val localOnly: Boolean = false,
    /** A strict proposal does not change the confirmed occurrence until handoff. */
    val pendingLocalOnly: Boolean = false,
    /** The confirmed decoder has already played and is waiting for more audio. */
    val rebuffering: Boolean = false,
    /** The session accepts controls, but its confirmed stream needs a new grant. */
    val waitingForStreamRetry: Boolean = false,
    /** Display hints only. Never draw a new shuffle turn just to render a gesture. */
    val nextRow: Int? = null,
    val previousRow: Int? = null,
    /** Preserve the exact occurrence when duplicate rows share one Track instance. */
    val priorityRows: List<Int> = emptyList()
) {
    internal val selectionFailed get() = failed != null && sessionActive && !waitingForStreamRetry
    val current: Track? get() = queue.getOrNull(currentIndex)
    internal val firstFailure: Track?
        get() = failed?.takeIf { queue.isEmpty() && currentIndex == -1 && pending == null && !sessionActive }
}

/** Keep a gesture bound to the visible occurrence without retaining a queue or account object. */
internal data class SeekTarget(val turn: Long, val index: Int) {
    fun matches(currentTurn: Long, currentIndex: Int) =
        turn != 0L && index >= 0 && turn == currentTurn && index == currentIndex
}

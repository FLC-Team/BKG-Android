package cn.flc.bk

import cn.flc.bk.player.QueueMembership
import cn.flc.bk.player.Track

/** Build once per local read, including the distinction between known-empty and unavailable.
 * A playlist file ID identifies an occurrence. A local favorite belongs to the recording.
 */
internal class QueueCollection(
    val likes: LibraryRead<List<Track>>,
    val account: AccountMusic?,
    val offline: Boolean
) {
    private val recordings by lazy(LazyThreadSafetyMode.NONE) {
        likes.value.orEmpty().mapTo(HashSet()) { it.recordingId }
    }

    private val writable = account?.takeIf { !offline && it.editable }
    private val verified by lazy(LazyThreadSafetyMode.NONE) {
        writable?.takeIf { it.verified && it.favorite?.editable == true }
    }

    /** Compute cloud actions separately. Private files and cloud-drive tracks can still be
     * liked locally. A saved account snapshot alone never grants permission to change a list.
     */
    fun membership(song: Track): QueueMembership {
        if (song.unavailable || song.id.isBlank()) return QueueMembership()
        val catalogue = account != null && song.libraryHash != null && song.catalogueRequest() != null
        return QueueMembership(
            local = if (likes.available) song.recordingId in recordings else null,
            localUnavailable = likes.issue?.retrying == false,
            cloud = if (catalogue) verified?.contains(song) else null,
            favoriteId = if (catalogue) verified?.heartId else null,
            reviewCloud = catalogue && verified == null,
            allowAdd = catalogue && writable != null
        )
    }
}

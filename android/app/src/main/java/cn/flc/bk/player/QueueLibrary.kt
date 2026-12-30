package cn.flc.bk.player

import cn.flc.bk.libraryHash
import cn.flc.bk.recordingId
import cn.flc.bk.unavailable

/** Commands are explicit so an old "add" cannot turn into a removal after another window writes. */
internal enum class QueueLibraryAction(val label: String) {
    LikeCloud("加入我喜欢"), UnlikeCloud("从我喜欢移除"), ReviewCloud("核对云端收藏"),
    AddToPlaylist("添加到歌单"),
    LikeLocal("加入本机喜欢"), UnlikeLocal("取消本机喜欢"), ReloadLocal("重新读取本机喜欢")
}

/** Null means there is no reliable membership result. Permission to add to another
 * editable playlist does not depend on identifying the account's favorite playlist.
 */
internal data class QueueMembership(
    val local: Boolean? = null,
    val cloud: Boolean? = null,
    val allowAdd: Boolean = false,
    val reviewCloud: Boolean = false,
    val localUnavailable: Boolean = false,
    // Retire the menu even if an account rebind leaves the same heart state.
    val favoriteId: String? = null
) {
    fun allows(action: QueueLibraryAction): Boolean = when (action) {
        QueueLibraryAction.LikeLocal -> local == false
        QueueLibraryAction.UnlikeLocal -> local == true
        QueueLibraryAction.ReloadLocal -> local == null && localUnavailable
        QueueLibraryAction.LikeCloud -> cloud == false
        QueueLibraryAction.UnlikeCloud -> cloud == true
        QueueLibraryAction.ReviewCloud -> cloud == null && reviewCloud
        QueueLibraryAction.AddToPlaylist -> allowAdd
    }
}

/** A visible row always passes its exact track to the library. The recording identity is
 * shared by duplicate rows, but an occurrence may carry its own playlist file ID.
 */
internal class QueueLibrary(
    private val current: () -> Boolean,
    private val membership: (Track) -> QueueMembership,
    private val submit: (QueueRow, QueueLibraryAction) -> Boolean
) {
    fun state(song: Track): QueueMembership {
        if (song.unavailable || song.recordingId.isBlank()) return QueueMembership()
        val result = membership(song)
        return if ((result.cloud != null || result.reviewCloud || result.allowAdd) && song.libraryHash == null)
            result.copy(cloud = null, reviewCloud = false, allowAdd = false, favoriteId = null)
        else result
    }

    /** Validate both the panel and the displayed action before consulting the live service. */
    fun act(row: QueueRow, shown: QueueMembership, action: QueueLibraryAction): Boolean =
        current() && shown.allows(action) && shown == state(row.song) && submit(row, action)
}

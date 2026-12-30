package cn.flc.bk.lyrics

/** Only a manual browse expires. In particular, the list's own centering animation is not input. */
internal enum class LyricFollow { FOLLOW, HOLD, COUNTDOWN }

/** A confirmed seek supersedes keyboard browsing and inertia. Do not move a row under a
 * finger or dismiss an editor. Consume the newest revision once those interactions finish.
 */
internal fun shouldFollowSeek(
    revision: Long, aligned: Long, visible: Boolean, previewing: Boolean, touching: Boolean, editing: Boolean
) = revision != aligned && visible && !previewing && !touching && !editing

internal fun lyricFollow(
    browsing: Boolean, dragging: Boolean, focused: Boolean, editing: Boolean, scrolling: Boolean,
    previewing: Boolean = false, pressing: Boolean = false
): LyricFollow = when {
    previewing -> LyricFollow.FOLLOW
    dragging || focused || editing -> LyricFollow.HOLD
    !browsing -> LyricFollow.FOLLOW
    scrolling || pressing -> LyricFollow.HOLD
    else -> LyricFollow.COUNTDOWN
}

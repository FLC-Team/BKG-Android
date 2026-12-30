package cn.flc.bk.lyrics

import cn.flc.bk.player.Track
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test

class LyricDraftsTest {
    private val track = Track("kg:sample:2:3:entry:4", "示例", fileId = "4")
    private val other = Track("kg:other:1:3", "另一示例")
    private fun draft() = LyricDraft("[00:01]样本", "修订").apply { text = "[00:02]样本" }

    @Test fun interruptedEditsResumeOnceForTheSameRecordingAcrossPlaylistEntries() {
        val login = Any()
        val drafts = LyricDrafts(login, Job())
        val value = draft()
        assertTrue(drafts.keep(login, track, value))
        assertNull(drafts.resume(login, other))
        val duplicate = track.copy(id = "kg:sample:2:3:entry:8", fileId = "8")
        assertSame(value, drafts.resume(login, duplicate))
        assertNull(drafts.resume(login, track))
    }

    @Test fun anotherLoginForTheSameOwnerAndCancelledBrowserCannotReuseText() {
        data class Login(val id: String)
        val first = Login("person")
        val replacement = Login("person")
        val lifetime = Job()
        val drafts = LyricDrafts(first, lifetime)
        assertTrue(drafts.keep(first, track, draft()))
        assertNull(drafts.resume(replacement, track))
        assertFalse(drafts.keep(replacement, other, draft()))
        lifetime.cancel()
        assertNull(drafts.resume(first, track))
        assertFalse(drafts.keep(first, track, draft()))
    }

    @Test fun separateRecordingsRetainTextAndNameChangesButIgnoreCleanEditors() {
        val login = Any()
        val drafts = LyricDrafts(login, Job())
        val fresh = LyricDraft("", "新建")
        assertFalse(drafts.keep(login, track, fresh))
        fresh.label = "更名"
        val changed = draft()
        assertTrue(drafts.keep(login, track, fresh))
        assertTrue(drafts.keep(login, other, changed))
        assertSame(changed, drafts.resume(login, other))
        assertEquals("更名", drafts.resume(login, track)?.label)
        assertNull(drafts.resume(login, other))
    }
}

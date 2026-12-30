package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class LyricReturnTest {
    @Test fun aCancelledPreviewDoesNothingAndOneCommitConsumesTheBrowse() {
        val host = LyricReturn()
        assertNull(host.reserve())
        var count = 0
        host.register({ true }) { count++ }
        val cancelled = checkNotNull(host.reserve())
        assertTrue(host.browsing)
        assertEquals(0, count)
        val commit = checkNotNull(host.reserve())
        commit()
        commit()
        cancelled()
        assertEquals(1, count)
        assertFalse(host.browsing)
        assertNull(host.reserve())
    }

    @Test fun replacingThePaneCannotTransferAnEscapePressOrUnregisterItsReplacement() {
        val host = LyricReturn()
        val release = host.register({ true }) { fail("old recording") }
        val held = checkNotNull(host.reserve())
        var returned = false
        val remove = host.register({ true }) { returned = true }
        release()
        held()
        assertFalse(returned)
        assertTrue(host.browsing)
        val expired = checkNotNull(host.reserve())
        remove()
        expired()
        assertFalse(returned)
        assertNull(host.reserve())
    }

    @Test fun validityIsRecheckedAtCommitAndCannotDismissAnotherLayer() {
        val host = LyricReturn()
        var verified = true
        var returned = false
        host.register({ verified }) { returned = true }
        val late = checkNotNull(host.reserve())
        verified = false
        late()
        assertFalse(returned)
        assertTrue(host.browsing)
        verified = true
        host.reserve()?.invoke()
        assertTrue(returned)
    }
}

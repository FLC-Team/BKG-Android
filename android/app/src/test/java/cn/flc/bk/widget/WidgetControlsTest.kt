package cn.flc.bk.widget

import cn.flc.bk.player.Track
import org.junit.Assert.*
import org.junit.Test

class WidgetControlsTest {
    private val owner = Any()
    private val track = Track("local:example", "Example", uri = "content://test/one")

    @Test fun oldActionsCannotOperateOnAnotherLoginOrService() {
        val controls = WidgetControls()
        val id = checkNotNull(controls.bind(owner, track, true))
        assertFalse(controls.accepts(null, owner, track, true))
        assertFalse(controls.accepts(id, Any(), track, true))
        assertFalse(WidgetControls().accepts(id, owner, track, true))
        assertFalse(controls.accepts(id, owner, null, true))
        assertNull(controls.bind(null, track, false))
        assertNotEquals(id, controls.bind(owner, track, true))
        assertFalse(controls.accepts(id, owner, track, true))
    }

    @Test fun artworkRefreshPreservesActionsButChangesOfStateInvalidateThem() {
        val controls = WidgetControls()
        val id = checkNotNull(controls.bind(owner, track, false))
        assertEquals(id, controls.bind(owner, track.copy(), false))
        assertTrue(controls.accepts(id, owner, track, false))
        assertFalse(controls.accepts(id, owner, track, true))
        assertFalse(controls.accepts(id, owner, track.copy(id = "local:next"), false))
        assertFalse(controls.accepts(id, owner, track.copy(uri = "content://test/two"), false))
        assertNotEquals(id, controls.bind(owner, track, true))
        assertNull(controls.bind(owner, null, false))
    }
}

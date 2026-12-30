package cn.flc.bk

import org.junit.Assert.*
import org.junit.Test

class StartupNavigationTest {
    @Test fun localPagesAreIndependentOfLoginAndHomeKeepsTheNormalShelf() {
        for (signedIn in listOf(false, true)) {
            for ((page, shelf) in listOf(StartupPage.HOME to null, StartupPage.LOCAL to 0, StartupPage.LOCAL_LIKES to 1)) {
                val state = StartupNavigation()
                assertEquals(shelf, state.attach(page, signedIn))
                assertEquals(if (shelf == null) 0 else 2, state.tab)
            }
        }
    }

    @Test fun favoritesRequiresLoginAndCanCatchUpOnceAfterRecreation() {
        val state = StartupNavigation()
        assertNull(state.attach(StartupPage.FAVORITES, false))
        assertEquals(0, state.tab)
        state.record(0, false)
        val again = restored(state)
        assertNull(again.attach(StartupPage.FAVORITES, false))
        assertEquals(6, again.attach(StartupPage.FAVORITES, true))
        assertEquals(2, again.tab)
        again.select(0)
        assertNull(again.attach(StartupPage.FAVORITES, false))
        assertNull(again.attach(StartupPage.FAVORITES, true))
        assertEquals(0, again.tab)
    }

    @Test fun returningFromATabOrOverlayDoesNotRearmTheGuestFallback() {
        for (index in 0..4) {
            val state = StartupNavigation()
            state.attach(StartupPage.FAVORITES, false)
            if (index == 4) {
                state.record(0, true)
                state.record(0, false)
            } else {
                state.select(index)
                state.select(0)
            }
            val again = restored(state)
            assertNull(again.attach(StartupPage.FAVORITES, true))
            assertEquals(0, again.tab)
        }
    }

    @Test fun changingPreferenceDoesNotRedirectRotationsOrChangeTheManuallySelectedShelf() {
        val state = StartupNavigation()
        assertEquals(6, state.attach(StartupPage.FAVORITES, true))
        state.record(1, false)
        state.select(3)
        val again = restored(state)
        assertEquals(1, again.attach(StartupPage.LOCAL, true))
        assertEquals(3, again.tab)
        assertEquals(1, again.attach(StartupPage.HOME, false))
        assertEquals(3, again.tab)
    }

    @Test fun guestCannotRestoreAccountOnlyShelvesAndInvalidSnapshotsAreRejected() {
        for (index in 0..8) {
            val state = StartupNavigation()
            state.attach(StartupPage.LOCAL, true)
            state.record(index, false)
            val restored = restored(state)
            assertEquals(index.takeIf { it < 4 }, restored.attach(StartupPage.FAVORITES, false))
            assertEquals(if (index < 4) 2 else 0, restored.tab)
            state.select(1)
            assertEquals(index.takeIf { it < 4 }, state.attach(StartupPage.FAVORITES, false))
            assertEquals(1, state.tab)
        }
        for (bad in listOf(emptyList(), listOf(1, 0), listOf(4, 0, 0), listOf(0, 9, 0), listOf(0, 0, -1))) {
            assertNull(StartupNavigation.restore(bad))
        }
    }

    private fun restored(state: StartupNavigation) = checkNotNull(StartupNavigation.restore(state.snapshot()))
}

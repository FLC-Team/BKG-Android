package cn.flc.bk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue

/** One window remembers only page numbers. A new session always builds fresh lists and selection. */
internal class StartupNavigation {
    var tab by mutableIntStateOf(0)
        private set
    private var launched = false
    private var pendingFavorites = false
    private var shelf: Int? = null

    /** Resolve before mounting the browser so a local launch never briefly opens the home feed.
     * A guest may finish restoring a login while still on the original fallback home screen.
     */
    fun attach(preferred: StartupPage, signedIn: Boolean): Int? {
        if (!launched) {
            launched = true
            when (preferred) {
                StartupPage.HOME -> Unit
                StartupPage.FAVORITES -> pendingFavorites = true
                StartupPage.LOCAL -> shelf = 0
                StartupPage.LOCAL_LIKES -> shelf = 1
            }
            if (shelf != null) tab = 2
        }
        if (pendingFavorites && signedIn) {
            pendingFavorites = false
            tab = 2
            shelf = 6
        }
        // Do not replace a vanished account page with the guest's local files.
        if (!signedIn && (shelf ?: 0) > 3) {
            if (tab == 2) tab = 0
            shelf = null
        }
        return shelf
    }

    fun select(index: Int) {
        pendingFavorites = false
        tab = index
    }

    /** Opening a sheet and going back also counts as leaving the startup screen. */
    fun record(libraryPage: Int, overlay: Boolean) {
        if (tab == 2) shelf = libraryPage
        if (overlay) pendingFavorites = false
    }

    internal fun snapshot() = listOf(tab, shelf ?: -1, if (pendingFavorites) 1 else 0)

    companion object {
        fun restore(values: List<Int>): StartupNavigation? {
            if (values.size != 3 || values[0] !in 0..3 || values[1] !in -1..8 || values[2] !in 0..1) return null
            return StartupNavigation().apply {
                launched = true
                // A pre-0.42 window may still point at the retired discovery tab.
                tab = if (values[0] == 1) 0 else values[0]
                shelf = values[1].takeIf { it >= 0 }
                pendingFavorites = tab == 0 && shelf == null && values[2] == 1
            }
        }

        val Saver = listSaver<StartupNavigation, Int>(
            save = { if (it.launched) it.snapshot() else emptyList() }, restore = ::restore
        )
    }
}

package cn.flc.bk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Main-thread state shared by the home section and its detail. Each verified selection
 * owns its rows, including an empty success. Never cache results across account scopes.
 */
internal class HomeRecommendations(
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val read: suspend (List<String>) -> Results
) {
    private class Selection(val ids: List<String>) {
        var result by mutableStateOf(Results())
        var requested by mutableStateOf(false)
    }

    private var selected by mutableStateOf(Selection(emptyList()))
    private var visible by mutableStateOf(false)
    private var running = false
    private fun active() = scope.isActive && current()

    val data: Results
        get() {
            if (!active()) return Results()
            val batch = selected
            return if (visible && batch.requested) batch.result.copy(loading = true, error = null)
            else batch.result
        }

    /** Composition may see a new favorites list before its visibility observer runs. */
    fun dataFor(seeds: List<String>): Results = if (selected.ids == seeds) data else Results()

    /** A hidden section can finish its current read. Changing seeds immediately retires
     * even a successful result, without starting another read until a consumer is visible.
     */
    fun observe(visible: Boolean, seeds: List<String>) {
        if (!active()) return
        this.visible = visible
        if (selected.ids != seeds) selected = Selection(seeds.toList())
        val batch = selected
        if (visible && batch.ids.isNotEmpty() && batch.result.page == 0 &&
            batch.result.error == null && !batch.result.loading) batch.requested = true
        dispatch()
    }

    fun refresh() {
        if (!visible || !active() || selected.ids.isEmpty() || selected.result.loading) return
        selected.requested = true
        dispatch()
    }

    /** Called by the interrupted-read ledger. Hidden retries wait for a real visit. */
    fun reconnect() {
        if (!active() || selected.result.error == null) return
        selected.requested = true
        dispatch()
    }

    /** Serialize requests without queuing stale seeds. After each suspension look at the
     * latest selection, including when several favorite edits returned to the original IDs.
     */
    private fun dispatch() {
        if (running || !visible || !selected.requested) return
        running = true
        scope.launch {
            try {
                while (visible && active() && selected.requested) {
                    val batch = selected
                    batch.requested = false
                    val previous = batch.result
                    batch.result = previous.copy(loading = true, error = null)
                    try {
                        val next = read(batch.ids)
                        ensureActive()
                        if (batch !== selected || !active()) continue
                        check(next.page == 1 && next.cards.isEmpty() && next.count == next.total &&
                            next.received == next.count && !next.loading && next.error == null) {
                            "为你精选结果不完整，请重试"
                        }
                        batch.result = next
                    } catch (e: CancellationException) {
                        batch.result = previous
                        ensureActive()
                        if (batch === selected) throw e
                    } catch (e: Exception) {
                        ensureActive()
                        if (batch === selected && active()) {
                            batch.result = previous.copy(error = (e as? IllegalStateException)?.message
                                ?: "为你精选暂时不可用，请重试")
                        }
                    }
                }
            } finally {
                running = false
            }
        }
    }
}

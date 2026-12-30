package cn.flc.bk

import uniffi.bk_core.CollectionInfo

/** The profile, account library and in-page tabs share one pair of period IDs. */
internal enum class ListeningPeriod(val id: String, val title: String) {
    Week("week", "最近一周"), All("all", "全部时间");

    fun sheet() = Sheet(Kind.LISTEN, CollectionInfo(id, title, ""))

    fun open(model: BrowseModel) {
        if (model.signedIn) model.open(sheet())
    }

    companion object {
        fun from(id: String) = entries.firstOrNull { it.id == id }
    }
}

/** The listening endpoint has no next-page parameter. After normal row
 * validation, count the returned ranking, not a larger account-wide total.
 */
internal fun Results.listeningPage(): Results {
    check(page == 1 && cards.isEmpty() && received == tracks.size && total >= received &&
        (received > 0 || total == 0)) { "听歌排行数据不完整，请刷新" }
    return if (more || estimated) copy(total = received, estimated = false) else this
}

/** A ranking visit owns a single hidden period. Keep it with the navigation
 * entry, never in Room or in a global cache. A new login for the same account
 * must not be able to reuse the previous login's results or filter.
 */
internal class ListeningRanks<S : Any>(private val owner: String, private val scope: S) {
    class View(val period: ListeningPeriod, val rows: Results? = null, val position: SongBookmark? = null)

    private var hidden: View? = null

    /** Capture before replacing the visible list. A successful empty response is
     * reusable, while an interrupted first load must be requested on return.
     */
    fun switch(
        account: String, session: S, from: ListeningPeriod, to: ListeningPeriod,
        rows: Results, leave: () -> SongBookmark
    ): View? {
        if (account != owner || session !== scope || from == to) return null
        val next = hidden?.takeIf { it.period == to } ?: View(to)
        val loaded = rows.takeIf {
            it.page > 0 && !it.more && (it.count > 0 || !it.loading && it.error == null)
        }
        hidden = View(from, loaded, leave())
        return next
    }
}

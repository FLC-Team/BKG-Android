package cn.flc.bk.widget

import cn.flc.bk.player.Track
import java.util.UUID

/** Intents delivered by a launcher can outlive a service or login. The launcher receives
 * only a random view ID. Keep the account, track and intended button state in memory.
 */
internal class WidgetControls {
    private var session: Any? = null
    private var current: Track? = null
    private var playing = false
    private var interrupted = false
    private var viewId: String? = null

    fun bind(owner: Any?, track: Track?, requested: Boolean, suspended: Boolean = false): String? {
        if (session !== owner || current != track || playing != requested || interrupted != suspended) {
            session = owner
            current = track
            playing = requested
            interrupted = suspended
            viewId = if (owner != null && track != null) UUID.randomUUID().toString() else null
        }
        return viewId
    }

    fun accepts(id: String?, owner: Any?, track: Track?, requested: Boolean, suspended: Boolean = false): Boolean =
        id != null && viewId == id && session === owner && current == track &&
            playing == requested && interrupted == suspended
}

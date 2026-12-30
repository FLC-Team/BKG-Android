package cn.flc.bk.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One foreground source preparation. Kept on confirmation, retired on replacement or replay.
 * Holding a target across disk IO never retains a player, song, grant or account.
 */
internal class QualityTarget

internal fun preferredQualityValue(saved: String?) = saved?.takeIf { it in qualityOptions } ?: "128"

/** The preferred quality belongs to the device. Only the selection visible at the time of
 * the command may be forced online after persistence, even for a retry at the same quality.
 * Capture and compare on the main looper, on either side of the serialized write.
 */
internal class QualitySwitch(
    private val current: () -> QualityTarget?,
    private val store: suspend (previous: String, value: String) -> Boolean,
    private val writes: Mutex = Mutex(),
    private val applied: (reload: Boolean) -> Unit
) {
    private var writingQuality = false
    private var latest = 0L
    private val preferred = MutableStateFlow("128")
    val quality = preferred.asStateFlow()

    /** A concurrent settings refresh can see SharedPreferences' provisional in-memory
     * value before commit returns. Only the writer may apply that value or roll it back.
     */
    fun restore(saved: String?): Boolean {
        // A settings import owns the same lock when applying an already confirmed value.
        if (writingQuality) return false
        val value = preferredQualityValue(saved)
        if (preferred.value == value) return false
        preferred.value = value
        return true
    }

    suspend fun choose(value: String, target: QualityTarget? = current()): Boolean {
        if (value !in qualityOptions) return false
        val serial = ++latest
        return writes.withLock {
            if (serial != latest) return@withLock true
            writingQuality = true
            val success = try {
                store(preferred.value, value)
            } finally {
                writingQuality = false
            }
            if (success) {
                preferred.value = value
                applied(serial == latest && target != null && target === current())
            }
            success || serial != latest
        }
    }
}

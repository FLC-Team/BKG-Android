package cn.flc.bk.player

import android.content.Context
import android.content.SharedPreferences
import kotlin.math.sqrt

/** The slider and the last audible value are percentages. Mute preserves a nonzero
 * slider position, while dragging to zero leaves the previous setting available.
 */
internal data class PlayerVolume(
    val percent: Int = 100,
    val muted: Boolean = percent == 0,
    val lastAudible: Int = if (percent > 0) percent else 100
) {
    fun adjust(value: Int): PlayerVolume {
        val next = value.coerceIn(0, 100)
        return PlayerVolume(next, next == 0, if (next > 0) next else lastAudible)
    }

    fun toggle() = if (percent == 0) adjust(lastAudible) else copy(muted = !muted)

    /** PC masterVolumeGain uses the lower branch of a radius-200 circle. Keep
     * both endpoints exact and apply fades and focus attenuation after mapping.
     */
    fun gain(curved: Boolean): Float {
        if (muted || percent == 0) return 0f
        if (!curved || percent == 100) return percent / 100f
        val x = percent + 82.287565553
        return ((182.287565553 - sqrt(40_000.0 - x * x)) / 100.0).toFloat().coerceIn(0f, 1f)
    }
}

/** This device's output level is independent of the account queue, exported
 * preferences and Android's media stream. A damaged key must not undo mute.
 */
internal class PlayerVolumeStore(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("player_volume", Context.MODE_PRIVATE)

    fun read(): PlayerVolume {
        val stored = prefs.all
        val percent = (stored["percent"] as? Int)?.takeIf { it in 0..100 } ?: 100
        val last = (stored["lastAudible"] as? Int)?.takeIf { it in 1..100 } ?: 100
        return PlayerVolume(percent, percent == 0 || stored["muted"] == true, if (percent == 0) last else percent)
    }

    fun write(value: PlayerVolume) {
        prefs.edit().putInt("percent", value.percent).putBoolean("muted", value.muted)
            .putInt("lastAudible", value.lastAudible).apply()
    }
}

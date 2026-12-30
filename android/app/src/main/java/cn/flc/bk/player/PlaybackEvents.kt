package cn.flc.bk.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Only these codes may be retained. No source metadata, clock, request or exception
 * is accepted, including when a decoder passes an upstream error to the service.
 */
internal enum class PlaybackReason {
    APP_PAUSE, MEDIA_PAUSE, HEADSET_PAUSE, OUTPUT_DISCONNECTED,
    FOCUS_TRANSIENT, FOCUS_LOST, FOCUS_RETURNED, FOCUS_DENIED,
    STREAM_FAILED, HANDOFF_FAILED, NETWORK_WAIT, RECOVERED, LOCAL_RECOVERED, USER_RESUMED, BUFFER_TIMEOUT
}

internal data class PlaybackEvent(
    val reason: PlaybackReason,
    val lowPower: Boolean,
    val background: Boolean
)

/** Session-scoped, in-memory only. Export runs on IO, while commands and changes
 * of account run on the main looper. Return a detached, oldest-first snapshot.
 */
internal class PlaybackEvents {
    private val recent = MutableStateFlow<List<PlaybackEvent>>(emptyList())
    val timeline = recent.asStateFlow()

    @Synchronized fun record(event: PlaybackEvent) {
        val before = recent.value
        if (event != before.lastOrNull()) recent.value = before.takeLast(7) + event
    }

    fun snapshot(): List<PlaybackEvent> = recent.value.toList()

    @Synchronized fun clear() { recent.value = emptyList() }
}

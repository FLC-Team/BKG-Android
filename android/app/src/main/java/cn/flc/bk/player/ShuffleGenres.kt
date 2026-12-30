package cn.flc.bk.player

import cn.flc.bk.catalogueRequest
import cn.flc.bk.safeId
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Keep the PC feature namespace. Only numeric aggregates can enter a queue snapshot. */
internal fun shuffleFeature(value: String): Int {
    var result = 2166136261L.toInt()
    for (char in value) result = (result xor char.code) * 16777619
    return result
}

private val blanks = Regex("\\s+")
private val separators = Regex("[,，、;；|]")
private val unknown = setOf("-", "–", "—", "unknown", "n/a", "未分类", "未知", "未知流派", "未知歌手", "未知风格", "未知曲风")

internal fun String.shuffleLabel(): String? {
    if (length !in 1..128) return null
    return trim().lowercase().replace(blanks, " ").takeUnless { it.isBlank() || it in unknown }
}

/** The catalogue returns published genres and moods. Never infer a tag from a title, artist or playlist. */
internal fun genreFeatures(names: List<String>): List<Int> {
    val ids = linkedSetOf<Int>()
    for (name in names.take(8)) {
        if (name.length > 512) continue
        for (value in name.split(separators, limit = 9).take(8)) {
            val label = value.shuffleLabel() ?: continue
            if (label.all { it.isDigit() }) continue
            ids.add(shuffleFeature("genre:$label"))
            if (ids.size == 8) return ids.toList()
        }
    }
    return ids.toList()
}

/** Main-thread metadata book for one live playback session. Requests never own or mutate a choice. */
internal class ShuffleGenres {
    class Batch(val ids: List<String>, val queue: PlayQueue, val turn: Listening)

    private val checked = mutableMapOf<String, List<Int>>()
    private val validated = WeakHashMap<Track, String>()
    private var pending: Batch? = null
    private var attempted: Listening? = null
    private var nextAt = 0L
    private var tracks = WeakReference<List<Track>>(null)

    /** Cache validation, never a request or source. A local row sharing a numeric ID cannot inherit tags. */
    private val Track.genreId: String?
        get() = validated.getOrPut(this) {
            if (safeId(audioId)) catalogueRequest()?.audioId.orEmpty() else ""
        }.ifEmpty { null }

    fun features(song: Track): List<Int> {
        val tags = checked[song.audioId] ?: return emptyList()
        return if (tags.isNotEmpty() && song.genreId != null) tags else emptyList()
    }

    /** Use the confirmed audible turn as the budget, including across pause, seek and quality replacement. */
    fun begin(
        queue: PlayQueue, turn: Listening, now: Long,
        policy: PreloadPolicy, conditions: PreloadConditions
    ): Batch? {
        if (pending != null || attempted === turn || now < nextAt || queue.mode != PlayMode.SHUFFLE ||
            !turn.sampling || turn.elapsedMs < 1_000L) return null
        val current = queue.current ?: return null
        if (!policy.allows(current, conditions)) return null
        attempted = turn
        val first = current.genreId ?: return null
        if (tracks.get() !== queue.tracks) {
            tracks = WeakReference(queue.tracks)
            if (checked.isNotEmpty()) {
                // Do not build canonical requests for thousands of rows while pruning an edited playlist.
                val retained = queue.tracks.mapNotNullTo(hashSetOf()) { it.audioId.takeIf(checked::containsKey) }
                checked.keys.retainAll(retained)
            }
        }
        val ids = linkedSetOf<String>()
        if (first !in checked) ids.add(first)
        for (index in queue.remaining) {
            val id = queue.tracks[index].genreId ?: continue
            if (id !in checked) ids.add(id)
            if (ids.size == 50) break
        }
        if (ids.isEmpty()) return null
        nextAt = now + 5_000L
        return Batch(ids.toList(), queue, turn).also { pending = it }
    }

    /** Identity checks also cover an equal-looking queue restored under a different login. */
    fun accept(
        batch: Batch, queue: PlayQueue, turn: Listening, policy: PreloadPolicy,
        conditions: PreloadConditions, result: Map<String, List<String>>
    ) {
        if (pending !== batch) return
        pending = null
        if (queue !== batch.queue || turn !== batch.turn || !turn.sampling ||
            !policy.allows(queue.current ?: return, conditions)) return
        for (id in batch.ids) checked[id] = genreFeatures(result[id].orEmpty())
    }

    fun cancel(batch: Batch? = pending) {
        if (pending === batch) pending = null
    }

    fun clear(resetClock: Boolean = true) {
        cancel()
        checked.clear()
        validated.clear()
        tracks.clear()
        attempted = null
        if (resetClock) nextAt = 0L
    }
}

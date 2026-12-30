package cn.flc.bk.player

import cn.flc.bk.HistoryConsent
import cn.flc.bk.performers
import cn.flc.bk.recordingId
import cn.flc.bk.safeId
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

/** Order matters for eviction. Feature IDs contain no track names, account IDs or local URIs. */
internal data class VoteSnapshot(val updatedAt: Long, val scores: List<Pair<Int, Double>>)

/** Unconfirmed proposals for one exact queue. Keep the history cursor, priority
 * count and round boundary with the row when the media service is recreated.
 */
internal class ShufflePlan(val next: Choice, val previous: Choice) {
    fun matches(queue: PlayQueue) = next.base === queue && previous.base === queue
}

/** Device-only short-term preferences. An installation forgets weak evidence over time. */
internal class ShuffleVotes(private val clock: () -> Long = System::currentTimeMillis) {
    val genres = ShuffleGenres()
    private val scores = linkedMapOf<Int, Double>()
    private var updatedAt = 0L
    private var stored: VoteSnapshot? = null
    private var reserved: ShufflePlan? = null
    private val metadata = WeakHashMap<Track, Features>()

    private class Features(val song: Int, val artists: List<Int>, val album: Int?)

    /** Resolve old display labels only when structured credits are absent. Keep the old name-only keys. */
    private fun features(track: Track) = metadata.getOrPut(track) {
        val artists = track.performers().asSequence().mapNotNull {
            if (safeId(it.id)) "id:" + it.id else it.name.shuffleLabel()
        }.distinct().take(8).map { shuffleFeature("artist:" + it) }.toList()
        val album = track.albumId.takeIf(::safeId) ?: track.album.shuffleLabel()
        Features(shuffleFeature("song:" + track.recordingId), artists, album?.let { shuffleFeature("album:" + it) })
    }

    /** Choose once per confirmed queue, independently of the audio preload policy.
     * Both directions use the normal navigation rules, including the start of history.
     * Only Choice.confirm can spend a turn or consume a priority entry.
     */
    fun plan(queue: PlayQueue, random: Random = Random.Default): ShufflePlan? {
        if (queue.mode != PlayMode.SHUFFLE || queue.current == null) return null
        reserved?.takeIf { it.matches(queue) }?.let { return it }
        val next = queue.navigate(1, auto = true, votes = this, random = random) ?: return null
        val previous = queue.navigate(-1, votes = this, random = random) ?: return null
        return ShufflePlan(next, previous).also { reserved = it }
    }

    /** A prepared decoder and explicit forward navigation must use the displayed row. */
    fun reserve(queue: PlayQueue, random: Random = Random.Default): Choice? {
        return plan(queue, random)?.next ?: queue.navigate(1, auto = true, votes = this, random = random)
    }

    fun invalidateChoice() { reserved = null }

    private fun decay(time: Long = clock()): Double {
        if (time < updatedAt || updatedAt < 0) return 0.0
        val age = time - updatedAt
        return if (age !in 0 until 14_400_000L) 0.0 else 2.0.pow(-age / 1_800_000.0)
    }

    fun snapshot(): VoteSnapshot? {
        if (scores.isEmpty() || decay() == 0.0) return null
        return stored ?: VoteSnapshot(updatedAt, scores.toList()).also { stored = it }
    }

    /** Reject expired, duplicate or malformed votes without throwing away the associated queue. */
    fun restore(snapshot: VoteSnapshot?, plan: ShufflePlan? = null) {
        genres.clear()
        metadata.clear()
        reserved = plan
        scores.clear()
        stored = null
        updatedAt = snapshot?.updatedAt ?: 0L
        if (snapshot == null || decay() == 0.0 || snapshot.scores.size > 256) return
        for ((id, amount) in snapshot.scores) {
            if (id in scores || amount !in -6.0..6.0) {
                scores.clear()
                return
            }
            scores[id] = amount
        }
    }

    /** Preference signals and a 30-minute half-life mirror the desktop's short listening memory. */
    fun record(track: Track, signal: Double) {
        if (!signal.isFinite() || signal == 0.0) return
        stored = null
        val now = clock()
        val factor = decay(now)
        scores.replaceAll { _, score -> score * factor }
        scores.entries.removeAll { abs(it.value) < 0.005 }
        fun add(id: Int, amount: Double) {
            val next = (scores.remove(id) ?: 0.0) + amount
            if (abs(next) >= 0.005) scores[id] = next.coerceIn(-6.0, 6.0)
        }
        fun group(ids: List<Int>) {
            if (ids.isEmpty()) return
            val amount = signal / sqrt(ids.size.toDouble())
            for (id in ids) add(id, amount)
        }
        val item = features(track)
        add(item.song, signal)
        item.album?.let { add(it, signal) }
        group(item.artists)
        group(genres.features(track))
        while (scores.size > 256) scores.remove(scores.keys.first())
        updatedAt = now
    }

    /** Commit only after the requested source is ready. Replaying a prior row is a stronger signal. */
    fun confirm(previous: PlayQueue, choice: Choice, signal: Double) {
        if (previous.mode != PlayMode.SHUFFLE) return
        val recording = choice.track.recordingId
        previous.current?.let {
            if (it.recordingId != recording || signal > 0) record(it, signal)
        }
        if (choice.direct) {
            val repeat = previous.history.any { previous.tracks[it].recordingId == recording }
            record(choice.track, if (repeat) 1.2 else 0.4)
        }
    }

    /** Keep one uniform draw in five. Relax artist separation in single-artist libraries. */
    fun draw(pool: List<Int>, tracks: List<Track>, current: Track?, random: Random): Int {
        if (pool.size == 1 || random.nextDouble() < 0.2) return pool.random(random)
        val playing = current?.let(::features)
        val artists = playing?.artists.orEmpty()
        val artist = artists.firstOrNull()
        val album = playing?.album
        val candidates = Array(pool.size) { features(tracks[pool[it]]) }
        val share = if (artist == null) 0.0 else
            candidates.count { artist in it.artists }.toDouble() / pool.size
        val repeat = if (share > 0.5) (2.0 - 1.0 / share).coerceAtLeast(0.06) else 0.06
        val factor = decay()
        fun group(ids: List<Int>): Double {
            if (ids.isEmpty()) return 0.0
            return ids.sumOf { scores[it] ?: 0.0 } / sqrt(ids.size.toDouble())
        }
        var sum = 0.0
        val weights = DoubleArray(pool.size) { i ->
            val item = candidates[i]
            val score = (scores[item.song] ?: 0.0) * 0.3 +
                (item.album?.let { scores[it] } ?: 0.0) * 0.045 +
                group(item.artists) * 0.08 + group(genres.features(tracks[pool[i]])) * 0.09
            var weight = 1.0 + factor * score.coerceIn(-0.65, 1.0)
            if (artists.isNotEmpty() && item.artists.any { it in artists }) weight *= repeat
            if (album != null && item.album == album) weight *= 0.25
            sum += weight
            sum
        }
        val point = random.nextDouble() * sum
        return pool[weights.indexOfFirst { it > point }.takeIf { it >= 0 } ?: pool.lastIndex]
    }
}

/** Measure advancing play time and unique media coverage separately, excluding seeks and stalls. */
internal class Listening(
    elapsed: Long = 0,
    reported: Boolean = false,
    covered: List<LongRange> = emptyList(),
    position: Long = 0,
    localHistoryOnly: Boolean = false,
    syncElapsed: Long = 0,
    syncReported: Boolean = false
) {
    private var anchor: Long? = null
    private var syncAnchor: HistoryConsent? = null
    private var syncCredited = 0L
    private var prior = position
    private var credited = 0L
    private val ranges = covered.toMutableList()
    var elapsedMs = elapsed
        private set
    var reported = reported
        private set
    var localHistoryOnly = localHistoryOnly
        private set
    var syncElapsedMs = if (localHistoryOnly) 0L else syncElapsed
        private set
    var syncReported = syncReported
        private set

    val sampling: Boolean get() = anchor != null

    fun resetAnchor() {
        anchor = null
        syncAnchor = null
    }

    fun coverage(): List<LongRange> = ranges.sortedBy { it.first }

    /** Anchor on actual playback or the first nonzero fade step, without discarding an open interval. */
    fun begin(time: Long, position: Long, audible: Boolean, consent: HistoryConsent? = null) {
        if (!sampling && audible) sample(time, position, true, consent = consent)
    }

    /** Close an audible interval using its last pre-pause, pre-seek or pre-replacement position. */
    fun finish(time: Long, position: Long, audible: Boolean, localMatch: Boolean = false,
               consent: HistoryConsent? = null, durationMs: Long = 0L): HistoryConsent? {
        if (!sampling) return null
        val claim = sample(time, position, audible, localMatch, consent, durationMs)
        resetAnchor()
        return claim
    }

    /** Only a new audible interval wholly within one opt-in period can issue a sync claim.
     * Keep previous opted-in time across pauses, but discard it on any credited local match.
     * Neither a restored count nor a change of duration alone can cause an upload.
     */
    fun sample(time: Long, position: Long, playing: Boolean, localMatch: Boolean = false,
               consent: HistoryConsent? = null, durationMs: Long = 0L): HistoryConsent? {
        val previous = anchor
        val previousConsent = syncAnchor
        val syncStart = syncCredited
        val last = prior
        val start = credited
        prior = position
        credited = position
        syncCredited = position
        anchor = if (playing) time else null
        syncAnchor = if (playing && !localMatch && !localHistoryOnly && !syncReported) consent else null
        if (!playing || previous == null) return null
        val delta = time - previous
        if (delta !in 1..5000 || position <= last || position - start > delta + 500) return null
        credited = minOf(position, start + delta)
        elapsedMs += credited - start
        if (localMatch) {
            localHistoryOnly = true
            syncElapsedMs = 0L
        }
        var left = start
        var right = credited
        val iterator = ranges.iterator()
        while (iterator.hasNext()) {
            val part = iterator.next()
            if (part.last < left || part.first > right) continue
            left = minOf(left, part.first)
            right = maxOf(right, part.last)
            iterator.remove()
        }
        ranges.add(left..right)
        if (ranges.size > 64) ranges.remove(ranges.minBy { it.last - it.first })

        if (consent == null || syncAnchor !== consent || previousConsent !== consent) return null
        // Absorb decoder jitter within this consent period only. A rejected sample or
        // a new consent identity starts at its actual position, dropping any older lead.
        syncCredited = minOf(position, syncStart + delta)
        syncElapsedMs = minOf(30_000L, syncElapsedMs + (syncCredited - syncStart))
        if (syncElapsedMs < threshold(durationMs)) return null
        syncReported = true
        syncAnchor = null
        return consent
    }

    private fun threshold(durationMs: Long) = if (durationMs > 0) minOf(30_000L, durationMs / 2) else 30_000L

    /** Bypass the one-second mute cache near the claim, including a tick crossing into this window. */
    fun nearClaim(durationMs: Long, consent: HistoryConsent? = null): Boolean {
        val cutoff = threshold(durationMs) - 1_100L
        return (!reported && elapsedMs >= cutoff) ||
            (consent != null && !syncReported && !localHistoryOnly && syncElapsedMs >= cutoff)
    }

    /** Claim one history event per listen, including across source replacement or process restart. */
    fun claim(durationMs: Long): Boolean {
        if (reported || elapsedMs < threshold(durationMs) || elapsedMs == 0L) return false
        reported = true
        return true
    }

    /** Clip old intervals to the new duration after source changes. A seek to the tail is never a skip. */
    fun signal(durationMs: Long, auto: Boolean, position: Long = prior): Double {
        if (elapsedMs == 0L || ranges.isEmpty()) return 0.0
        val limit = durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE
        val covered = ranges.sumOf { (minOf(it.last, limit) - it.first).coerceAtLeast(0L) }
        return when {
            covered == 0L -> 0.0
            durationMs > 0 && covered >= durationMs * 0.9 -> 0.8
            auto || durationMs > 0 && position >= durationMs * 0.9 -> 0.0
            elapsedMs < 10_000 -> -1.0
            durationMs <= 0 -> 0.0
            covered < durationMs * 0.3 -> -0.65
            else -> -0.15
        }
    }
}

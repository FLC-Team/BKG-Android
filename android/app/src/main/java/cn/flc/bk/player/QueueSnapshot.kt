package cn.flc.bk.player

import cn.flc.bk.stableCover
import cn.flc.bk.artistRows
import cn.flc.bk.localMatchHash
import cn.flc.bk.readArtists
import cn.flc.bk.publicSongPage
import cn.flc.bk.withSongPage
import org.json.JSONArray
import org.json.JSONObject

internal class NewerQueueVersion : IllegalArgumentException()

/** A paused selection can replace the visible cursor before producing any sound.
 * Keep one earlier listen within the same queue, never another copy of its media.
 */
internal data class LastPlayedRow(
    val index: Int,
    val localOnly: Boolean,
    val positionMs: Long = 0,
    val listenedMs: Long = 0,
    val reported: Boolean = false,
    val covered: List<LongRange> = emptyList(),
    val localHistoryOnly: Boolean = false,
    val syncElapsedMs: Long = 0,
    val syncReported: Boolean = false
) {
    fun withoutProgress() = LastPlayedRow(index, localOnly)

    fun resumeListening() = Listening(listenedMs, reported, covered, positionMs, localHistoryOnly,
        syncElapsedMs, syncReported)

    /** Do not guess between duplicate occurrences or weaken a strict local request. */
    fun matches(order: PlayQueue): Boolean {
        val track = order.tracks.getOrNull(index) ?: return false
        return order.current != null && order.index != index && (!localOnly || track.localMatchHash() != null) &&
            order.tracks.indices.none { it != index && order.tracks[it].id == track.id }
    }

    /** A deletion, replacement or later reinsertion of the same ID cannot inherit the old clock. */
    fun remap(before: PlayQueue, after: PlayQueue): LastPlayedRow? {
        val track = before.tracks.getOrNull(index) ?: return null
        val moved = if (before.tracks === after.tracks) index else after.tracks.indexOfFirst { it === track }
        if (moved < 0 || moved == after.index) return null
        val next = if (moved == index) this else copy(index = moved)
        return next.takeIf { it.matches(after) }
    }

    /** The current shuffle history may already contain the original occurrence.
     * Reuse that cursor without consuming a later queued replay of the same row.
     */
    fun selection(order: PlayQueue): Choice {
        val previous = order.history.indexOfLast { it == index }.takeIf { it >= 0 }
        return Choice(order, index, historyIndex = previous, localOnly = localOnly)
    }

    fun encode(): JSONObject = JSONObject()
        .put("index", index)
        .put("localOnly", localOnly)
        .put("position", positionMs)
        .put("listened", listenedMs)
        .put("reported", reported)
        .put("localHistoryOnly", localHistoryOnly)
        .put("syncElapsed", syncElapsedMs)
        .put("syncReported", syncReported)
        .put("covered", JSONArray(covered.map { JSONArray().put(it.first).put(it.last) }))
}

/** Only confirmed metadata is serialized. Resolved sources, pending choices and user intent are transient. */
internal data class QueueSnapshot(
    val order: PlayQueue = PlayQueue(),
    val positionMs: Long = 0,
    val listenedMs: Long = 0,
    val reported: Boolean = false,
    val covered: List<LongRange> = emptyList(),
    val votes: VoteSnapshot? = null,
    val localHistoryOnly: Boolean = false,
    val syncElapsedMs: Long = 0,
    val syncReported: Boolean = false,
    val lastPlayed: LastPlayedRow? = null
) {
    fun resumeListening() = Listening(listenedMs, reported, covered, positionMs, localHistoryOnly,
        syncElapsedMs, syncReported)

    /** Local recents alone never authorize a send. A fresh in-memory claim is also required. */
    fun canSync(heard: Track) = !order.localOnly && !localHistoryOnly && reported && syncReported &&
        syncElapsedMs in 1L..listenedMs && heard == order.current

    /** Draw on the restore worker, without starting a service or resolving media. */
    fun planShuffle(): ShufflePlan? {
        if (order.mode != PlayMode.SHUFFLE || order.current == null) return null
        return ShuffleVotes().apply { restore(votes) }.plan(order)
    }

    /** A bare snapshot contains no speculative rows. The live owner supplies its in-memory choices. */
    fun asPaused(plan: ShufflePlan? = null): PlaybackState {
        val shuffle = plan?.takeIf { it.matches(order) }
        return PlaybackState(
            queue = order.tracks, currentIndex = order.index, positionMs = positionMs,
            durationMs = order.current?.durationMs ?: 0L, mode = order.mode,
            upcoming = order.priority.map { order.tracks[it] }, localOnly = order.localOnly,
            nextRow = shuffle?.next?.index ?: order.knownNext(),
            previousRow = shuffle?.previous?.index ?: order.knownPrevious(), priorityRows = order.priority
        )
    }

    private fun progress(key: String) = JSONObject()
        .put("key", key)
        .put("position", positionMs)
        .put("listened", listenedMs)
        .put("reported", reported)
        .put("localHistoryOnly", localHistoryOnly)
        .put("syncElapsed", syncElapsedMs)
        .put("syncReported", syncReported)
        .put("covered", JSONArray(covered.map { JSONArray().put(it.first).put(it.last) }))

    fun encodeProgress(key: String) = progress(key).toString()

    fun encode(key: String = ""): String {
        val rows = JSONArray()
        for (track in order.tracks) {
            validateSource(track.id, track.uri)
            val artwork = stableCover(track.artwork)
            rows.put(JSONObject().apply {
                put("id", track.id)
                put("title", track.title)
                put("artist", track.artist)
                if (track.artists.isNotEmpty()) put("artists", artistRows(track.artists))
                if (track.vip) put("vip", true)
                track.publicSongPage().takeIf { it.isNotEmpty() }?.let { put("officialPage", it) }
                put("album", track.album)
                put("artwork", artwork)
                put("duration", track.durationMs)
                put("uri", track.uri)
                put("hash", track.hash)
                put("albumId", track.albumId)
                put("audioId", track.audioId)
                put("privilege", track.privilege)
                put("fileId", track.fileId)
                put("cloudAudioId", track.cloudAudioId)
                put("cloudName", track.cloudName)
            })
        }
        return progress(key).apply {
            put("version", 1)
            put("tracks", rows)
            put("index", order.index)
            if (order.localOnly) put("localOnly", true)
            lastPlayed?.takeIf { it.matches(order) }?.let { put("lastPlayed", it.encode()) }
            put("mode", order.mode.name)
            put("priority", JSONArray(order.priority))
            order.resumeAt?.let { put("resumeAt", it) }
            put("history", JSONArray(order.history))
            put("cursor", order.cursor)
            put("remaining", JSONArray(order.remaining))
            votes?.let {
                put("preferences", JSONObject().put("at", it.updatedAt)
                    .put("scores", JSONArray(it.scores.map { score ->
                        JSONArray().put(score.first).put(score.second)
                    })))
            }
        }.toString()
    }

    companion object {
        /** A stable local ID may outlive its original document grant. Never serialize a playback URL. */
        private fun validateSource(id: String, uri: String?) {
            require(id.isNotBlank() && (uri == null || uri.startsWith("content://")))
            require(!id.contains("://") || uri != null && id.startsWith("local:content://"))
        }

        /** Optional metadata is independent of the queue. Older saves contain neither section. */
        private fun preferences(value: JSONObject): VoteSnapshot? {
            val saved = value.optJSONObject("preferences") ?: return null
            return runCatching {
                // JSONObject getters coerce text and truncate fractional or overflowing IDs.
                val at = saved.get("at")
                require((at is Long || at is Int) && saved.getLong("at") >= 0L)
                val pairs = saved.getJSONArray("scores")
                require(pairs.length() <= 256)
                val seen = hashSetOf<Int>()
                val scores = List(pairs.length()) {
                    val pair = pairs.getJSONArray(it)
                    require(pair.length() == 2)
                    require(pair.get(0) is Int || pair.get(0) is Long)
                    val id = pair.getLong(0)
                    val weight = pair.get(1)
                    require(id in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() && seen.add(id.toInt()))
                    require(weight is Number && weight.toDouble() in -6.0..6.0)
                    id.toInt() to weight.toDouble()
                }
                VoteSnapshot(saved.getLong("at"), scores)
            }.getOrNull()
        }

        private fun coverage(source: JSONObject, elapsed: Long): List<LongRange> {
            val intervals = source.optJSONArray("covered") ?: return emptyList()
            return runCatching {
                require(intervals.length() <= 64)
                var last = -1L
                var total = 0L
                List(intervals.length()) {
                    val pair = intervals.getJSONArray(it)
                    val start = pair.getLong(0)
                    val end = pair.getLong(1)
                    require(start > last && end > start && end < Long.MAX_VALUE / 1000)
                    total += end - start
                    require(total <= elapsed)
                    last = end
                    start..end
                }
            }.getOrDefault(emptyList())
        }

        /** Only the complete queue can carry a second listen. Reject a malformed
         * optional record independently of the selected track and its progress.
         */
        private fun lastPlayed(source: JSONObject, order: PlayQueue): LastPlayedRow? {
            val row = source.optJSONObject("lastPlayed") ?: return null
            return runCatching {
                fun whole(name: String): Long {
                    val value = row.get(name)
                    require(value is Int || value is Long)
                    return (value as Number).toLong().also { require(it in 0L until Long.MAX_VALUE / 1000) }
                }
                val index = whole("index")
                require(index < order.tracks.size)
                val elapsed = whole("listened")
                val sync = whole("syncElapsed")
                require(sync <= minOf(elapsed, 30_000L))
                val ranges = coverage(row, elapsed)
                require(ranges.size == row.getJSONArray("covered").length())
                LastPlayedRow(index.toInt(), row.get("localOnly") as Boolean, whole("position"),
                    elapsed, row.get("reported") as Boolean, ranges, row.get("localHistoryOnly") as Boolean,
                    sync, row.get("syncReported") as Boolean).takeIf { it.matches(order) }
            }.getOrNull()
        }

        /** Reject inconsistent indexes before restoring history. A malformed session cannot auto-play. */
        fun decode(json: String, checkpoint: String? = null): QueueSnapshot {
            val value = JSONObject(json)
            if (value.getInt("version") > 1) throw NewerQueueVersion()
            require(value.getInt("version") == 1)
            val tracks = value.getJSONArray("tracks").let { rows ->
                List(rows.length()) { i ->
                    val row = rows.getJSONObject(i)
                    val uri = row.optString("uri").ifBlank { null }
                    val id = row.getString("id")
                    validateSource(id, uri)
                    Track(
                        id = id,
                        title = row.getString("title"),
                        artist = row.optString("artist"),
                        artists = readArtists(row.optJSONArray("artists")),
                        vip = row.opt("vip") == true,
                        album = row.optString("album"),
                        artwork = stableCover(row.optString("artwork")),
                        durationMs = row.optLong("duration").coerceAtLeast(0),
                        uri = uri,
                        hash = row.optString("hash").ifBlank { null },
                        albumId = row.optString("albumId"),
                        audioId = row.optString("audioId"),
                        privilege = row.optInt("privilege"),
                        fileId = row.optString("fileId"),
                        cloudAudioId = row.optString("cloudAudioId"),
                        cloudName = row.optString("cloudName")
                    ).withSongPage(row.opt("officialPage") as? String ?: "")
                }
            }
            fun indices(name: String, repeat: Boolean = false): List<Int> {
                val array = value.getJSONArray(name)
                require(array.length() <= if (repeat) 200 else tracks.size)
                val list = List(array.length()) { array.getInt(it).also { i -> require(i in tracks.indices) } }
                require(repeat || list.distinct().size == list.size)
                return list
            }
            val index = value.getInt("index")
            require(index in tracks.indices || index == -1 && tracks.isEmpty())
            val mode = PlayMode.valueOf(value.getString("mode"))
            val priority = indices("priority")
            val history = indices("history", repeat = true)
            val cursor = value.getInt("cursor")
            val remaining = indices("remaining").toSet()
            if (mode == PlayMode.SHUFFLE && tracks.isNotEmpty()) {
                require(history.getOrNull(cursor) == index)
            } else {
                require(history.isEmpty() && cursor == -1 && remaining.isEmpty())
            }
            // Only the complete queue owns this flag. A checkpoint cannot weaken it.
            val restricted = index >= 0 && value.has("localOnly") && value.opt("localOnly") != false
            val resumeAt = (value.opt("resumeAt") as? Int)?.takeIf { mode == PlayMode.LOOP && it in tracks.indices }
            val order = PlayQueue(tracks, index, mode, priority, remaining, history, cursor,
                localOnly = restricted, resumeAt = resumeAt)
            val heard = lastPlayed(value, order)
            // Pre-index snapshots omit this bit. A checkpoint cannot clear the complete
            // snapshot's privacy flag. A new listen with a fresh flag gets a new key.
            fun privateListen(source: JSONObject) =
                source.has("localHistoryOnly") && source.opt("localHistoryOnly") != false
            // Before split clocks, reported could mean an upload was already attempted.
            // Never promote the old local elapsed time to opted-in time or undo a full claim.
            fun syncClaimed(source: JSONObject) = if (source.has("syncReported"))
                source.opt("syncReported") != false
            else source.has("reported") && source.opt("reported") != false
            fun snapshot(source: JSONObject): QueueSnapshot {
                val position = source.getLong("position")
                val listened = source.optLong("listened")
                require(position >= 0 && position < Long.MAX_VALUE / 1000)
                require(listened >= 0 && listened < Long.MAX_VALUE / 1000)
                val localHistoryOnly = privateListen(value) || privateListen(source)
                val raw = source.opt("syncElapsed")
                val syncElapsed = if (!localHistoryOnly && source.opt("syncReported") is Boolean &&
                    (raw is Int || raw is Long)) {
                    (raw as Number).toLong().takeIf { it in 0L..minOf(listened, 30_000L) } ?: 0L
                } else 0L
                return QueueSnapshot(order, position, listened, source.optBoolean("reported"),
                    coverage(source, listened), preferences(value), localHistoryOnly, syncElapsed,
                    syncClaimed(value) || syncClaimed(source), heard)
            }
            // A stale or torn progress checkpoint must never replace a complete newer queue.
            val key = value.optString("key")
            if (!checkpoint.isNullOrBlank() && key.isNotEmpty()) {
                val update = runCatching {
                    val progress = JSONObject(checkpoint)
                    if (progress.optString("key") == key) snapshot(progress) else null
                }.getOrNull()
                if (update != null) return update
            }
            return snapshot(value)
        }
    }
}

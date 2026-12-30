package cn.flc.bk

import androidx.room.TypeConverter
import cn.flc.bk.player.Track
import org.json.JSONArray
import org.json.JSONException

/** An empty ID is a name-only credit. It is never replaced by a user ID or the album artist. */
data class SongArtist(val name: String, val id: String = "")

/** Preserve credit order and distinct people sharing a name. A repeated ID is an alias. */
internal fun creditedArtists(artists: List<SongArtist>): List<SongArtist> {
    if (artists.isEmpty()) return emptyList()
    val known = mutableSetOf<String>()
    val byName = mutableMapOf<String, Int>()
    val result = mutableListOf<SongArtist>()
    for (entry in artists) {
        val name = entry.name.trim()
        if (name.isBlank() || name == "-" || name == "未知歌手") continue
        val id = entry.id.trim().takeIf(::safeId).orEmpty()
        if (id.isNotEmpty() && !known.add(id)) continue
        val match = byName[name]
        if (match == null) byName[name] = result.size
        else if (id.isEmpty()) continue
        else if (result[match].id.isEmpty()) {
            result[match] = SongArtist(name, id)
            continue
        }
        result += SongArtist(name, id)
    }
    return result
}

/** Never split structured band names. The older display text can still offer a complete-name lookup. */
internal fun Track.performers(): List<SongArtist> =
    creditedArtists(artists).ifEmpty { creditedArtists(artistCredits(artist).map { SongArtist(it) }) }

internal fun artistRows(artists: List<SongArtist>) = JSONArray().apply {
    creditedArtists(artists).forEach { put(JSONArray().put(it.name).put(it.id)) }
}

/** A malformed optional credit cannot make a legacy song, whole shelf or queue unreadable. */
internal fun readArtists(rows: JSONArray?): List<SongArtist> {
    if (rows == null) return emptyList()
    return creditedArtists(buildList {
        for (i in 0 until rows.length()) {
            val row = rows.optJSONArray(i) ?: continue
            if (row.length() != 2) continue
            val name = row.opt(0) as? String ?: continue
            add(SongArtist(name, row.opt(1) as? String ?: ""))
        }
    })
}

class ArtistStorage {
    @TypeConverter
    fun encode(value: List<SongArtist>): String = if (value.isEmpty()) "[]" else artistRows(value).toString()

    @TypeConverter
    fun decode(value: String): List<SongArtist> = if (value == "[]") emptyList() else try {
        readArtists(JSONArray(value))
    } catch (_: JSONException) {
        // Fall back to the original artist label, never to an inferred ID.
        emptyList()
    }
}

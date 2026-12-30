package cn.flc.bk

import cn.flc.bk.player.Track
import java.text.Normalizer

private val acronym = Regex("""[A-Z0-9]{1,3}/[A-Z0-9]{1,3}""")
private val hiddenSyntax = Regex("""[\p{Cf}\p{Zl}\p{Zp}∕⁄=]|%[a-fA-F0-9]{2}|&(?:#\w+|[a-zA-Z]+);""")
private val address = Regex(
    """(?i)(?:[a-z][a-z0-9+.-]*:\S|[\p{L}\p{N}.-]+\.(?:[a-z]{2,}|m4[av]|3gp)|(?:\d{1,3}\.){3}\d{1,3}|\S@\S)"""
)
private val sensitiveField = Regex(
    """(?i)(?:token|password|cookie|authorization|bearer|session|user[_ -]?id|uid|account|""" +
        """device[_ -]?id|dfid|uuid|hash|账号|手机号|密码|口令)(?:\s*:|\s+\S)|""" +
        """(?:secret|signature|auth|sign|key|phone|mid|分享地址|链接)\s*:"""
)
private val opaqueIdentifier = Regex("""\d{10,}|[a-zA-Z0-9_-]{32,}""")

/** Check the complete field before trimming. Normalize only for inspection so full-width
 * separators cannot disguise a URI, credentials or a path. Preserve short names like AC/DC.
 */
private fun String.shareLabel(catalogueSearch: Boolean = false): String? {
    val original = publicMediaLabel()?.trim() ?: return null
    val normalized = Normalizer.normalize(original, Normalizer.Form.NFKC)
    if (normalized.publicMediaLabel() == null || hiddenSyntax.containsMatchIn(normalized) ||
        address.containsMatchIn(normalized) || sensitiveField.containsMatchIn(normalized) ||
        opaqueIdentifier.containsMatchIn(normalized)) return null
    if (!catalogueSearch && '/' in normalized && !acronym.matches(normalized)) return null
    return original.takeUnless { it == "<unknown>" || it == "-" }
}

/** Keep the displayed credit intact. Expand a lone first credit or a missing label using
 * only this recording's structured names. Neither artist IDs nor a lookup enter the text.
 */
private fun Track.shareArtists(): String? {
    val primary = if (artist.isBlank() || artist == "未知歌手") null else (artist.shareLabel() ?: return null)
    if (uri != null || artists.isEmpty()) return primary
    val names = creditedArtists(artists).mapNotNull { it.name.shareLabel() }
    if (primary != null && primary != names.firstOrNull()) return primary
    return names.joinToString("、").takeIf { it.length in 1..512 } ?: primary
}

private fun Track.hasPublicTitleSource(): Boolean {
    if (isCloud || unavailable || cloudAudioId.isNotEmpty() || cloudName.isNotEmpty()) return false
    val catalogue = id.startsWith("kg:") && uri == null
    val local = id.startsWith("local:") && localContentUri(uri)
    return catalogue || local
}

/** A public title with a slash can be looked up in its own catalogue. A local provider
 * might supply a file path, so its title must pass the full checks before a lookup too.
 */
internal fun Track.canFindTitle(): Boolean =
    hasPublicTitleSource() && title.shareLabel(catalogueSearch = uri == null) != null

private val songPage = Regex("""https://www\.kugou\.com/(?:song|mixsong)/[a-zA-Z0-9]{1,24}\.html""")

/** Only an explicit public song page can accompany the corresponding catalogue row.
 * Recheck it after reading a queue or database. Never derive a link from a hash, ID,
 * cover or playable URL, and never send a stored page back in an API request.
 */
internal fun Track.publicSongPage(candidate: String = officialPage): String {
    if (candidate.isEmpty() || candidate.length > 64 || !songPage.matches(candidate) ||
        opaqueIdentifier.containsMatchIn(candidate) || catalogueRequest() == null) return ""
    return candidate
}

internal fun Track.withSongPage(candidate: String): Track {
    val verified = publicSongPage(candidate)
    return if (verified == officialPage) this else copy(officialPage = verified)
}

/** Both entry points share the same validated text even if no public page was supplied. */
internal fun Track.shareText(): String? {
    if (!hasPublicTitleSource()) return null
    val name = title.shareLabel() ?: return null
    val credit = shareArtists()
    val release = album.shareLabel()
    return buildString {
        append(name)
        if (credit != null) append(" — ").append(credit)
        if (release != null) append("\n专辑：").append(release)
        publicSongPage().takeIf { it.isNotEmpty() }?.let { append('\n').append(it) }
    }
}

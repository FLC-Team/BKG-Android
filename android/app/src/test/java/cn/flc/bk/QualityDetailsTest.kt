package cn.flc.bk

import cn.flc.bk.player.Track
import cn.flc.bk.player.qualityOptions
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.QualityInfo
import uniffi.bk_core.QualityState

class QualityDetailsTest {
    private val hash = "aB".repeat(16)
    private fun song(audio: String = "73", album: String = "42", source: String = hash) =
        Track("kg:$source:$audio:$album", "合成录音", "歌手", "专辑", "封面", 60_000L,
            hash = source, audioId = audio, albumId = album, privilege = 10, fileId = "77", vip = true)

    private fun offer(tier: String = "128", size: Long = 4_194_304) =
        QualityInfo(tier, QualityState.OFFERED, "ogg", size, 128, 0, 1, -1, 0)

    private fun rows(size: Long = 4_194_304) = qualityOptions.keys.map { offer(it, size) }

    @Test fun aCatalogueRequestContainsOnlyVerifiedIdentityFieldsAndNoDisplayMetadata() {
        val full = song()
        val request = checkNotNull(full.catalogueRequest())
        assertEquals(Track("kg:${hash.lowercase()}:73:42", "", hash = hash.lowercase(), albumId = "42", audioId = "73"), request)
        assertEquals(request, full.asPlaylistRow().catalogueRequest())
        assertEquals(request, full.copy(fileId = "81").asPlaylistRow().catalogueRequest())
        assertEquals(request, request.catalogueRequest())
        assertNotNull(song(source = "", audio = "9007199254740991").catalogueRequest())
        assertNotNull(song(audio = "0", album = "").catalogueRequest())
        assertEquals(song(audio = "0", album = "").catalogueRequest(), song(audio = "", album = "0").catalogueRequest())
    }

    @Test fun localCloudHiddenMismatchedAndMalformedIdentitiesNeverStartALookup() = runBlocking {
        var requests = 0
        val source = QualityDetails(this, { true }) { requests++; rows() }
        val row = song()
        for (invalid in listOf(
            row.copy(uri = "content://example/music"), row.copy(id = "local:content://example/music"),
            row.copy(id = "cloud:owner:track"), row.copy(cloudAudioId = "17"), row.copy(cloudName = "private"),
            row.copy(id = "restricted:4:7"), row.copy(id = "unknown"),
            row.copy(hash = "c".repeat(32)), row.copy(audioId = "74"), row.copy(albumId = "43"),
            song(source = "not-a-hash"), song(source = "", audio = ""), song(source = "", audio = "0"),
            song(album = "01"), song(audio = "-1"), song(album = "9007199254740992")
        )) assertNull(source.observe(invalid))
        yield()
        assertEquals(0, requests)
    }

    @Test fun sizesIncludeSmallFilesThousandsAndUnknownSizesWithoutGuessing() {
        assertNull(qualitySize(-1))
        assertNull(qualitySize(0))
        assertEquals("1 B", qualitySize(1))
        assertEquals("1,023 B", qualitySize(1023))
        assertEquals("1.5 KiB", qualitySize(1536))
        assertEquals("1.0 MiB", qualitySize(1_048_576))
        assertEquals("1.0 GiB", qualitySize(1_073_741_824))
        assertEquals("1,024.0 GiB", qualitySize(1L shl 40))
        assertTrue(qualityLine(offer().copy(bitrate = 1432)).full.contains("1,432 kbps"))
    }

    @Test fun resourceFlagsAreNotTreatedAsAnAccountGrantOrVipBadge() {
        val standard = offer()
        assertEquals("曲库已提供 · 4.0 MiB · OGG · 128 kbps", qualityLine(standard).full)
        val restricted = standard.copy(state = QualityState.RESTRICTED, privilege = 10)
        assertEquals("需额外权益", qualityLine(restricted).caption)
        assertEquals("暂不可用 · 需权益", qualityLine(restricted.copy(status = 0)).caption)
        assertEquals("暂不可用", qualityLine(restricted.copy(privilege = 0, failProcess = 3)).caption)
        assertEquals("曲库未提供", qualityLine(standard.copy(state = QualityState.MISSING)).full)
        val blocked = standard.copy(status = 0, format = "https://example.invalid/secret", bitrate = -1)
        val unknown = qualityLine(blocked)
        assertEquals(QualityState.UNKNOWN, unknown.state)
        assertEquals("状态待确认 · 4.0 MiB", unknown.full)
        assertFalse(unknown.full.contains("secret"))
        assertFalse(qualityLine(restricted).full.contains("VIP"))
        assertFalse(qualityLine(standard).full.contains("可播"))
    }

    @Test fun duplicateConsumersShareOneJobAndACompletedLookupIsBrieflyReusable() = runBlocking {
        var requests = 0
        var now = 1L
        val reply = CompletableDeferred<List<QualityInfo>>()
        val source = QualityDetails(this, { true }, { now }) { requests++; reply.await() }
        val first = checkNotNull(source.observe(song()))
        val second = checkNotNull(source.observe(song().asPlaylistRow()))
        yield()
        assertEquals(1, requests)
        assertEquals(QualityResult.Loading, second.result)
        first.close()
        first.close()
        reply.complete(rows().reversed())
        yield()
        assertNull(first.result)
        assertEquals(qualityOptions.keys, (second.result as QualityResult.Ready).rows.keys)
        second.close()
        now += 59_999L
        val hit = checkNotNull(source.observe(song()))
        assertTrue(hit.result is QualityResult.Ready)
        hit.close()
        now++
        val expired = checkNotNull(source.observe(song()))
        assertEquals(QualityResult.Loading, expired.result)
        yield()
        assertEquals(2, requests)
        expired.close()
    }

    @Test fun identityIncludesTheReleaseAndResourceCacheIsBounded() = runBlocking {
        var requests = 0
        val source = QualityDetails(this, { true }) { requests++; rows() }
        for (i in 1..13) {
            val item = checkNotNull(source.observe(song(album = i.toString())))
            yield()
            assertTrue(item.result is QualityResult.Ready)
            item.close()
        }
        val evicted = checkNotNull(source.observe(song(album = "1")))
        val other = checkNotNull(source.observe(song(audio = "74", album = "13")))
        yield()
        assertEquals(15, requests)
        evicted.close()
        other.close()
    }

    @Test fun retryRejectsDuplicateOrPartialTiersAndDoesNotEchoTransportErrors() = runBlocking {
        var attempts = 0
        val source = QualityDetails(this, { true }) {
            when (++attempts) {
                1 -> error("https://example.invalid/private")
                2 -> rows().dropLast(1)
                3 -> rows().dropLast(1) + offer("128")
                else -> rows()
            }
        }
        val panel = checkNotNull(source.observe(song()))
        val menu = checkNotNull(source.observe(song()))
        repeat(3) {
            yield()
            assertEquals(QualityResult.Failed, panel.result)
            menu.retry()
            panel.retry()
            assertEquals(QualityResult.Loading, panel.result)
        }
        yield()
        assertTrue(panel.result is QualityResult.Ready)
        assertEquals(4, attempts)
        panel.close()
        menu.close()
    }

    @Test fun lateCompletionFromCancelledLookupCannotReplaceTheNewLookupOrItsCache() = runBlocking {
        val pending = CompletableDeferred<Unit>()
        var requests = 0
        val source = QualityDetails(this, { true }) {
            if (++requests == 1) withContext(NonCancellable) { pending.await(); rows(1) } else rows(42)
        }
        val old = checkNotNull(source.observe(song()))
        yield()
        old.close()
        val next = checkNotNull(source.observe(song()))
        yield()
        pending.complete(Unit)
        yield()
        assertNull(old.result)
        assertEquals("42 B", (next.result as QualityResult.Ready).rows.getValue("128").size)
        next.close()
        val cached = checkNotNull(source.observe(song()))
        assertEquals("42 B", (cached.result as QualityResult.Ready).rows.getValue("128").size)
        cached.close()
    }

    @Test fun switchingLoginDropsOldResultsAndPreventsOldActionsFromLaunchingMoreCalls() = runBlocking {
        var current = true
        var requests = 0
        val reply = CompletableDeferred<List<QualityInfo>>()
        val old = QualityDetails(this, { current }) { requests++; reply.await() }
        val visible = checkNotNull(old.observe(song()))
        yield()
        current = false
        reply.complete(rows())
        yield()
        assertNull(old.observe(song()))
        assertNull(visible.result)
        visible.retry()
        visible.close()
        val fresh = QualityDetails(this, { true }) { requests++; rows() }
        val renewed = checkNotNull(fresh.observe(song()))
        yield()
        assertEquals(2, requests)
        assertTrue(renewed.result is QualityResult.Ready)
        renewed.close()
    }
}

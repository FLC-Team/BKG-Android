package cn.flc.bk

import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** No network or real account data. Records use opaque synthetic bytes and an isolated root. */
class ArtworkStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val owner = "a".repeat(64)
    private val other = "b".repeat(64)
    private val url = "https://sample.kgimg.com/cover/400/image.jpg"
    private val first = checkNotNull(artworkKey(owner, url))
    private val data = StoredArtwork(byteArrayOf(23, 54, 23, 69), Long.MAX_VALUE)
    private val now = 1_000_000L

    /** Parse actual OkHttp directives without opening a connection. */
    private fun response(received: Long, vararg supplied: Pair<String, String>): StoredArtwork {
        val policy = Response.Builder().request(Request.Builder().url(url).build())
            .protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .apply { supplied.forEach { (key, value) -> addHeader(key, value) } }
            .build().artworkPolicy(received)
        return StoredArtwork(data.data, policy.expires, policy.offlineSince)
    }

    @Test fun onlySafeRemoteImagesCanBeCachedAndQueriesStayTransient() {
        assertTrue(first.persistent)
        assertTrue(first.id.matches(Regex("[a-f0-9]{64}")))
        assertNull(artworkKey("../../other", url))
        for (unsafe in listOf(
            "file:///example.jpg", "content://example/file.jpg", "http://kgimg.com/example.jpg",
            "https://kgimg.com.invalid/a.jpg", "https://notkgimg.com/a.jpg", "https://abc@kgimg.com/a.jpg",
            "https://kgimg.com:8000/a.jpg", "https://kgimg.com/%2E%2E/a.jpg", "https://kgimg.com/a.jpg#fragment",
            "https://gateway.kugou.com/v5/url", "https://kgimg.com/a%00.jpg", "https://kgimg.com/",
            "https://test.kgimg.com/media.mp3"
        )) {
            assertNull(unsafe, artworkKey(owner, unsafe))
            if (!unsafe.startsWith("content://")) assertEquals("", stableCover(unsafe))
        }
        val signed = checkNotNull(artworkKey(owner, "$url?expires=123&signature=example"))
        assertFalse(signed.persistent)
        val store = ArtworkStore(temp.root)
        assertFalse(store.put(signed, data, now) { true })
        assertNull(store.get(signed, now))
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun durableArtworkPreservesOnlyStableRemotePathsOrOriginalLocalReferences() {
        val local = "content://media/external/audio/albumart/5"
        val document = "content://example/document/a%2Fb?source=fixture"
        for (value in listOf("", local, document, url)) assertEquals(value, stableCover(value))
        for (value in listOf(
            "$url?auth=fixture", "$url#secret", "$url?", "$url%3Ftoken%3Dexample",
            "https://kgimg.com/auth/fixture/image.jpg",
            "https://guest:fixture@sample.kgimg.com/photo.jpg", "https://kgimg.com/path;auth=foo/image.jpg",
            "https://foreign.invalid/image.jpg", "data:image/jpeg;base64,example"
        )) assertEquals("", stableCover(value))
    }

    @Test fun signedPathSegmentsAndEscapesCannotBecomeReusableAddresses() {
        for (part in listOf(
            "sign-1", "accessToken", "ttl~expires", "prefix.authorization", "authKey",
            "access_key", "signature_id", "credential", "private.sig", "%2574oken", "A%2FB", "a//b"
        )) {
            val address = "https://sample.kgimg.com/$part/image.jpg"
            assertEquals(part, "", stableCover(address))
            assertFalse(part, checkNotNull(artworkKey(owner, address)).persistent)
        }
        assertEquals(url, stableCover(url))
    }

    @Test fun differentAccountsAndTheGuestCanNeverReadOrRemoveOneAnothersFiles() {
        val second = checkNotNull(artworkKey(other, url))
        val guest = checkNotNull(artworkKey("guest", url))
        val store = ArtworkStore(temp.root)
        assertTrue(store.put(first, data, now) { true })
        assertNull(store.get(second, now))
        assertNull(store.get(guest, now))
        val alternate = data.copy(data = byteArrayOf(50, 70))
        assertTrue(store.put(second, alternate, now) { true })
        assertTrue(store.put(guest, alternate, now) { true })
        val row = store.list(owner).single()
        assertFalse(store.remove(other, row))
        assertFalse(store.remove("guest", row))
        assertTrue(store.remove(owner, row))
        assertNull(store.get(first, now))
        assertArrayEquals(alternate.data, store.get(guest, now)?.data)
        assertArrayEquals(alternate.data, store.get(second, now)?.data)
    }

    @Test fun lossOfSessionOrFailedVerificationCannotReplaceAnExistingRecord() {
        val store = ArtworkStore(temp.root)
        assertTrue(store.put(first, data, now) { true })
        var guard = 0
        assertFalse(store.put(first, data.copy(data = byteArrayOf(127)), now) { ++guard == 1 })
        assertEquals(2, guard)
        assertFalse(store.put(first, data.copy(data = ByteArray(ARTWORK_LIMIT + 1)), now) { true })
        assertFalse(store.put(first, data.copy(expires = now), now) { true })
        assertArrayEquals(data.data, store.get(first, now)?.data)
        val actual = File(temp.root, owner).listFiles().orEmpty().single()
        assertEquals(first.id, actual.name)
        assertFalse(actual.readBytes().toString(Charsets.ISO_8859_1).contains("kgimg"))
    }

    @Test fun insufficientStagingSpacePreservesThePreviousCoverAndRetryCanReplaceIt() {
        var available = data.sizeOnDisk.toLong()
        val store = ArtworkStore(temp.root) { available }
        assertTrue(store.put(first, data, now) { true })
        val fresh = data.copy(data = data.data.reversedArray())
        val before = store.list(owner)
        available--
        assertThrows(ArtworkSpaceUnavailable::class.java) { store.put(first, fresh, now) { true } }
        assertEquals(before, store.list(owner))
        assertArrayEquals(data.data, store.get(first, now)?.data)
        assertEquals(listOf(first.id), File(temp.root, owner).list().orEmpty().toList())
        available++
        assertTrue(store.put(first, fresh, now) { true })
        assertArrayEquals(fresh.data, store.get(first, now)?.data)
    }

    @Test fun interruptedPublicationCleansTheStagingFileAndKeepsTheOldImage() {
        val store = ArtworkStore(temp.root)
        assertTrue(store.put(first, data, now) { true })
        var guard = 0
        assertThrows(IOException::class.java) {
            store.put(first, data.copy(data = byteArrayOf(8)), now) {
                if (++guard == 2) throw IOException("Synthetic interruption")
                true
            }
        }
        assertEquals(2, guard)
        assertArrayEquals(data.data, store.get(first, now)?.data)
        assertEquals(listOf(first.id), File(temp.root, owner).list().orEmpty().toList())
    }

    @Test fun restartReclaimsOnlyOwnedTemporaryRecordsWithRecognizableNamesAndHeaders() {
        val store = ArtworkStore(temp.root)
        assertTrue(store.put(first, data, now) { true })
        val folder = File(temp.root, owner)
        val header = File(folder, first.id).readBytes()
        val otherFile = File.createTempFile("image-", ".partial", temp.newFolder(other))
        val guestFile = File.createTempFile("image-", ".partial", temp.newFolder("guest"))
        val interrupted = listOf(0, 2, header.size).map { length ->
            File.createTempFile("image-", ".partial", folder).apply { writeBytes(header.copyOf(length)) }
        }
        val unrelated = File(folder, "image-123.partial").apply { writeText("unmanaged") }
        val unknown = File(folder, "image-draft.partial").apply { writeBytes(header) }
        val nested = File(folder, "image-456.partial").apply { assertTrue(mkdir()) }
        var checks = 0
        assertEquals(0, store.recover(owner) { ++checks == 1 })
        assertTrue(interrupted.all { it.exists() })
        assertEquals(3, store.recover(owner) { true })
        assertEquals(0, store.recover(owner) { true })
        assertTrue(interrupted.none { it.exists() })
        assertTrue(otherFile.exists() && guestFile.exists() && nested.isDirectory)
        assertArrayEquals(header, unknown.readBytes())
        assertEquals("unmanaged", unrelated.readText())
        assertArrayEquals(data.data, store.get(first, now)?.data)
    }

    @Test fun manualCleanupCanAlsoRemoveAnEmptyRecordWhenItsLeaseEnds() {
        val store = ArtworkStore(temp.root)
        val empty = File(temp.newFolder(owner), first.id)
        assertTrue(empty.createNewFile())
        assertNull(store.get(first, now))
        val rows = store.list(owner)
        assertTrue(removableArt(rows, setOf(first), 0).isEmpty())
        val selected = removableArt(rows, emptySet(), 0)
        assertTrue(store.remove(owner, selected.single()))
        assertFalse(empty.exists())
    }

    @Test fun replacementWithTheSameLengthAndTimestampDoesNotMatchAnOldConfirmation() {
        val store = ArtworkStore(temp.root)
        assertTrue(store.put(first, data, now) { true })
        val before = store.list(owner).single()
        val replacement = data.copy(data = data.data.reversedArray())
        assertTrue(store.put(first, replacement, now) { true })
        assertTrue(File(File(temp.root, owner), first.id).setLastModified(before.stamp))
        val after = store.list(owner).single()
        assertEquals(before.size, after.size)
        assertEquals(before.stamp, after.stamp)
        assertFalse(store.remove(owner, before))
        assertArrayEquals(replacement.data, store.get(first, now)?.data)
        assertTrue(store.remove(owner, after))
    }

    @Test fun staleSelectionCannotDeleteReplacementAndForeignFilesAreIgnored() {
        val store = ArtworkStore(temp.root)
        assertTrue(store.put(first, data, now) { true })
        val before = store.list(owner).single()
        val foreign = File(File(temp.root, owner), "original.jpg").apply { writeText("unmanaged") }
        assertTrue(store.put(first, data.copy(data = byteArrayOf(100)), now) { true })
        assertFalse(store.remove(owner, before))
        assertTrue(store.remove(owner, store.list(owner).single()))
        assertEquals("unmanaged", foreign.readText())
    }

    @Test fun expiredDamagedAndTruncatedRecordsAreCacheMisses() {
        val store = ArtworkStore(temp.root)
        assertTrue(store.put(first, data.copy(expires = now + 1), now) { true })
        assertNull(store.get(first, now + 1))
        val image = File(File(temp.root, owner), first.id)
        val bytes = image.readBytes()
        bytes[bytes.lastIndex] = 42
        image.writeBytes(bytes)
        assertNull(store.get(first, now))
        image.writeBytes(bytes.copyOf(8))
        assertNull(store.get(first, now))
        image.writeBytes(bytes.copyOf(51))
        assertNull(store.get(first, now, offline = true))
        assertTrue(store.put(first, data, now) { true })
        assertArrayEquals(data.data, store.get(first, now)?.data)
    }

    @Test fun onlyAnExpiredOfflineCandidateQueriesConnectivity() {
        val store = ArtworkStore(temp.root)
        var checks = 0
        fun read(at: Long, offline: Boolean = false): StoredArtwork? =
            store.get(first, at) { checks++; offline }
        assertNull(read(now))
        assertTrue(store.put(first, data.copy(expires = now + 1), now) { true })
        assertArrayEquals(data.data, read(now)?.data)
        assertNull(read(now + 1, offline = true))
        val permitted = data.copy(expires = now + 1, offlineSince = now)
        assertTrue(store.put(first, permitted, now) { true })
        assertArrayEquals(data.data, read(now)?.data)
        assertNull(read(now + ARTWORK_OFFLINE_MS, offline = true))
        assertEquals(0, checks)
        assertNull(read(now + 1))
        assertEquals(1, checks)
        assertArrayEquals(data.data, read(now + 2, offline = true)?.data)
        assertEquals(2, checks)
    }

    @Test fun policyHonorsExpiryAgeAndTheEarlierDeadline() {
        assertNull(cacheDeadline(now, false, -1, null, 0))
        assertFalse(response(now).reusable(now, offline = true))
        assertEquals(now + 10_000L, cacheDeadline(now, false, -1, now + 10_000L, 0))
        assertNull(cacheDeadline(now, true, -1, null, 0))
        assertNull(cacheDeadline(now, false, 0, null, 0))
        assertNull(cacheDeadline(now, false, 20, null, 21))
        assertNull(cacheDeadline(now, false, 1, now, 0))
        assertEquals(now + 2_000, cacheDeadline(now, false, 5, null, 3))
        assertEquals(now + 200, cacheDeadline(now, false, 5, now + 200, 3))
    }

    @Test fun alreadyStaleCdnImageSurvivesColdStartOnlyOfflineForSevenDaysFromReceipt() {
        val received = 3 * 86_400_000L
        val control = "Cache-Control" to "max-age=86400"
        val source = response(received, control, "Age" to "40000", "Date" to "Thu, 01 Jan 1970 00:00:00 GMT")
        assertEquals(0L, source.expires)
        assertEquals(received, source.offlineSince)
        assertEquals(source, response(received, control, "Age" to "2500000"))
        assertTrue(ArtworkStore(temp.root).put(first, source, received) { true })
        val cold = ArtworkStore(temp.root)
        val end = received + 7 * 86_400_000L
        assertNull(cold.get(first, received))
        assertNull(cold.get(first, received - 1, offline = true))
        assertArrayEquals(data.data, cold.get(first, received, offline = true)?.data)
        assertArrayEquals(data.data, cold.get(first, end - 1, offline = true)?.data)
        assertNull(cold.get(first, end - 1))
        assertNull(cold.get(first, end, offline = true))
        assertFalse(cold.put(first, source, end) { true })
    }

    @Test fun connectivityChangesCannotRenewFreshnessOrOverrideRevalidation() {
        val store = ArtworkStore(temp.root)
        val image = response(now, "Cache-Control" to "public, max-age=60", "Age" to "45")
        assertTrue(store.put(first, image, now) { true })
        assertArrayEquals(data.data, store.get(first, now + 14_999)?.data)
        assertNull(store.get(first, now + 15_000))
        assertArrayEquals(data.data, store.get(first, now + 15_000, offline = true)?.data)
        assertNull(store.get(first, now + 15_001))
        for (directive in listOf("must-revalidate", "Proxy-Revalidate", "must-understand")) {
            val restricted = response(now, "Cache-Control" to "max-age=1, $directive")
            assertTrue(store.put(first, restricted, now) { true })
            assertNotNull(store.get(first, now + 999))
            assertNull(store.get(first, now + 1000, offline = true))
            assertFalse(response(now, "Cache-Control" to "max-age=1, $directive", "Age" to "1")
                .reusable(now, offline = true))
        }
    }

    @Test fun forbiddenOrMalformedResponsesCannotGrantOfflineReuse() {
        val store = ArtworkStore(temp.root)
        for (restriction in listOf(
            "Cache-Control" to "no-cache", "Cache-Control" to "no-store", "Cache-Control" to "private",
            "Pragma" to "no-cache", "Age" to "bad", "Age" to "-5", "Expires" to "not-a-date",
            "Date" to "bad", "Set-Cookie" to "fixture", "Vary" to "*", "Vary" to "Accept-Encoding, Cookie",
            "Cache-Control" to "max-age=3600"
        )) {
            val source = response(now, "Cache-Control" to "public, max-age=86400", restriction)
            assertFalse(restriction.first, source.reusable(now, offline = true))
            assertFalse(store.put(first, source, now) { true })
        }
        for (rule in listOf("max-age=0", "max-age=bad", "must-revalidate")) {
            assertFalse(response(now, "Cache-Control" to rule).reusable(now, offline = true))
        }
        val eligible = response(now, "Cache-Control" to "max-age=60", "Age" to "90")
        val signed = checkNotNull(artworkKey(owner, "$url?token=fixture"))
        assertFalse(store.put(signed, eligible, now) { true })
        assertTrue(store.put(first, eligible, now) { true })
        assertTrue(store.invalidate(first))
        assertNull(store.get(first, now, offline = true))
    }

    @Test fun oldFormatNeverGetsAnOfflineExtensionAndV2ProtectsReceiptTime() {
        val store = ArtworkStore(temp.root)
        val image = File(temp.newFolder(owner), first.id)
        fun legacy(deadline: Long) = DataOutputStream(image.outputStream()).use {
            it.writeInt(0x424b4301)
            it.writeLong(deadline)
            it.write(MessageDigest.getInstance("SHA-256").digest(data.data))
            it.write(data.data)
        }
        legacy(Long.MAX_VALUE)
        assertNull(store.get(first, now, offline = true))
        legacy(now + 1)
        assertArrayEquals(data.data, store.get(first, now)?.data)
        assertNull(store.get(first, now + 1, offline = true))
        assertTrue(store.put(first, data.copy(expires = 0L, offlineSince = now), now) { true })
        val bytes = image.readBytes()
        assertEquals(2, bytes[3].toInt())
        bytes[19] = (bytes[19] + 1).toByte()
        image.writeBytes(bytes)
        assertNull(store.get(first, now + 10, offline = true))
    }

    @Test fun collidingStripesDoNotBlockTheSameVisibleBatch() {
        val leases = ArtworkLeases()
        val (one, two) = (1..65).map { checkNotNull(artworkKey(owner, "https://test.kgimg.com/$it.png")) }
            .groupBy { it.id.hashCode() and 63 }.values.first { it.size > 1 }
        val held = leases.acquire(one)
        assertNotSame(held, leases.acquire(two))
        assertSame(held, leases.acquire(one))
        leases.release(one)
        leases.release(two)
        leases.release(one)
        assertTrue(leases.protectedKeys().isEmpty())
        assertNotSame(held, leases.acquire(one))
        leases.release(one)
    }

    @Test fun simultaneousViewsAndPlayingResourcesSurvivePruningAndManualCleanup() {
        val keys = (0..3).map { checkNotNull(artworkKey(owner, "https://test.kgimg.com/$it.png")) }
        val records = keys.mapIndexed { index, id -> ArtworkEntry(id, 55L, index.toLong()) }
        val changes = mutableListOf<ArtworkKey>()
        val leases = ArtworkLeases { changes.add(it) }
        leases.acquire(keys[0])
        leases.acquire(keys[0])
        leases.release(keys[0])
        assertEquals(listOf(keys[0]), changes)
        val keep = leases.protectedKeys() + keys[2]
        assertEquals(listOf(records[1]), removableArt(records.reversed(), keep, 170))
        assertEquals(listOf(records[1], records[3]), removableArt(records, keep, 0))
        leases.release(keys[0])
        assertEquals(listOf(keys[0], keys[0]), changes)
        assertEquals(records, removableArt(records, leases.protectedKeys(), 0))
        val tracks = keys.indices.map { Track("test:$it", "示例", artwork = "https://test.kgimg.com/$it.png") }
        val playing = PlaybackState(queue = tracks, currentIndex = 0, pending = tracks[1], failed = tracks[2],
            upcoming = listOf(tracks[3]))
        val protectedKeys = playing.activeArtwork().mapNotNull { artworkKey(owner, it) }.toSet()
        assertTrue(removableArt(records, protectedKeys, 0).isEmpty())
    }
}

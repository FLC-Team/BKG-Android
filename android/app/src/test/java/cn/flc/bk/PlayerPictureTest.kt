package cn.flc.bk

import org.junit.Assert.*
import org.junit.Test

class PlayerPictureTest {
    private val red = "content://fixture/image/red"
    private val blue = "content://fixture/image/blue"
    private val empty = ImageGrant()
    private val held = hashSetOf<String>()
    private var deny = false
    private val access = object : ImageAccess {
        override fun held(document: String) = document in held
        override fun take(document: String) { assertTrue(held.add(document)) }
        override fun verify(document: String) {
            if (deny || !held(document)) throw SecurityException()
        }
        override fun release(document: String) { assertTrue(held.remove(document)) }
    }

    private fun change(source: ImageGrant, peer: ImageGrant, target: String?): ImageGrant {
        var next = empty
        updateBackgroundGrant(source, peer, target, true, access) { owned ->
            next = ImageGrant(target, owned)
            RestoreResult.SAVED
        }
        return next
    }

    @Test fun mainAndPlayerKeepOneGrantUntilBothReferencesAreRemoved() {
        val main = change(empty, empty, red)
        val player = change(empty, main, red)
        assertTrue(main.owned && player.owned)
        val updated = change(main, player, blue)
        assertEquals(setOf(red, blue), held)
        change(player, updated, null)
        assertEquals(setOf(blue), held)
        change(updated, empty, null)
        assertTrue(held.isEmpty())
    }

    @Test fun neverReleaseAnUnrelatedGrantEvenIfBothBackgroundsUseIt() {
        held.add(red)
        val player = change(empty, empty, red)
        val main = change(empty, player, red)
        assertFalse(main.owned || player.owned)
        change(player, main, null)
        change(main, empty, null)
        assertEquals(setOf(red), held)
    }

    @Test fun failedReadOrCommitKeepsOldImageAndReturnsOnlyNewPermission() {
        val player = change(empty, empty, red)
        deny = true
        assertThrows(SecurityException::class.java) { change(player, empty, blue) }
        assertEquals(setOf(red), held)
        deny = false
        for (result in listOf(RestoreResult.REVERTED, RestoreResult.INCOMPLETE)) {
            assertEquals(result, updateBackgroundGrant(player, empty, blue, true, access) { result })
            assertEquals(if (result == RestoreResult.REVERTED) setOf(red) else setOf(red, blue), held)
        }
    }

    @Test fun noLocalDocumentIsImportedFromAnExternalAddressOrBackup() {
        assertThrows(IllegalArgumentException::class.java) { PlayerPicture(null, true) }
        for (bad in listOf("", "file:///private", "http://example.invalid/image", "content://host")) {
            assertThrows(IllegalArgumentException::class.java) { PlayerPicture(bad) }
        }
        val backup = DevicePreferences(playerBackground = "custom").encode()
        assertFalse(backup.contains("playerPicture") || backup.contains("independent") || backup.contains("content://"))
    }
}

package cn.flc.bk

import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.CollectionInfo

class AccountActionsTest {
    private val alice = ProfileFields("示例", "原签名", "2", "2000-02-29")
    private val singer = CollectionInfo("43", "歌手", "")

    private inner class Server : AccountActionsPort {
        var active = true
        var original = alice
        val messages = mutableListOf<String>()
        var changes = 0
        var writeCount = 0
        var followCount = 0
        var writesForbidden = false
        var available = true
        var cards = listOf<CollectionInfo>()
        var onWrite: suspend (ProfilePatch) -> Unit = { original = it.applyTo(original) }
        var onFollow: suspend (Boolean) -> Unit = { cards = if (it) listOf(singer) else emptyList() }
        val receipts = mutableMapOf<ChangeArea, AccountReceipt?>()
        fun actions() = AccountActions(this, { messages.add(it) }, { changes++ })
        override fun current() = active
        override suspend fun fields() = if (available) original else throw IOException()
        override suspend fun receipt(area: ChangeArea) = receipts[area]
        override suspend fun store(area: ChangeArea, receipt: AccountReceipt?) {
            if (writesForbidden) throw IOException()
            receipts[area] = receipt
        }
        override suspend fun save(patch: ProfilePatch) {
            assertNotNull(receipt(ChangeArea.PROFILE))
            writeCount++
            onWrite(patch)
        }
        override suspend fun artists() = if (available) cards else throw IOException()
        override suspend fun follow(id: String, selected: Boolean) {
            assertEquals(singer.id, id)
            assertNotNull(receipt(ChangeArea.FOLLOW))
            followCount++
            onFollow(selected)
        }
    }

    @Test fun distinguishUnchangedEmptyAndInvalidDates() {
        assertEquals(ProfilePatch(signature = "", birthday = ""), alice.copy(signature = "", birthday = "").diff(alice))
        assertEquals(ProfilePatch(nickname = "新名"), alice.copy(nickname = " 新名 ").diff(alice))
        assertNull(ProfilePatch(birthday = "2000-02-29").error())
        assertNull(ProfilePatch(birthday = "").error())
        assertNotNull(ProfilePatch(birthday = "2023-02-29").error())
        assertNotNull(ProfilePatch(birthday = "2026-2-3").error())
        assertNotNull(ProfilePatch(nickname = " ").error())
        assertNotNull(ProfilePatch(nickname = "歌".repeat(51)).error())
        assertNotNull(ProfilePatch(sex = "9").error())
        assertNotNull(ProfilePatch(signature = "歌".repeat(201)).error())
    }

    @Test fun receiptsCarryNoDraftAndAreUniqueAndStrict() {
        val proof = AccountReceipt(ChangeArea.PROFILE)
        assertEquals(proof, AccountReceipt.decode(proof.encode()))
        assertFalse(proof.encode().contains(alice.nickname))
        assertNotEquals(proof, AccountReceipt(ChangeArea.PROFILE))
        assertThrows(IllegalArgumentException::class.java) { AccountReceipt(ChangeArea.FOLLOW, "0") }
        assertThrows(IllegalArgumentException::class.java) { AccountReceipt.decode(proof.encode() + "|private") }
    }

    @Test fun concurrentIndependentChangePreservedAndOnlyEditedFieldsSent() = runBlocking {
        val server = Server()
        val form = server.actions()
        form.loadProfile()
        form.edit(alice.copy(nickname = " 新名 "))
        server.original = alice.copy(signature = "别处更新")
        server.onWrite = { patch ->
            assertEquals(ProfilePatch(nickname = "新名"), patch)
            server.original = patch.applyTo(server.original)
        }
        form.saveProfile()
        assertEquals(alice.copy(nickname = "新名", signature = "别处更新"), form.profile)
        assertFalse(form.changed)
        assertNull(form.pendingProfile)
    }

    @Test fun concurrentEditIsShownBeforeAnotherAttempt() = runBlocking {
        val server = Server()
        val form = server.actions()
        form.loadProfile()
        form.edit(alice.copy(signature = "草稿"))
        server.original = alice.copy(signature = "别处更新")
        form.saveProfile()
        assertEquals(0, server.writeCount)
        assertEquals("别处更新", form.profile?.signature)
        assertEquals("草稿", form.draft?.signature)
        assertNotNull(form.profileProblem)
        assertTrue(form.conflict)
        form.loadProfile()
        form.saveProfile()
        assertEquals(0, server.writeCount)
        form.resolveConflict(true)
        form.saveProfile()
        assertEquals(1, server.writeCount)
    }

    @Test fun interruptedSaveReadsBackOnceAndDoesNotWriteAgain() = runBlocking {
        val server = Server()
        val form = server.actions()
        form.loadProfile()
        form.edit(alice.copy(birthday = "", signature = ""))
        server.onWrite = { server.original = it.applyTo(server.original); throw IOException() }
        form.saveProfile()
        assertNull(form.pendingProfile)
        assertEquals("", form.profile?.birthday)
        form.saveProfile()
        assertEquals(1, server.writeCount)
    }

    @Test fun missingFieldsCannotConfirmExplicitClear() = runBlocking {
        val server = Server()
        val form = server.actions()
        form.loadProfile()
        form.edit(alice.copy(birthday = ""))
        server.onWrite = { server.original = alice.copy(birthday = "", birthdayKnown = false) }
        form.saveProfile()
        assertTrue(form.canAccept(checkNotNull(form.pendingProfile)))
        form.saveProfile()
        assertEquals(1, server.writeCount)
        server.original = alice.copy(birthday = "")
        form.loadProfile()
        assertNull(form.pendingProfile)
    }

    @Test fun rejectionLeavesDraftButNoReceiptAndLowStoragePreventsDispatch() = runBlocking {
        val server = Server()
        val form = server.actions()
        form.loadProfile()
        form.edit(alice.copy(sex = "1"))
        server.writesForbidden = true
        form.saveProfile()
        assertEquals(0, server.writeCount)
        server.writesForbidden = false
        server.onWrite = { throw DefiniteRejection("提交失败") }
        form.saveProfile()
        assertNull(form.pendingProfile)
        assertEquals("1", form.draft?.sex)
        assertEquals("2", form.profile?.sex)
    }

    @Test fun loginSwitchLeavesReceiptAndNoPublishedResult() = runBlocking {
        val server = Server()
        val form = server.actions()
        form.loadProfile()
        form.edit(alice.copy(nickname = "新名"))
        server.onWrite = { server.active = false }
        try { form.saveProfile(); fail() } catch (_: CancellationException) { /* expected */ }
        assertEquals(alice, form.profile)
        server.active = true
        val recovered = server.actions()
        recovered.restore()
        val receipt = checkNotNull(recovered.pendingProfile)
        assertFalse(recovered.canAccept(receipt))
        recovered.loadProfile()
        assertEquals(alice, recovered.draft)
        assertTrue(recovered.canAccept(receipt))
        recovered.accept(receipt)
        assertEquals(1, server.writeCount)
    }

    @Test fun followAfterTimeoutUsesOnlyConfirmedListAndNoReplay() = runBlocking {
        val server = Server()
        val ui = server.actions()
        ui.loadArtists()
        server.onFollow = { server.cards = listOf(singer); server.available = false; throw IOException() }
        ui.changeFollow(singer.id, true)
        assertTrue(ui.followed.cards.isEmpty())
        assertNotNull(ui.pendingFollow)
        server.available = true
        val reopened = server.actions()
        reopened.restore()
        reopened.loadArtists()
        assertNull(reopened.pendingFollow)
        assertEquals(singer, reopened.followed.cards.single())
        assertEquals(1, server.changes)
        server.onFollow = { server.cards = emptyList() }
        reopened.changeFollow(singer.id, false)
        assertTrue(reopened.followed.cards.isEmpty())
        assertEquals(2, server.followCount)
    }

    @Test fun conflictingFollowCannotBeAcknowledgedByAnotherAttempt() = runBlocking {
        val server = Server()
        val ui = server.actions()
        ui.loadArtists()
        server.onFollow = { throw IOException() }
        ui.changeFollow("43", true)
        val old = checkNotNull(ui.pendingFollow)
        assertTrue(ui.canAccept(old))
        server.available = false
        ui.loadArtists()
        assertFalse(ui.canAccept(old))
        server.available = true
        ui.loadArtists()
        assertTrue(ui.canAccept(old))
        val other = server.actions()
        other.loadArtists()
        other.accept(old)
        other.changeFollow("43", true)
        val next = checkNotNull(other.pendingFollow)
        assertNotEquals(old, next)
        ui.accept(old)
        assertEquals(next, server.receipt(ChangeArea.FOLLOW))
        assertFalse(ui.canAccept(next))
    }

    @Test fun doubleTapsAndUnexpectedArtistResultsDoNotSendTwice() = runBlocking {
        val server = Server()
        val ui = server.actions()
        ui.loadArtists()
        val gate = CompletableDeferred<Unit>()
        server.onFollow = { gate.await(); server.cards = listOf(singer, singer) }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { ui.changeFollow("43", true) }
        ui.changeFollow("43", true)
        gate.complete(Unit)
        first.join()
        assertEquals(1, server.followCount)
        assertNotNull(ui.pendingFollow)
        assertFalse(ui.canAccept(checkNotNull(ui.pendingFollow)))
        assertEquals(0, server.changes)
    }
}

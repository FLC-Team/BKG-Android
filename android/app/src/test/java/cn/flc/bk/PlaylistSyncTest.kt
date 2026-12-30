package cn.flc.bk

import cn.flc.bk.player.Track
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import uniffi.bk_core.AccountPlaylist
import uniffi.bk_core.CollectionInfo

class PlaylistSyncTest {
    private fun list(
        id: String = "7", kind: String = "created", account: String = "21",
        title: String = "测试歌单", candidate: Boolean = kind == "favorite"
    ) = AccountPlaylist(
        account, id, if (kind == "collected") "77" else account, "global-$id", title, "",
        kind, candidate, kind == "created" || kind == "favorite", !candidate && kind != "unknown"
    )

    private fun song(n: Int, fileId: String = n.toString()): Track {
        val hash = n.toString(16).padStart(32, '0')
        return Track("kg:$hash:$n:8", "测试歌曲 $n", artist = "测试歌手", hash = hash,
            albumId = "8", audioId = n.toString(), fileId = fileId).asPlaylistRow()
    }

    private val personal = list()
    private val hearts = list("8", "favorite", title = "我喜欢")
    private val addition = PlaylistChange.Edit(personal, listOf(song(1)), remove = false)
    private val source = CollectionInfo("origin", "公开歌单", "", "77", "14", "origin")
    private val copy = list("42", "collected").copy(
        globalId = "origin", copyGlobalId = "account-copy", copySourceListId = "14"
    )

    /** Fake server, persisted receipts and display snapshots are separate to simulate process death. */
    private class Port(var lists: List<AccountPlaylist>) : PlaylistPort {
        override val userId = "21"
        var active = true
        var offline = false
        var rejectJournal = false
        var rejectClear = false
        var rejectPublish = false
        var onPublish: () -> Unit = {}
        var onJournalRead: () -> Unit = {}
        var onCacheRead: () -> Unit = {}
        var bound = ""
        var receipt: String? = null
        var cached = emptyList<Track>()
        val contents = mutableMapOf<String, List<Track>>()
        val published = mutableListOf<Pair<AccountPlaylist, List<Track>>>()
        val visits = mutableListOf<Boolean>()
        val dropped = mutableListOf<String>()
        val changes = mutableListOf<Pair<String, List<Track>?>>()
        val events = mutableListOf<String>()
        val sent = mutableListOf<PlaylistChange>()
        val notices = mutableListOf<String>()
        var resolve: (CollectionInfo) -> CollectionInfo = { it }
        override suspend fun source(card: CollectionInfo) = resolve(card)
        var publicRows: () -> List<Track> = { emptyList() }
        override suspend fun sourceSongs(id: String): List<Track> {
            events.add("public-$id")
            return publicRows()
        }
        var onSend: suspend (PlaylistChange) -> String = { error("未配置测试写入") }

        fun sync() = PlaylistSync(this, { notices.add(it) }, { id, tracks -> changes.add(id to tracks) })
        override fun current() = active
        override suspend fun binding() = bound
        override suspend fun bind(id: String) { bound = id }
        override suspend fun journal(): PlaylistCheck? {
            onJournalRead()
            return receipt?.let { PlaylistCheck.decode(it) }
        }
        override suspend fun journal(check: PlaylistCheck?) {
            if (rejectJournal || check == null && rejectClear) throw IOException("storage")
            receipt = check?.encode()
            events.add(if (check == null) "clear" else "record")
        }
        override suspend fun cachedHearts(): List<Track> {
            onCacheRead()
            return cached
        }
        override suspend fun directory(binding: String): List<AccountPlaylist> {
            events.add("directory")
            if (offline) throw IOException("offline")
            return lists.map {
                if (it.listId == binding && it.favoriteCandidate) it.copy(kind = "favorite", canDelete = false)
                else it
            }
        }
        override suspend fun songs(id: String): List<Track> {
            events.add("read-$id")
            if (offline) throw IOException("offline")
            return contents[id].orEmpty()
        }
        override suspend fun publish(list: AccountPlaylist, tracks: List<Track>, visited: Boolean) {
            visits.add(visited)
            onPublish()
            if (rejectPublish) throw IOException("storage")
            published.add(list to tracks)
            if (list.kind == "favorite") cached = tracks
        }
        override suspend fun drop(id: String) { dropped.add(id) }
        override suspend fun send(change: PlaylistChange): String {
            assertNotNull("A recovery check must be durable before a write", receipt)
            events.add("send")
            sent.add(change)
            return onSend(change)
        }

        fun applySongs(change: PlaylistChange) {
            val edit = change as PlaylistChange.Edit
            val id = edit.target.listId
            val before = contents[id].orEmpty()
            contents[id] = if (edit.remove) {
                val removed = edit.tracks.map { it.fileId }.toSet()
                before.filterNot { it.fileId in removed }
            } else before + edit.tracks
        }
    }

    private suspend fun cancelled(block: suspend () -> Unit) {
        try {
            block()
            fail("A stale login was accepted")
        } catch (_: CancellationException) {
            // Expected when the activity dies or the active account changes.
        }
    }

    @Test fun offlineRefreshUsesCacheButRequiresAnExplicitSuccessfulReadToEdit() = runBlocking {
        val port = Port(listOf(hearts))
        port.cached = listOf(song(3))
        port.contents["8"] = listOf(song(9))
        port.offline = true
        val sync = port.sync()
        sync.refresh()
        assertEquals(port.cached, sync.state.hearts)
        assertFalse(sync.state.verified)
        assertFalse(sync.state.editable)
        assertNotNull(sync.state.message)
        port.offline = false
        sync.refresh()
        assertTrue(sync.state.verified)
        assertTrue(sync.state.editable)
        assertTrue(sync.state.contains(song(9, "123")))
        assertFalse(sync.state.contains(song(3)))
        port.offline = true
        sync.refresh()
        assertEquals(listOf(song(9)), sync.state.hearts)
        assertFalse(sync.state.editable)
        assertTrue(port.sent.isEmpty())
    }

    @Test fun unreadableReceiptKeepsColdFavoritesVisibleAndBlocksAllChanges() = runBlocking {
        val proof = addition.prepare(listOf(personal))
        for (broken in listOf("{", proof.encode().dropLast(1), org.json.JSONObject(proof.encode())
                .put("version", 2).toString())) {
            val port = Port(listOf(hearts, personal))
            port.cached = listOf(song(3))
            port.receipt = broken
            var restores = 0
            port.onCacheRead = { restores++ }
            val sync = port.sync()
            sync.refresh()
            assertEquals(port.cached, sync.state.hearts)
            assertTrue(sync.state.contains(song(3)))
            assertNull(sync.state.heartId)
            assertFalse(sync.state.loaded)
            assertFalse(sync.state.verified)
            assertFalse(sync.state.editable)
            assertTrue(checkNotNull(sync.state.message).contains("刷新"))
            sync.refresh(hearts.listId)
            sync.edit(addition)
            sync.acknowledge()
            assertEquals(1, restores)
            assertEquals(broken, port.receipt)
            assertEquals("", port.bound)
            assertTrue(port.events.isEmpty())
            assertTrue(port.sent.isEmpty())
            assertFalse(sync.state.inspected)
            assertFalse(sync.state.busy)
        }
    }

    @Test fun receiptReadRetryReconcilesOnlyByReadingAndNeverLeaksTheFailureText() = runBlocking {
        val proof = addition.prepare(listOf(personal))
        val port = Port(listOf(hearts, personal))
        port.receipt = proof.encode()
        port.cached = listOf(song(3))
        port.contents[personal.listId] = listOf(song(1))
        port.contents[hearts.listId] = listOf(song(9))
        port.onJournalRead = { error("私有样本内容") }
        val sync = port.sync()
        sync.refresh()
        assertEquals(listOf(song(3)), sync.state.hearts)
        assertEquals(proof.encode(), port.receipt)
        assertTrue(port.notices.none { "私有样本内容" in it })
        assertFalse("私有样本内容" in checkNotNull(sync.state.message))
        assertTrue(port.events.isEmpty())
        port.onJournalRead = {}
        sync.refresh()
        assertTrue(sync.state.verified)
        assertTrue(sync.state.editable)
        assertEquals(listOf(song(9)), sync.state.hearts)
        assertNull(sync.state.message)
        assertNull(port.receipt)
        assertEquals(listOf("directory", "read-7", "clear", "read-8"), port.events)
        assertTrue(port.sent.isEmpty())
    }

    @Test fun damagedReceiptAfterInspectionCannotBeDismissedOrUsedForEdits() = runBlocking {
        val port = Port(listOf(personal, hearts))
        val proof = addition.prepare(listOf(personal))
        port.receipt = proof.encode()
        port.contents[hearts.listId] = listOf(song(9))
        val sync = port.sync()
        sync.refresh()
        assertTrue(sync.state.inspected)
        assertTrue(sync.state.verified)
        port.events.clear()
        port.receipt = "{"
        port.cached = listOf(song(3))
        sync.acknowledge()
        assertEquals(proof, sync.state.pending)
        assertFalse(sync.state.inspected)
        assertFalse(sync.state.verified)
        assertFalse(sync.state.editable)
        assertEquals(listOf(song(9)), sync.state.hearts)
        sync.edit(addition)
        assertEquals("{", port.receipt)
        assertTrue(port.events.isEmpty())
        assertTrue(port.sent.isEmpty())
    }

    @Test fun cancellationAndLoginChangesStopFallbackBeforeItCanPublish() = runBlocking {
        val port = Port(listOf(hearts))
        port.receipt = "{"
        port.cached = listOf(song(3))
        var reads = 0
        port.onCacheRead = { reads++ }
        port.onJournalRead = { throw CancellationException("cancel") }
        val sync = port.sync()
        cancelled { sync.refresh() }
        assertEquals(0, reads)
        port.onJournalRead = { port.active = false }
        cancelled { sync.refresh() }
        assertEquals(0, reads)
        port.active = true
        port.onJournalRead = {}
        port.onCacheRead = { port.active = false; reads++ }
        cancelled { sync.refresh() }
        assertEquals(1, reads)
        assertTrue(sync.state.hearts.isEmpty())
        assertFalse(sync.state.busy)
        assertTrue(port.notices.isEmpty())
        assertTrue(port.events.isEmpty())
        assertEquals("{", port.receipt)
    }

    @Test fun reconnectWithTheSameFavoriteIdWaitsForConfirmedSongsBeforeReusingSeeds() = runBlocking {
        val port = Port(listOf(hearts))
        val old = listOf(song(3))
        val replacement = listOf(song(9))
        port.contents[hearts.listId] = old
        val sync = port.sync()
        sync.refresh()
        assertTrue(sync.state.verified)

        port.offline = true
        sync.refresh()
        assertFalse(sync.state.verified)
        port.offline = false
        port.contents[hearts.listId] = replacement
        var attempts = 0
        port.onPublish = {
            attempts++
            assertEquals(hearts, sync.state.favorite)
            assertTrue(sync.state.loaded)
            assertTrue(sync.state.busy)
            assertFalse(sync.state.verified)
            assertFalse(sync.state.editable)
            assertEquals(old, sync.state.hearts)
            assertTrue(sync.state.contains(old.single()))
            assertFalse(sync.state.contains(replacement.single()))
        }
        port.rejectPublish = true
        sync.refresh()
        assertFalse(sync.state.verified)
        assertEquals(old, port.cached)
        port.rejectPublish = false
        sync.refresh()
        assertEquals(2, attempts)
        assertTrue(sync.state.verified)
        assertTrue(sync.state.editable)
        assertEquals(replacement, sync.state.hearts)
        assertEquals(replacement, port.cached)
        assertFalse(sync.state.contains(old.single()))
        assertTrue(port.sent.isEmpty())
    }

    @Test fun healthyRefreshKeepsPreviouslyVerifiedSeedsUntilReplacementIsPublished() = runBlocking {
        val port = Port(listOf(hearts))
        val original = listOf(song(3))
        port.contents[hearts.listId] = original
        val sync = port.sync()
        sync.refresh()
        port.contents[hearts.listId] = emptyList()
        port.onPublish = {
            assertTrue(sync.state.verified)
            assertFalse(sync.state.editable)
            assertEquals(original, sync.state.hearts)
        }
        sync.refresh()
        assertTrue(sync.state.verified)
        assertTrue(sync.state.hearts.isEmpty())
        assertFalse(sync.state.contains(original.single()))
    }

    @Test fun unknownWriteSurvivesRestartAndRepeatedReadFailuresWithoutReplay() = runBlocking {
        val port = Port(listOf(personal))
        port.onSend = {
            port.applySongs(it)
            port.offline = true
            throw IOException("connection closed")
        }
        val first = port.sync()
        first.refresh()
        first.edit(addition)
        val receipt = checkNotNull(port.receipt)
        assertFalse(receipt.contains("测试歌曲"))
        assertFalse(receipt.contains("测试歌手"))
        assertEquals(ChangeType.ADD, first.state.pending?.type)
        assertFalse(first.state.editable)
        val restored = port.sync()
        repeat(2) { restored.refresh() }
        restored.acknowledge()
        assertEquals(receipt, port.receipt)
        assertFalse(restored.state.inspected)
        port.offline = false
        restored.refresh()
        assertNull(port.receipt)
        assertNull(restored.state.pending)
        assertEquals(personal to listOf(song(1)), port.published.single())
        assertEquals(listOf(false), port.visits)
        assertEquals(listOf(addition), port.sent)
        assertTrue(port.events.indexOf("record") < port.events.indexOf("send"))
        assertTrue(port.events.indexOf("send") < port.events.indexOf("clear"))
    }

    @Test fun cancellationAfterServerCommitRecoversByReadingTheNewListOnly() = runBlocking {
        val port = Port(listOf(personal))
        val original = port.sync()
        original.refresh()
        val request = PlaylistChange.Create("PRIVATE_NAME", true)
        port.onSend = {
            port.lists = port.lists + list("42", title = request.name)
            throw CancellationException("Interrupted after commit")
        }
        cancelled { original.edit(request) }
        assertFalse(original.state.busy)
        assertFalse(checkNotNull(port.receipt).contains(request.name))
        val restarted = port.sync()
        restarted.refresh()
        assertNull(port.receipt)
        assertEquals(listOf("7", "42"), restarted.state.lists.map { it.listId })
        assertEquals(listOf(request), port.sent)
    }

    @Test fun mismatchRetainsProofUntilAReadAndExplicitAcknowledgement() = runBlocking {
        val port = Port(listOf(personal))
        val sync = port.sync()
        sync.refresh()
        port.onSend = { throw IOException("unknown") }
        sync.edit(addition)
        assertTrue(sync.state.inspected)
        assertFalse(sync.state.editable)
        val original = checkNotNull(port.receipt)
        assertEquals(emptyList<Track>(), port.published.single().second)
        val fresh = port.sync()
        fresh.acknowledge()
        assertEquals(original, port.receipt)
        fresh.refresh()
        assertTrue(fresh.state.inspected)
        fresh.acknowledge()
        assertNull(port.receipt)
        assertTrue(fresh.state.editable)
        assertEquals(1, port.sent.size)
    }

    @Test fun staleAcknowledgementCannotDiscardANewerUninspectedOperation() = runBlocking {
        verifyStaleAcknowledgement(addition.copy(tracks = listOf(song(2))))
    }

    @Test fun staleAcknowledgementCannotDiscardAnExplicitRetryOfTheSameSong() = runBlocking {
        verifyStaleAcknowledgement(addition)
    }

    private suspend fun verifyStaleAcknowledgement(next: PlaylistChange.Edit) {
        val port = Port(listOf(personal))
        val firstScreen = port.sync()
        firstScreen.refresh()
        port.onSend = { throw IOException("no response") }
        firstScreen.edit(addition)
        assertTrue(firstScreen.state.inspected)
        assertNotNull(port.receipt)

        val secondScreen = port.sync()
        secondScreen.refresh()
        secondScreen.acknowledge()
        assertNull(port.receipt)
        port.onSend = { port.offline = true; throw IOException("disconnected") }
        secondScreen.edit(next)
        val newerReceipt = checkNotNull(port.receipt)
        firstScreen.acknowledge()
        assertEquals(newerReceipt, port.receipt)
        assertFalse(firstScreen.state.inspected)
        assertEquals(2, port.sent.size)
    }

    @Test fun persistenceFailuresBlockUnsafeWritesAndRetainUnconfirmedResults() = runBlocking {
        val port = Port(listOf(personal))
        val sync = port.sync()
        sync.refresh()
        port.rejectJournal = true
        sync.edit(addition)
        assertTrue(port.sent.isEmpty())
        assertFalse(sync.state.editable)
        port.rejectJournal = false
        sync.refresh()
        port.onSend = { port.applySongs(it); "" }
        port.rejectPublish = true
        sync.edit(addition)
        val receipt = checkNotNull(port.receipt)
        assertTrue(port.changes.isEmpty())
        port.rejectPublish = false
        port.rejectClear = true
        sync.refresh()
        assertEquals(receipt, port.receipt)
        assertFalse(sync.state.editable)
        port.rejectClear = false
        sync.refresh()
        assertNull(port.receipt)
        assertEquals(1, port.sent.size)
    }

    @Test fun definiteRejectionClearsOnlyTheJournalAndNeverRetriesTheWrite() = runBlocking {
        val port = Port(listOf(personal))
        val sync = port.sync()
        sync.refresh()
        port.onSend = { throw DefiniteRejection("服务器拒绝写入") }
        sync.edit(addition)
        assertNull(port.receipt)
        assertFalse(sync.state.editable)
        assertTrue(port.published.isEmpty())
        sync.refresh()
        assertTrue(sync.state.editable)
        assertEquals(listOf(addition), port.sent)
    }

    @Test fun openingDuringAnEditCountsAsAVisitEvenIfItArrivesDuringPublication() = runBlocking {
        for (late in listOf(false, true)) {
            val port = Port(listOf(personal))
            var waiting = false
            var displayed = 0
            val sync = PlaylistSync(port, {}, { _, _ -> displayed++ }) { waiting && it == personal.listId }
            sync.refresh()
            port.onSend = {
                port.applySongs(it)
                waiting = !late
                ""
            }
            port.onPublish = { waiting = true }
            sync.edit(addition)
            assertEquals(if (late) listOf(false, true) else listOf(true), port.visits)
            assertEquals(1, displayed)
            assertEquals(listOf(addition), port.sent)
            assertEquals(2, port.events.count { it == "read-${personal.listId}" })
        }
    }

    @Test fun repeatedTapIsDroppedAndAnOpenWaitsForTheConfirmedList() = runBlocking {
        val port = Port(listOf(personal))
        val sync = port.sync()
        sync.refresh()
        val barrier = CompletableDeferred<Unit>()
        port.onSend = { barrier.await(); port.applySongs(it); "" }
        val writing = launch(start = CoroutineStart.UNDISPATCHED) { sync.edit(addition) }
        try {
            assertTrue(sync.state.busy)
            sync.edit(addition)
            val open = async(start = CoroutineStart.UNDISPATCHED) { sync.open(personal.listId) }
            assertFalse(open.isCompleted)
            barrier.complete(Unit)
            writing.join()
            assertEquals(listOf(song(1)), open.await())
            assertEquals(listOf(false, true), port.visits)
            assertEquals(listOf(addition), port.sent)
            assertFalse(sync.state.busy)
        } finally {
            barrier.complete(Unit)
        }
    }

    @Test fun staleFavoriteCannotReplaceAnotherAccountsPinnedCacheWhenIdsCoincide() = runBlocking {
        val port = Port(listOf(personal, hearts))
        port.contents["8"] = listOf(song(11))
        port.contents["7"] = listOf(song(5))
        val sync = port.sync()
        sync.refresh()
        val baseline = port.published.toList()
        val priorChanges = port.changes.toList()
        val foreign = list("7", "favorite", account = "22")
        sync.edit(addition.copy(target = foreign))
        assertTrue(port.sent.isEmpty())
        assertNull(port.receipt)
        assertEquals(listOf(song(11)), port.cached)
        assertEquals(baseline, port.published)
        assertEquals(priorChanges, port.changes)
        assertEquals("8", sync.state.heartId)
    }

    @Test fun replacingTheLoginDuringSendCannotPublishOrClearTheOldReceipt() = runBlocking {
        val port = Port(listOf(personal))
        val sync = port.sync()
        sync.refresh()
        port.onSend = {
            port.applySongs(it)
            port.active = false
            ""
        }
        cancelled { sync.edit(addition) }
        assertNotNull(port.receipt)
        assertTrue(port.published.isEmpty())
        assertTrue(port.changes.isEmpty())
        cancelled { sync.open("7") }
        assertFalse(sync.state.busy)
        port.active = true
        val replacement = port.sync()
        replacement.refresh()
        assertNull(port.receipt)
        assertEquals(listOf(addition), port.sent)
    }

    @Test fun refusesMixedAccountAndDuplicateDirectoriesBeforeBindingOrMutation() = runBlocking {
        for (invalid in listOf(personal.copy(accountId = "22"), personal.copy(listId = "8"))) {
            val port = Port(listOf(hearts, invalid))
            val sync = port.sync()
            sync.refresh()
            assertFalse(sync.state.loaded)
            assertTrue(sync.state.lists.isEmpty())
            assertTrue(port.published.isEmpty())
            assertTrue(port.sent.isEmpty())
        }
    }

    @Test fun manualBindingRequiresACurrentCandidateAndPersistsAcrossRefresh() = runBlocking {
        val one = list("2", candidate = true)
        val two = list("3", candidate = true)
        val port = Port(listOf(one, two, personal))
        port.contents["3"] = listOf(song(4))
        val sync = port.sync()
        sync.refresh()
        assertNull(sync.state.favorite)
        sync.refresh("7")
        assertEquals("", port.bound)
        sync.refresh()
        port.lists = listOf(one, personal)
        sync.refresh("3")
        assertEquals("", port.bound)
        port.lists = listOf(one, two, personal)
        sync.refresh()
        sync.refresh("3")
        assertEquals("3", port.bound)
        assertTrue(sync.state.verified)
        assertEquals(listOf(song(4)), sync.state.hearts)
        val restarted = port.sync()
        restarted.refresh()
        assertTrue(restarted.state.verified)
        assertEquals("3", restarted.state.heartId)
        assertTrue(port.sent.isEmpty())
    }

    @Test fun addAndRemove1001PreserveBatchOrderAndPublishTheFinalEmptyList() = runBlocking {
        val port = Port(listOf(personal))
        val sync = port.sync()
        sync.refresh()
        val all = (1..1001).map { song(it) }
        port.onSend = { port.applySongs(it); "" }
        sync.edit(addition.copy(tracks = all + all.first()))
        assertEquals(all, port.contents["7"])
        assertEquals(all, port.published.last().second)
        sync.edit(addition.copy(tracks = all, remove = true))
        val sent = port.sent.map { it as PlaylistChange.Edit }
        assertEquals(listOf(1000, 1, 1000, 1), sent.map { it.tracks.size })
        assertEquals(all, sent.take(2).flatMap { it.tracks })
        assertEquals(all, sent.drop(2).flatMap { it.tracks })
        assertTrue(port.published.last().second.isEmpty())
        assertEquals(4, port.events.count { it == "clear" })
        assertNull(port.receipt)
    }

    @Test fun transportUncertaintyStopsLaterBatchesAndExplicitRetrySkipsConfirmedRows() = runBlocking {
        val port = Port(listOf(personal))
        val sync = port.sync()
        sync.refresh()
        val change = addition.copy(tracks = (1..1001).map { song(it) })
        port.onSend = {
            port.applySongs(it)
            throw IOException("reply lost")
        }
        sync.edit(change)
        assertEquals(1000, port.contents.getValue("7").size)
        assertEquals(1, port.sent.size)
        assertNull(port.receipt)
        port.onSend = { port.applySongs(it); "" }
        sync.edit(change)
        assertEquals(listOf(song(1001)), (port.sent.last() as PlaylistChange.Edit).tracks)
        assertEquals(2, port.sent.size)
        assertEquals(change.tracks, port.contents.getValue("7"))
    }

    @Test fun invalidLastBatchAndDuplicateFileIdsAcrossBatchesCannotPartiallyCommit() = runBlocking {
        val first = (1..1000).map { song(it) }
        val port = Port(listOf(personal))
        val sync = port.sync()
        sync.refresh()
        val local = Track("local:example", "Local", uri = "content://example/audio")
        sync.edit(addition.copy(tracks = first + local))
        assertTrue(port.sent.isEmpty())
        port.contents["7"] = first
        sync.refresh()
        sync.edit(addition.copy(tracks = first + first.first(), remove = true))
        assertTrue(port.sent.isEmpty())
        assertNull(port.receipt)
        assertFalse("record" in port.events)
    }

    @Test fun removalStopsIfAFileIdNowIdentifiesAnotherRecordingAfterTheFirstBatch() = runBlocking {
        val port = Port(listOf(personal))
        val all = (1..1001).map { song(it) }
        val replacement = song(2010, "1001")
        port.contents["7"] = all
        port.onSend = {
            port.applySongs(it)
            if (port.sent.size == 1) port.contents["7"] = listOf(replacement)
            ""
        }
        val sync = port.sync()
        sync.refresh()
        sync.edit(addition.copy(tracks = all, remove = true))
        assertEquals(1, port.sent.size)
        assertEquals(listOf(replacement), port.contents["7"])
        assertEquals(listOf(replacement), port.published.last().second)
        assertNull(port.receipt)
    }

    @Test fun laterBatchDoesNotResendASongAlreadyAddedByAnotherDevice() = runBlocking {
        val port = Port(listOf(personal))
        val all = (1..1001).map { song(it) }
        val remote = song(1001, "2700")
        port.onSend = {
            port.applySongs(it)
            if (port.sent.size == 1) port.contents["7"] = port.contents.getValue("7") + remote
            ""
        }
        val sync = port.sync()
        sync.refresh()
        sync.edit(addition.copy(tracks = all))
        assertEquals(1, port.sent.size)
        assertEquals(all.take(1000) + remote, port.contents["7"])
        assertNull(port.receipt)
    }

    @Test fun invalidSongMetadataInFinalBatchFailsBeforeSendingFirstBatch() = runBlocking {
        val first = (1..1000).map { song(it) }
        val last = song(1001)
        for (bad in listOf(
            last.copy(title = "长".repeat(1001)),
            last.copy(albumId = "invalid"),
            last.copy(audioId = "9007199254740992")
        )) {
            val port = Port(listOf(personal))
            val sync = port.sync()
            sync.refresh()
            port.onSend = { port.applySongs(it); "" }
            sync.edit(addition.copy(tracks = first + bad))
            assertTrue(port.sent.isEmpty())
            assertFalse("record" in port.events)
            assertNotNull(sync.state.message)
        }
        val valid = last.copy(title = "长".repeat(1000), albumId = "0", audioId = "")
        val proof = addition.copy(tracks = listOf(valid)).prepare(listOf(personal))
        assertTrue(proof.matches(listOf(personal), listOf(valid)))
    }

    @Test fun protectedAndStaleDeletionsFailBeforeAWriteAndOnlyConfirmedRemovalDropsTheCache() = runBlocking {
        val port = Port(listOf(personal, hearts))
        val sync = port.sync()
        for (target in listOf(hearts, personal.copy(title = "旧名称"), personal.copy(accountId = "22"))) {
            sync.refresh()
            sync.edit(PlaylistChange.Delete(target))
            assertTrue(port.sent.isEmpty())
            assertTrue(port.dropped.isEmpty())
        }
        sync.refresh()
        port.onSend = { port.lists = listOf(hearts); "" }
        sync.edit(PlaylistChange.Delete(personal))
        assertEquals(listOf("7"), port.dropped)
        assertEquals("7" to null, port.changes.last())
        assertEquals(1, port.sent.size)
        assertNull(port.receipt)
    }

    @Test fun recoveredCreationExcludesOldNamesAndNeedsUniqueMatchingEvidence() {
        val existing = list("7", title = "PRIVATE_PLAYLIST")
        for (reserved in listOf(" 我喜欢 ", "我喜欢的音乐")) {
            assertThrows(IllegalStateException::class.java) {
                PlaylistChange.Create(reserved, true).prepare(listOf(existing))
            }
        }
        val request = PlaylistChange.Create(" PRIVATE_PLAYLIST ", false)
        val check = request.prepare(listOf(existing))
        val encoded = check.encode()
        assertFalse(encoded.contains("PRIVATE_PLAYLIST"))
        val restored = PlaylistCheck.decode(encoded)
        assertEquals(check, restored)
        val one = existing.copy(listId = "8")
        val two = existing.copy(listId = "9")
        assertFalse(restored.matches(listOf(existing)))
        assertTrue(restored.matches(listOf(existing, one)))
        assertFalse(restored.matches(listOf(existing, one, two)))
        assertFalse(restored.copy(returnedId = "9").matches(listOf(existing, one)))
        assertTrue(restored.copy(returnedId = "9").matches(listOf(existing, one, two)))
    }

    @Test fun readOnlyListZeroWithTheSameNameCannotConfirmAnUnknownCreation() = runBlocking {
        val readOnly = personal.copy(listId = "0", globalId = "", canEdit = false, canDelete = false)
        val port = Port(listOf(readOnly))
        val sync = port.sync()
        sync.refresh()
        port.onSend = { throw IOException("no response") }
        sync.edit(PlaylistChange.Create(personal.title, false))
        assertTrue(sync.state.inspected)
        assertNotNull(port.receipt)
        val restarted = port.sync()
        restarted.refresh()
        assertTrue(restarted.state.inspected)
        assertNotNull(port.receipt)
        port.lists = listOf(readOnly, personal)
        restarted.refresh()
        assertNull(port.receipt)
        assertEquals(1, port.sent.size)
    }

    @Test fun collectionUsesVerifiedSourceGlobalIdAndReturnedAccountListId() = runBlocking {
        val port = Port(listOf(personal))
        val sync = port.sync()
        sync.refresh()
        val card = CollectionInfo("public-copy", "分享歌单", "", "77", "14")
        port.resolve = { it.copy(sourceGid = "public-origin") }
        port.onSend = {
            port.lists += list("42", "collected").copy(globalId = "public-origin")
            "42"
        }
        sync.edit(PlaylistChange.Collect(card))
        val actual = port.sent.single() as PlaylistChange.Collect
        assertEquals("public-origin", actual.source.originId)
        assertTrue("public-public-origin" in port.events)
        assertTrue("read-42" in port.events)
        assertNull(port.receipt)
        sync.edit(PlaylistChange.Collect(card))
        assertEquals(1, port.sent.size)
        sync.refresh()
        port.resolve = { it.copy(id = "changed") }
        sync.edit(PlaylistChange.Collect(card.copy(id = "different")))
        assertEquals(1, port.sent.size)
        assertNull(port.receipt)
    }

    @Test fun emptyCollectionGetsOnlyUniqueAvailableSongsInConfirmedBatches() = runBlocking {
        val port = Port(listOf(personal))
        val songs = (1..1001).map { song(it) }
        port.publicRows = { songs + song(10, "2200") + Track("restricted:origin:9911", "不可用") }
        port.onSend = {
            if (it is PlaylistChange.Collect) {
                port.lists += copy
                copy.listId
            } else {
                port.applySongs(it)
                ""
            }
        }
        val sync = port.sync()
        sync.refresh()
        sync.edit(PlaylistChange.Collect(source))
        val adds = port.sent.filterIsInstance<PlaylistChange.Edit>()
        assertEquals(listOf(1000, 1), adds.map { it.tracks.size })
        assertTrue(adds.all { it.target == copy && !it.remove && it.copyFrom == source })
        assertEquals(songs, port.contents[copy.listId])
        assertEquals(3, port.events.count { it == "read-42" })
        assertFalse("read-14" in port.events)
        assertTrue("跳过 1 个受限条目" in port.notices.last())
        assertNull(port.receipt)
        sync.edit(PlaylistChange.Collect(source, copy))
        assertEquals(3, port.sent.size)
        assertTrue(sync.state.editable)
    }

    @Test fun accountCopyRetryKeepsTheSourceListIdWhenPublicDetailsOmitIt() = runBlocking {
        val port = Port(listOf(copy))
        port.resolve = { card ->
            assertEquals(source.id, card.id)
            assertEquals(source.ownerId, card.ownerId)
            source.copy(sourceListId = "")
        }
        port.publicRows = { listOf(song(1), song(2)) }
        port.contents[copy.listId] = listOf(song(1))
        port.onSend = { port.applySongs(it); "" }
        val sync = port.sync()
        sync.refresh()
        sync.edit(PlaylistChange.Collect(copy.collectionSource(), copy))
        assertEquals(PlaylistChange.Edit(copy, listOf(song(2)), false, source), port.sent.single())
        assertEquals(listOf(song(1), song(2)), port.contents[copy.listId])
        assertFalse("read-${copy.copySourceListId}" in port.events)
        assertNull(port.receipt)
        assertTrue(sync.state.editable)
    }

    @Test fun accountCopyRetryRejectsConflictingDetailsBeforeReadingSongs() = runBlocking {
        val port = Port(listOf(copy))
        port.resolve = { source.copy(sourceListId = "15") }
        val sync = port.sync()
        sync.refresh()
        sync.edit(PlaylistChange.Collect(copy.collectionSource(), copy))
        assertNotNull(sync.state.message)
        assertFalse("public-${source.id}" in port.events)
        assertTrue(port.sent.isEmpty())
        assertNull(port.receipt)
    }

    @Test fun explicitCollectionRetryOnlyAddsWhatIsStillMissingAfterRejection() = runBlocking {
        val port = Port(listOf(copy))
        val all = (1..1002).map { song(it) }
        port.contents[copy.listId] = all.take(1)
        port.publicRows = { all }
        port.onSend = {
            if (port.sent.size == 2) throw DefiniteRejection("拒绝")
            port.applySongs(it)
            ""
        }
        val sync = port.sync()
        sync.refresh()
        sync.edit(PlaylistChange.Collect(source, copy))
        assertEquals(2, port.sent.size)
        assertNull(port.receipt)
        assertTrue("云端拒绝" in port.notices.last())
        assertTrue(sync.state.editable)
        sync.edit(PlaylistChange.Collect(source, copy))
        assertEquals(listOf(all.last()), (port.sent.last() as PlaylistChange.Edit).tracks)
        assertEquals(all, port.published.last().second)
        assertEquals(3, port.sent.size)
        assertNull(port.receipt)
    }

    @Test fun collectionRecoveryNeverReplaysOrAssumesEarlierSongsRemain() = runBlocking {
        val port = Port(listOf(copy))
        port.contents[copy.listId] = listOf(song(1))
        port.publicRows = { listOf(song(1), song(2)) }
        port.onSend = { throw IOException("timeout") }
        val sync = port.sync()
        sync.refresh()
        sync.edit(PlaylistChange.Collect(source, copy))
        assertEquals(ChangeType.ADD, sync.state.pending?.type)
        val restored = port.sync()
        restored.refresh()
        assertTrue(restored.state.inspected)
        restored.acknowledge()
        assertEquals(1, port.sent.size)
        port.onSend = { port.contents[copy.listId] = listOf(song(2)); "" }
        restored.edit(PlaylistChange.Collect(source, copy))
        assertTrue("仍缺少 1 首" in port.notices.last())
        port.onSend = { port.applySongs(it); "" }
        restored.edit(PlaylistChange.Collect(source, copy))
        assertEquals(listOf(song(1)), (port.sent.last() as PlaylistChange.Edit).tracks)
        assertNull(port.receipt)
    }

    @Test fun collectionSkipsReadOnlyAmbiguousChangedForeignAndRemovedTargets() = runBlocking {
        for (rows in listOf(
            emptyList(), listOf(copy.copy(accountId = "99")), listOf(copy.copy(ownerId = "99")),
            listOf(copy.copy(listId = "14")), listOf(copy.copy(copyGlobalId = source.id)),
            listOf(copy.copy(copySourceListId = "15")), listOf(copy.copy(copyGlobalId = "")),
            listOf(copy, copy.copy(listId = "43")), listOf(copy, personal.copy(globalId = copy.copyGlobalId))
        )) {
            val port = Port(rows)
            port.publicRows = { listOf(song(1)) }
            val sync = port.sync()
            sync.refresh()
            sync.edit(PlaylistChange.Collect(source, rows.firstOrNull() ?: copy))
            assertTrue(port.sent.isEmpty())
            assertNull(port.receipt)
            assertNotNull(sync.state.message)
        }
        val readOnly = copy.copy(copyGlobalId = "", copySourceListId = "")
        val port = Port(listOf(readOnly))
        port.publicRows = { listOf(song(1)) }
        val sync = port.sync()
        sync.refresh()
        sync.edit(PlaylistChange.Collect(source, readOnly))
        assertTrue("无法确认当前账号有可写副本" in port.notices.last())
        assertTrue("read-42" in port.events)
        assertTrue(port.sent.isEmpty())
    }

    @Test fun unconfirmedCollectionAndAccountReplacementCannotTriggerFollowupWrites() = runBlocking {
        val port = Port(emptyList())
        port.onSend = { port.lists = listOf(copy); throw IOException("lost response") }
        port.publicRows = { listOf(song(1)) }
        val sync = port.sync()
        sync.refresh()
        sync.edit(PlaylistChange.Collect(source))
        assertEquals(1, port.sent.size)
        assertNull(port.receipt)
        assertTrue("回执丢失" in port.notices.last())
        port.publicRows = { port.active = false; listOf(song(1)) }
        cancelled { sync.edit(PlaylistChange.Collect(source, copy)) }
        assertEquals(1, port.sent.size)
        assertFalse("read-42" in port.events)
        assertNull(port.receipt)
    }

    @Test fun copyPermissionCannotAuthorizeOrdinarySongEditsOrRemovals() = runBlocking {
        val port = Port(listOf(copy))
        val sync = port.sync()
        for (request in listOf(addition.copy(target = copy), addition.copy(target = copy, copyFrom = source),
            addition.copy(target = copy, copyFrom = source, remove = true))) {
            sync.refresh()
            sync.edit(request)
            assertTrue(port.sent.isEmpty())
            assertNull(port.receipt)
        }
    }

    @Test fun removalsAreByExactOccurrenceAndAnUnidentifiedRemainingRowCannotProveSuccess() {
        val one = song(17, "20")
        val duplicate = song(17, "21")
        val remove = addition.copy(tracks = listOf(one), remove = true)
        val lists = listOf(personal)
        val proof = remove.prepare(lists, listOf(one, duplicate))
        assertFalse(proof.matches(lists, null))
        assertFalse(proof.matches(lists, listOf(one)))
        assertFalse(proof.matches(lists, listOf(duplicate.copy(fileId = ""))))
        assertTrue(proof.matches(lists, listOf(duplicate)))
        assertTrue(proof.matches(lists, emptyList()))
        assertThrows(IllegalStateException::class.java) { remove.prepare(lists, listOf(song(18, "20"))) }
        assertThrows(IllegalStateException::class.java) { remove.prepare(lists, listOf(one, one)) }
        assertThrows(IllegalStateException::class.java) { remove.prepare(lists, listOf(duplicate)) }
    }

    @Test fun malformedRemainingFileIdsCannotConfirmRemovalDuringRecovery() = runBlocking {
        val port = Port(listOf(personal))
        val proof = PlaylistCheck(ChangeType.REMOVE, "7", setOf("20"))
        port.receipt = proof.encode()
        val sync = port.sync()
        for (bad in listOf("unknown", "0", "-1", "+2", "1.5", "9007199254740992", "2/3")) {
            port.contents["7"] = listOf(song(22, bad))
            sync.refresh()
            assertEquals(bad, proof, sync.state.pending)
            assertEquals(proof.encode(), port.receipt)
        }
        port.contents["7"] = listOf(song(22, "22"))
        sync.refresh()
        assertNull(port.receipt)
        assertTrue(port.sent.isEmpty())
    }

    @Test fun identifierWhitelistRejectsNonNumericUnsafeAndZeroWriteTargets() {
        val invalidIds = listOf("", "0", "01", "-1", "1.0", "+1", "1 ", "１２", "9007199254740992", "1/2", "7,8")
        for (id in invalidIds) {
            val target = personal.copy(listId = id)
            assertThrows(IllegalStateException::class.java) {
                PlaylistChange.Delete(target).prepare(listOf(target))
            }
            val row = song(1, id)
            assertThrows(IllegalStateException::class.java) {
                addition.copy(tracks = listOf(row), remove = true).prepare(listOf(personal), listOf(row))
            }
        }
        val limit = personal.copy(listId = "9007199254740991")
        assertEquals(limit.listId, PlaylistChange.Delete(limit).prepare(listOf(limit)).target)
        val valid = song(255)
        assertEquals(valid.libraryHash, valid.copy(hash = valid.hash?.uppercase()).libraryHash)
        for (bad in listOf(null, "", "a".repeat(31), "a".repeat(33), "g".repeat(32), "https://example.invalid/a")) {
            assertNull(valid.copy(hash = bad).libraryHash)
        }
        assertNull(valid.copy(id = "cloud:21:1").libraryHash)
        assertNull(valid.copy(uri = "content://example/audio").libraryHash)
        val allowed = PlaylistChange.Collect(CollectionInfo("public-01_a", "test", "")).prepare(emptyList())
        assertEquals("public-01_a", allowed.target)
        for (id in listOf("", "0", "a/b", "../x", "a:b", "x".repeat(129))) {
            assertThrows(IllegalStateException::class.java) {
                PlaylistChange.Collect(CollectionInfo(id, "test", "")).prepare(emptyList())
            }
        }
    }

    @Test fun receiptDecoderRejectsUnsupportedVersionsMalformedIdsAndDuplicateEvidence() {
        val original = addition.prepare(listOf(personal))
        val encoded = original.encode()
        assertEquals(original, PlaylistCheck.decode(encoded))
        val legacy = org.json.JSONObject(encoded).apply { remove("operationId") }.toString()
        val restored = PlaylistCheck.decode(legacy)
        assertEquals(original.copy(operationId = ""), restored)
        assertEquals(restored, PlaylistCheck.decode(legacy))
        val bad = listOf(
            org.json.JSONObject(encoded).put("version", 2).toString(),
            org.json.JSONObject(encoded).put("version", 1.5).toString(),
            encoded + encoded,
            "{\"expected\":" + "[".repeat(50_000) + "]}",
            org.json.JSONObject(encoded).put("operationId", "invalid").toString(),
            org.json.JSONObject(encoded).put("expected", org.json.JSONArray(listOf("1", "1"))).put("type", "REMOVE").toString(),
            original.copy(target = "0").encode(),
            original.copy(returnedId = "../9").encode(),
            original.copy(expected = setOf("not-a-hash")).encode(),
            original.copy(expected = emptySet()).encode(),
            PlaylistCheck(ChangeType.REMOVE, "3", setOf("0")).encode(),
            PlaylistCheck(ChangeType.REMOVE, "3", (1..1001).map { it.toString() }.toSet()).encode(),
            PlaylistCheck(ChangeType.CREATE, "PRIVATE_NAME").encode(),
            PlaylistCheck(ChangeType.COLLECT, "https://example.invalid/id").encode(),
            PlaylistCheck(ChangeType.DELETE, "4", setOf("1")).encode()
        )
        for (raw in bad) assertThrows(IllegalArgumentException::class.java) { PlaylistCheck.decode(raw) }
    }

    @Test fun estimatedFirstPagesProbeForSilentCapsAndShortTailsEndTheList() = runBlocking {
        val rows = (1..100).map { song(it) }
        val pages = mutableListOf<Int>()
        val full = completeAccountTracks { page, size ->
            pages.add(page)
            assertEquals(100, size)
            if (page == 1) AccountBatch(rows, 101, true) else AccountBatch(emptyList(), 100, true)
        }
        assertEquals(rows, full)
        assertEquals(listOf(1, 2), pages)
        val short = completeAccountTracks { page, size ->
            assertEquals(if (page == 1) 100 else 7, size)
            if (page == 1) AccountBatch(rows.take(7), 7, true)
            else AccountBatch(emptyList(), 7, true)
        }
        assertEquals(rows.take(7), short)
        val capped = completeAccountTracks { page, size ->
            assertEquals(if (page == 1) 100 else 37, size)
            assertTrue(page <= 3)
            AccountBatch(rows.drop(37 * (page - 1)).take(37), page * 37, true)
        }
        assertEquals(rows, capped)
        assertTrue(completeAccountTracks { _, _ -> AccountBatch(emptyList(), 0, false) }.isEmpty())
    }

    @Test fun completeReadAdaptsToTheServersFirstPageCapAndKeepsDuplicateRecordings() = runBlocking {
        val expected = (1..1001).map { song(7, it.toString()) }
        val actual = completeAccountTracks { page, size ->
            assertEquals(if (page == 1) 100 else 30, size)
            val start = (page - 1) * 30
            AccountBatch(expected.drop(start).take(30), expected.size, false)
        }
        assertEquals(expected, actual)
        assertEquals(1, actual.distinctBy { it.recordingId }.size)
    }

    @Test fun duplicateFileIdWithChangedRecordingCannotMasqueradeAsANewPageEntry() {
        val first = (1..100).map { song(it) }
        val replacement = song(202, "1")
        assertNotEquals(first.first().id, replacement.id)
        assertEquals(first.first().fileId, replacement.fileId)
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                completeAccountTracks { page, _ ->
                    AccountBatch(if (page == 1) first else listOf(replacement), 101, false)
                }
            }
        }
    }

    @Test fun incompleteRepeatedAndShiftingPagesCannotReplaceSnapshots() {
        val rows = (1..100).map { song(it) }
        val first = AccountBatch(rows, 201, false)
        for (bad in listOf(
            AccountBatch(rows, 201, false),
            AccountBatch(emptyList(), 201, false),
            AccountBatch(listOf(song(101)), 201, false),
            AccountBatch(listOf(song(101)), 101, false),
            AccountBatch((101..201).map { song(it) }, 201, false)
        )) {
            assertThrows(IllegalStateException::class.java) {
                runBlocking { completeAccountTracks { page, _ -> if (page == 1) first else bad } }
            }
        }
    }
}

package cn.flc.bk.player

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class ShuffleGenresTest {
    private val policy = PreloadPolicy()
    private val online = PreloadConditions(Network.UNMETERED)
    private val limited = PreloadConditions(Network.METERED)
    private val battery = online.copy(lowPower = true)
    private fun song(id: Int) = Track("kg::$id:", "曲目 $id", audioId = id.toString())
    private fun playing(ms: Long = 1000L) = Listening().apply {
        begin(0, 0, true)
        sample(ms, ms, true)
    }

    private val queue = PlayQueue((1..4).map(::song), 0).withMode(PlayMode.SHUFFLE)

    @Test fun startsOnlyAfterAudibleShuffleAndHonorsPreloadOverrides() {
        val genres = ShuffleGenres()
        val turn = playing()
        fun request(order: PlayQueue = queue, listen: Listening = turn, options: PreloadPolicy = policy,
            network: PreloadConditions = online) = genres.begin(order, listen, 0L, options, network)
        assertNull(request(queue.withMode(PlayMode.LOOP)))
        assertNull(request(queue.withMode(PlayMode.SINGLE)))
        assertNull(request(listen = Listening()))
        assertNull(request(listen = playing(999)))
        assertNull(request(listen = playing().apply { resetAnchor() }))
        assertNull(request(options = policy.copy(enabled = false)))
        assertNull(request(network = PreloadConditions()))
        assertNull(request(network = limited))
        assertNull(request(network = battery))
        assertNotNull(request(options = PreloadPolicy(unmeteredOnly = false, saveBattery = false),
            network = limited.copy(lowPower = true)))
    }

    @Test fun onlyVerifiedCurrentAndRemainingOnlineIdsEnterOneDeduplicatedBatch() {
        val genres = ShuffleGenres()
        val local = song(2).copy(uri = "content://media/fixture")
        val cloud = song(3).copy(id = "cloud:fixture:3")
        val invalid = listOf(local, cloud, song(4).copy(cloudAudioId = "4"), song(5).copy(cloudName = "a.mp3"),
            song(6).copy(audioId = "7"), song(8).copy(id = "kg::08:", audioId = "08"),
            song(9).copy(id = "restricted:test:9"), song(10).copy(id = "kg::9007199254740992:", audioId = "9007199254740992"))
        for (row in invalid) {
            val mixed = PlayQueue(listOf(row, song(1)), 0).withMode(PlayMode.SHUFFLE)
            assertNull(genres.begin(mixed, playing(), 0L, policy, online))
        }
        val duplicate = song(1).copy(id = "kg::1::entry:11", fileId = "11")
        val songs = invalid + listOf(song(1), duplicate, song(12), song(13)) + (14..100).map(::song)
        val start = PlayQueue(songs, songs.indexOf(song(12))).withMode(PlayMode.SHUFFLE)
        val order = start.select(song(13)).confirm()
        val turn = playing()
        val batch = genres.begin(order, turn, 0L, policy, online)!!
        assertEquals(listOf("13", "1") + (14..61).map { it.toString() }, batch.ids)
        assertNull(genres.begin(order, playing(), 6000L, policy, online))
        genres.accept(batch, order, turn, policy, online, mapOf("1" to listOf("轻快"), "100" to listOf("未请求")))
        assertEquals(genreFeatures(listOf("轻快")), genres.features(duplicate))
        assertTrue(genres.features(song(100)).isEmpty())
        assertTrue(genres.features(local.copy(audioId = "1")).isEmpty())
        assertTrue(genres.features(cloud.copy(audioId = "1")).isEmpty())
        assertNull(genres.begin(order, turn, 6000L, policy, online))
        assertNull(genres.begin(order, playing(), 4999L, policy, online))
        assertEquals((62..100).map { it.toString() }, genres.begin(order, playing(), 5000L, policy, online)!!.ids)
    }

    @Test fun rejectsLateCompletionsAfterQueueChangesPausePowerLossAndTurnReplacement() {
        val result = mapOf("1" to listOf("摇滚"))
        for (event in listOf("edit", "pause", "metered", "battery", "turn", "cancel")) {
            val genres = ShuffleGenres()
            val turn = playing()
            val batch = genres.begin(queue, turn, 100L, policy, online)!!
            if (event == "pause") turn.resetAnchor()
            if (event == "cancel") genres.cancel()
            val conditions = when (event) {
                "metered" -> limited
                "battery" -> battery
                else -> online
            }
            genres.accept(batch, if (event == "edit") queue.copy() else queue,
                if (event == "turn") playing() else turn, policy, conditions, result)
            assertTrue(event, genres.features(song(1)).isEmpty())
            turn.begin(9000, 1000, true)
            assertNull(event, genres.begin(queue, turn, 9000L, policy, online))
            assertNotNull(event, genres.begin(queue, playing(), 9000L, policy, online))
        }
    }

    @Test fun sessionResetDoesNotLetOldCallbackCancelOrPopulateNewRequest() {
        val votes = ShuffleVotes()
        val genres = votes.genres
        val turn = playing()
        val old = genres.begin(queue, turn, 100L, policy, online)!!
        votes.restore(null)
        val fresh = genres.begin(queue, turn, 100L, policy, online)!!
        genres.accept(old, queue, turn, policy, online, mapOf("1" to listOf("旧会话")))
        genres.cancel(old)
        assertTrue(genres.features(song(1)).isEmpty())
        genres.accept(fresh, queue, turn, policy, online, mapOf("1" to listOf("新会话")))
        assertEquals(genreFeatures(listOf("新会话")), genres.features(song(1)))
        assertNull(genres.begin(queue, playing(), 10_000L, policy, online))
        votes.restore(null)
        assertTrue(genres.features(song(1)).isEmpty())
    }

    @Test fun aLateMetadataBatchCannotSpendOrRerollAPreview() {
        val votes = ShuffleVotes()
        val turn = playing()
        val batch = votes.genres.begin(queue, turn, 0L, policy, online)!!
        val preview = votes.reserve(queue, Random(37))!!
        votes.genres.accept(batch, queue, turn, policy, online, mapOf(
            "1" to listOf("轻快"), preview.track.audioId to listOf("轻快")
        ))
        assertNull(votes.snapshot())
        assertSame(preview, votes.reserve(queue, Random(456)))
        assertTrue(preview.index in queue.remaining)
        val committed = preview.confirm()
        assertFalse(preview.index in committed.remaining)
        assertSame(committed, votes.reserve(committed, Random(456))!!.base)
    }

    @Test fun labelsAreBoundedNormalizedAndNeverDerivedFromATitle() {
        val expected = listOf("ambient", "dream pop", "轻快").map { shuffleFeature("genre:$it") }
        assertEquals(expected, genreFeatures(listOf("  Ambient、ambient ", "Dream   Pop；轻快", "UNKNOWN",
            "未知曲风", "1234", "-", " 未分类 ", "x".repeat(129))))
        assertEquals(8, genreFeatures((1..10).map { "tag$it" }).distinct().size)
        assertTrue(ShuffleGenres().features(song(1).copy(title = "Ambient")).isEmpty())
    }
}

package cn.flc.bk.player

import cn.flc.bk.SongArtist
import kotlin.math.sqrt
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AdaptiveShuffleTest {
    private fun song(id: Int) = Track("kg::$id:", "曲目 $id", audioId = id.toString())
    private val first = song(1)
    private val sibling = first.copy(id = "kg::1::entry:77", fileId = "77")
    private val queue = PlayQueue((1..3).map(::song), 0).withMode(PlayMode.SHUFFLE)

    /** Always enter the weighted branch. A fixed point tests both sides of a probability boundary. */
    private fun draw(votes: ShuffleVotes, point: Double, candidates: List<Track>, current: Track? = null) =
        votes.draw(candidates.indices.toList(), candidates, current, object : Random() {
            override fun nextDouble() = point
            override fun nextBits(bitCount: Int): Int = error("Unexpected random source")
        })

    private fun enrich(votes: ShuffleVotes, names: List<String>) {
        val genres = votes.genres
        val policy = PreloadPolicy()
        val network = PreloadConditions(Network.UNMETERED)
        val turn = Listening().apply {
            begin(0L, 0L, true)
            sample(1500L, 1500L, true)
        }
        val batch = genres.begin(queue, turn, 2000L, policy, network)!!
        genres.accept(batch, queue, turn, policy, network, mapOf("1" to names, "2" to names))
    }

    @Test fun completionAndSkipInfluenceOnlyRelatedFutureDraws() {
        val votes = ShuffleVotes { 100L }
        val candidates = listOf(song(2), song(3))
        enrich(votes, listOf("Ambient"))
        assertEquals(1, draw(votes, 0.51, candidates))
        votes.record(first, 0.8)
        assertEquals(0, draw(votes, 0.51, candidates))
        val encoded = QueueSnapshot(votes = votes.snapshot()).encode()
        assertFalse(encoded.contains("Ambient", ignoreCase = true))
        votes.restore(QueueSnapshot.decode(encoded).votes)
        // Only numeric votes were restored. A new session has no catalogue labels until re-enriched.
        assertEquals(1, draw(votes, 0.51, candidates))
        enrich(votes, listOf("ambient"))
        assertEquals(0, draw(votes, 0.51, candidates))
        votes.record(first, -1.0)
        votes.record(first, -1.0)
        assertEquals(1, draw(votes, 0.49, candidates))
        votes.restore(null)
        assertEquals(0, draw(votes, 0.49, candidates))
    }

    @Test fun normalizedGroupsCannotOutvoteAnExactRecordingAndDoNotCountAliasesTwice() {
        val votes = ShuffleVotes { 100L }
        enrich(votes, listOf("轻快", "摇滚", "轻快"))
        val duet = first.copy(artists = listOf(SongArtist("甲", "11"), SongArtist("乙", "22"), SongArtist("别名", "11")))
        votes.record(duet, 1.0)
        val scores = votes.snapshot()!!.scores.toMap()
        assertEquals(5, scores.size)
        assertEquals(1.0, scores.getValue(shuffleFeature("song:" + first.id)), 0.0)
        for (name in listOf("artist:id:11", "artist:id:22", "genre:轻快", "genre:摇滚")) {
            assertEquals(1.0 / sqrt(2.0), scores.getValue(shuffleFeature(name)), 1e-10)
        }
        val related = duet.copy(id = song(2).id, audioId = "2")
        assertEquals(0, draw(votes, 0.51, listOf(sibling, related)))
    }

    @Test fun collaborationsSeparateByAnySharedIdAndDominantArtistsStillPlay() {
        val votes = ShuffleVotes { 100L }
        val current = first.copy(artists = listOf(SongArtist("甲", "11"), SongArtist("乙", "22")))
        val shared = song(2).copy(artists = listOf(SongArtist("乙的另一个名字", "22")))
        val unrelated = song(3).copy(artists = listOf(SongArtist("乙", "33")))
        assertEquals(1, draw(votes, 0.3, listOf(shared, unrelated), current))
        assertEquals(0, draw(votes, 0.3, listOf(unrelated, shared), current))
        val singer = SongArtist("甲", "11")
        val solo = current.copy(artists = listOf(singer))
        val same = listOf(song(2), song(3)).map { it.copy(artists = listOf(singer)) }
        assertEquals(0, draw(votes, 0.49, same, solo))
        assertEquals(1, draw(votes, 0.51, same, solo))
        assertEquals(1, draw(votes, 0.3, listOf(song(2).copy(artist = "乙"), song(3)),
            current.copy(artists = emptyList(), artist = "甲、乙")))
    }

    @Test fun playlistSiblingsKeepDistinctTurnsWithoutImmediateRecordingRepeats() {
        val initial = PlayQueue(listOf(first, sibling, song(2)), 0).withMode(PlayMode.SHUFFLE)
        val next = initial.navigate(1, random = Random(7))!!
        assertEquals(2, next.index)
        val second = next.confirm().navigate(1)!!
        assertEquals(1, second.index)
        assertTrue(second.confirm().remaining.isEmpty())
        val votes = ShuffleVotes { 100L }
        votes.record(first, 0.8)
        assertEquals(0, draw(votes, 0.53, listOf(sibling, song(3))))
        votes.record(sibling, -0.8)
        assertNull(votes.snapshot())
    }

    @Test fun aReplayAcrossTheRoundBoundarySurvivesRestartWithoutSpendingAnotherTurn() {
        val one = queue.at(1)!!.confirm().at(2)!!.confirm()
        assertTrue(one.remaining.isEmpty())
        val two = one.navigate(1, random = Random(58))!!.confirm()
        val back = two.navigate(-1)!!.confirm()
        assertEquals(one.current, back.current)
        assertTrue(back.index in back.remaining)
        val restored = QueueSnapshot.decode(QueueSnapshot(back, 500L).encode()).order
        assertEquals(two, restored.navigate(1)!!.confirm())
        assertEquals(two.remaining, back.remaining)
    }

    @Test fun damagedVotesCannotBeCoercedIntoAnotherFeatureOrInvalidateHistory() {
        val saved = QueueSnapshot(queue.at(1)!!.confirm(), 42)
        for (raw in listOf("[[1.3,1]]", "[[4294967297,1]]", "[[\"1\",1]]", "[[1,\"2\"]]",
            "[[1,1],[1,2]]", "[[1,3,5]]", "[[1,7]]")) {
            val json = JSONObject(saved.encode()).put("preferences",
                JSONObject().put("at", 1L).put("scores", JSONArray(raw)))
            assertEquals(saved, QueueSnapshot.decode(json.toString()))
        }
    }

    @Test fun directHistoryRepeatsAreStrongerAndFirstInsertionDoesNotVote() {
        val votes = ShuffleVotes { 100L }
        val empty = PlayQueue(mode = PlayMode.SHUFFLE)
        val waiting = empty.initialBatch(listOf(first, song(2)))!!
        votes.confirm(empty, waiting, 0.0)
        assertNull(votes.snapshot())
        val previous = queue.at(1)!!.confirm()
        val replay = previous.select(sibling)
        votes.confirm(previous, replay, 0.0)
        assertEquals(1.2, votes.snapshot()!!.scores.single().second, 0.0)
        val select = previous.at(2)!!
        votes.confirm(previous, select, 0.0)
        assertEquals(0.4, votes.snapshot()!!.scores.last().second, 0.0)
    }

    @Test fun coverageOutsideAReplacementSourceAndManualSeeksToTheEndCannotVote() {
        val outside = Listening(10_000, covered = listOf(10_000L..20_000L), position = 0)
        assertEquals(0.0, outside.signal(10_000, auto = true), 0.0)
        assertEquals(0.0, outside.signal(10_000, auto = false), 0.0)
        val short = Listening(9_999, covered = listOf(0L..9_999L), position = 9_999)
        assertEquals(0.0, short.signal(100_000, auto = false, position = 99_900), 0.0)
        assertEquals(-1.0, short.signal(100_000, auto = false), 0.0)
        short.begin(10_000L, 9_999L, true)
        short.finish(10_010L, 10_009L, true)
        assertEquals(-0.65, short.signal(100_000, auto = false), 0.0)
        assertEquals(-0.15, short.signal(30_000, auto = false), 0.0)
        assertEquals(0.8, short.signal(11_000, auto = true), 0.0)
    }
}

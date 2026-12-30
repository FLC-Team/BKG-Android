package cn.flc.bk.player

import org.junit.Assert.*
import org.junit.Test

class PlaybackPolicyTest {
    private val remote = Track("kg:x", "示例", hash = "x")
    private val local = Track("local:content://media/external/audio/media/1", "本地",
        uri = "content://media/external/audio/media/1")
    private val cloud = remote.copy(id = "cloud:example:item")

    @Test fun accountChangesAndReloginInvalidateOldRequestsButRotationDoesNot() {
        data class Login(val owner: String)
        val original = Login("sample")
        val session = PlaybackScope(original.owner, original)
        assertTrue(session.matches("sample", original))
        assertFalse(session.matches("sample", Login("sample")))
        assertFalse(session.matches("other", original))
        assertFalse(session.matches("guest", null))
        assertTrue(PlaybackScope("guest", null).matches("guest", null))
    }

    @Test fun coldStartAndServiceReplacementRestoreOnlyTheConfirmedPausedQueue() {
        val queue = PlayQueue(listOf(remote, local), 0).withMode(PlayMode.SHUFFLE).enqueue(local)
        val saved = QueueSnapshot(queue, positionMs = 7_690, listenedMs = 5_320, reported = true)
        val restored = QueueSnapshot.decode(saved.encode())
        assertEquals(saved.asPaused(), restored.asPaused())
        val state = restored.asPaused()
        assertFalse(state.playWhenReady)
        assertFalse(state.playing)
        assertFalse(state.changingQuality)
        assertEquals("", state.actualFormat)
        assertEquals(7_690L, state.positionMs)
        assertEquals(remote, state.current)
        assertEquals(listOf(local), state.upcoming)
        assertNull(state.pending)
        assertNull(state.failed)
        assertTrue(restored.reported)
        assertEquals(PlaybackState(), QueueSnapshot().asPaused())
    }

    @Test fun onlyPublicCatalogSourcesAcceptQualityChanges() {
        assertTrue(remote.supportsQuality)
        assertFalse(local.supportsQuality)
        assertFalse(local.copy(hash = "x").supportsQuality)
        assertFalse(cloud.supportsQuality)
        assertFalse(remote.copy(hash = " ").supportsQuality)
        assertTrue(remote.copy(hash = null, audioId = "17").supportsQuality)
        assertFalse(remote.copy(hash = null, audioId = "0").supportsQuality)
        assertFalse(cloud.copy(audioId = "17").supportsQuality)
        assertFalse(remote.copy(id = "restricted:list:17", audioId = "17").supportsQuality)
        assertEquals(setOf("128", "320", "flac", "high"), qualityOptions.keys)
    }

    @Test fun pendingRecordingDoesNotInheritThePreviousDecoderLabel() {
        val next = remote.copy(id = "kg:other")
        val state = PlaybackState(queue = listOf(remote), currentIndex = 0, pending = next, actualFormat = "FLAC")
        assertFalse(state.qualityStatus(next).contains("FLAC"))
        assertTrue(state.qualityStatus(remote).contains("FLAC"))
        assertTrue(state.copy(changingQuality = true).qualityStatus(remote).contains("切换"))
        assertFalse(state.copy(currentIndex = -1).qualityStatus(remote).contains("FLAC"))
    }

    @Test fun grantAndDecoderMetadataNeverEchoAPreference() {
        assertEquals("", actualQuality(null, -1, -1, "high"))
        assertEquals("MP3  128 kbps", actualQuality("audio/mpeg", 127_900, 44100, "320"))
        assertEquals("FLAC  96000 Hz", actualQuality("audio/flac", -1, 96000, "flac"))
        assertEquals("320 kbps", actualQuality(null, 0, 0, "320"))
        assertEquals("AAC  128 kbps", actualQuality("audio/mp4a-latm", -1, -1, "128"))
        assertEquals("FLAC", actualQuality(null, 0, 0, "flac"))
        assertEquals("", actualQuality(null, -1, -1, "ftp://example.invalid/content"))
    }

    @Test fun transientSourceHasNoPrintableAddressOrQuality() {
        val source = PlaybackSource("https://example.invalid/test?secret=fixture", "flac")
        assertFalse(source.toString().contains("fixture"))
        assertFalse(source.toString().contains("example"))
        assertFalse(source.toString().contains("flac"))
    }

    @Test fun defaultPreloadingRequiresUnmeteredNetworkOnlyForRemoteAudio() {
        val policy = PreloadPolicy()
        for (network in Network.entries) {
            val normal = PreloadConditions(network)
            assertTrue(policy.allows(local, normal))
            val externalDrive = local.copy(uri = "content://example.remote.drive/document/1")
            for (track in listOf(remote, cloud, externalDrive)) {
                assertEquals(network == Network.UNMETERED, policy.allows(track, normal))
                assertEquals(network != Network.OFFLINE, policy.copy(unmeteredOnly = false).allows(track, normal))
            }
        }
    }

    @Test fun powerAndNetworkRestrictionsAreIndependent() {
        val policy = PreloadPolicy()
        val low = PreloadConditions(Network.UNMETERED, lowPower = true)
        for (track in listOf(remote, cloud, local)) {
            assertFalse(policy.allows(track, low))
            assertTrue(policy.copy(saveBattery = false).allows(track, low))
            assertFalse(policy.copy(enabled = false, saveBattery = false).allows(track, low))
        }
        assertFalse(policy.copy(saveBattery = false).allows(remote, low.copy(network = Network.METERED)))
        assertFalse(policy.copy(unmeteredOnly = false).allows(remote, low.copy(network = Network.METERED)))
    }

    @Test fun resumedAndPausedQualityChangesWaitForTheLatestSeek() {
        assertEquals(AlignmentDecision.CONFIRM, alignmentDecision(42_000, 42_000, 99_999, false, 0))
        assertEquals(AlignmentDecision.SEEK, alignmentDecision(42_000, 41_920, 99_999, false, 0))
        assertEquals(AlignmentDecision.CONFIRM, alignmentDecision(42_000, 41_920, 99_999, true, 2))
        assertEquals(AlignmentDecision.SEEK, alignmentDecision(65_000, 41_920, 99_999, true, 2))
        assertEquals(AlignmentDecision.CONFIRM, alignmentDecision(65_000, 65_000, -1, false, 3))
    }

    @Test fun invalidOrUnstableReplacementCannotResetTheConfirmedPosition() {
        assertEquals(0L, resumeTarget(95_000, null, 95_000))
        assertEquals(95_000L, resumeTarget(95_000, null, -1))
        assertEquals(95_000L, resumeTarget(90_000, 95_000, 95_000))
        assertEquals(AlignmentDecision.REJECT, alignmentDecision(95_000, 20_000, 95_000, true, 0))
        assertEquals(AlignmentDecision.REJECT, alignmentDecision(30_000, 9_000, 95_000, true, 4))
        assertEquals(AlignmentDecision.CONFIRM, alignmentDecision(30_000, 30_000, 95_000, false, 4))
    }

    @Test fun aSeekOrInterruptionCannotTriggerEarlyAutoTransition() {
        fun eligible(previous: Long? = 9_400L, playing: Boolean = true, focusLoss: Boolean = false,
            ready: Boolean = true, smooth: Boolean = true) =
            canCrossfade(10_000, 9_500, previous, playing, focusLoss, ready, smooth)
        assertTrue(eligible())
        assertFalse(eligible(null))
        assertFalse(eligible(1_000))
        assertFalse(eligible(9_500))
        assertFalse(eligible(9_900))
        assertFalse(eligible(playing = false))
        assertFalse(eligible(focusLoss = true))
        assertFalse(eligible(ready = false))
        assertFalse(eligible(smooth = false))
        assertFalse(canCrossfade(0, 0, null, true, false, true, true))
        assertFalse(canCrossfade(1_000, 500, 400, true, false, true, true))
    }
}

package cn.flc.bk.player

import android.net.Uri
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Use real Media3 exception types with synthetic responses. No network or playback service. */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class MediaFailureDeviceTest {
    private val media = Track("kg::2:", "测试", audioId = "2")
    private val http = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS

    private fun response(code: Int, headers: Map<String, List<String>> = emptyMap()) =
        HttpDataSource.InvalidResponseCodeException(code, null, null, headers,
            DataSpec(Uri.parse("https://media.invalid/sample")), byteArrayOf())

    @Test fun onlyTypedMissingMediaFromAnOnlineDecoderCanAdvance() {
        assertTrue(trackPlaybackFailure(media, ExoPlaybackException.createForSource(response(404), http)))
        val gone = ExoPlaybackException.createForSource(IOException(response(410)), http)
        assertTrue(trackPlaybackFailure(media, gone))
        assertFalse(trackPlaybackFailure(Track("local:1", "本地", uri = "content://media/1"), gone))
        for (code in listOf(401, 403, 429, 503)) {
            assertFalse(trackPlaybackFailure(media, ExoPlaybackException.createForSource(response(code), http)))
        }
        val cooldown = response(404, mapOf("retry-after" to listOf("60")))
        assertFalse(trackPlaybackFailure(media, ExoPlaybackException.createForSource(cooldown, http)))
        assertFalse(trackPlaybackFailure(media, ExoPlaybackException.createForSource(IOException("HTTP 404"), http)))
        assertFalse(trackPlaybackFailure(media, ExoPlaybackException.createForSource(response(404),
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)))
    }

    @Test fun onlyTypedTemporaryHttpFailuresCanRepairTheSameStream() {
        for (status in listOf(408, 502, 503, 504)) {
            val failure = ExoPlaybackException.createForSource(
                IOException(response(status, mapOf("Content-Length" to listOf("0")))), http)
            assertTrue("HTTP $status", streamInterrupted(failure))
            assertFalse("Do not skip HTTP $status", trackPlaybackFailure(media, failure))
            assertFalse("Message only $status",
                streamInterrupted(ExoPlaybackException.createForSource(IOException("HTTP $status"), http)))
        }
        for (status in listOf(400, 401, 403, 404, 410, 429, 500, 501, 505)) {
            val failure = ExoPlaybackException.createForSource(response(status), http)
            assertFalse("HTTP $status", streamInterrupted(failure))
            assertEquals("HTTP $status", status == 404 || status == 410, trackPlaybackFailure(media, failure))
        }
    }

    @Test fun waitAndAuthenticationHeadersOverrideTemporaryAndMissingMediaStatuses() {
        for (header in listOf("retry-After", "SSA-Code", "WWW-authenticate", "proxy-AUTHENTICATE")) {
            for (status in listOf(408, 502, 503, 504, 404, 410)) {
                val denied = response(status, mapOf(header to listOf("60")))
                val failure = ExoPlaybackException.createForSource(IOException(denied), http)
                assertFalse("$status with $header", streamInterrupted(failure))
                assertFalse("Do not skip $status with $header", trackPlaybackFailure(media, failure))
            }
        }
    }

    @Test fun aConnectionCodeCannotHideANestedHttpResponse() {
        for (code in listOf(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)) {
            assertTrue("Connection code $code", streamInterrupted(ExoPlaybackException.createForSource(IOException(), code)))
            for (cause in listOf(response(401), response(403), response(429), response(404), response(503),
                response(503, mapOf("Retry-After" to listOf("60"))))) {
                val failure = ExoPlaybackException.createForSource(IOException(IOException(cause)), code)
                assertFalse("Connection code $code with HTTP ${cause.responseCode}", streamInterrupted(failure))
            }
        }
        assertFalse(streamInterrupted(ExoPlaybackException.createForSource(
            IOException("Connection timed out"), PlaybackException.ERROR_CODE_IO_UNSPECIFIED)))
    }
}

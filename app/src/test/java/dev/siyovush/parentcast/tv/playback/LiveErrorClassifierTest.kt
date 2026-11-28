package dev.siyovush.parentcast.tv.playback

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import dev.siyovush.parentcast.tv.iptv.LiveHttpGuard
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.SocketTimeoutException

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33], manifest = org.robolectric.annotation.Config.NONE)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class LiveErrorClassifierTest {
    @Test
    fun temporaryLiveNetworkFailureRetriesWithoutChangingOrdinaryOfflinePolicy() {
        val error = PlaybackException(
            "timeout", SocketTimeoutException(),
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        )
        assertEquals(OnlineRecovery.NETWORK, classifyPlaybackError(error, online = false, live = true).onlineRecovery)
        assertEquals(OnlineRecovery.NONE, classifyPlaybackError(error, online = false).onlineRecovery)
    }

    @Test
    fun liveRetriesOnlyTemporaryHttpStatusesAndNeverRefreshesVideoUrls() {
        listOf(408, 429, 500, 503).forEach { code ->
            val failure = classifyPlaybackError(httpError(code), online = false, live = true)
            assertEquals(code.toString(), OnlineRecovery.NETWORK, failure.onlineRecovery)
            assertFalse(failure.canRefresh)
        }
        listOf(400, 403, 404).forEach { code ->
            val failure = classifyPlaybackError(httpError(code), online = false, live = true)
            assertEquals(code.toString(), OnlineRecovery.NONE, failure.onlineRecovery)
            assertFalse(failure.canRefresh)
        }
    }

    @Test
    fun liveDecoderAndParserFailuresDoNotRetry() {
        val decoder = PlaybackException(
            "decoder", SocketTimeoutException(), PlaybackException.ERROR_CODE_DECODING_FAILED,
        )
        assertEquals(OnlineRecovery.NONE, classifyPlaybackError(decoder, online = false, live = true).onlineRecovery)
        val parserCause = androidx.media3.common.ParserException.createForUnsupportedContainerFeature("bad HLS")
        val parser = PlaybackException(
            "parser", parserCause, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        )
        assertEquals(OnlineRecovery.NONE, classifyPlaybackError(parser, online = false, live = true).onlineRecovery)
    }

    @Test
    fun actualGuardPolicyFailureInPlaybackCauseChainIsPermanent() {
        listOf("http://cdn.example/live.m3u8", "https://127.0.0.1/live.m3u8").forEach { url ->
            val policy = assertThrows(LiveHttpGuard.PolicyException::class.java) {
                LiveHttpGuard.requireSecureUrl(url.toHttpUrl())
            }
            val loadFailure = java.io.IOException("HLS playlist load", policy)
            val playback = PlaybackException(
                "HLS source", loadFailure, PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            )

            val failure = classifyPlaybackError(playback, online = false, live = true)

            assertEquals(url, OnlineRecovery.NONE, failure.onlineRecovery)
            assertEquals(url, PlaybackErrorKind.UNSUPPORTED, failure.kind)
            assertEquals(url, "LIVE_URL_POLICY", failure.diagnostic)
        }
    }

    private fun httpError(code: Int): PlaybackException {
        val cause = HttpDataSource.InvalidResponseCodeException(
            code, null, null, emptyMap(),
            DataSpec.Builder().setUri("https://cdn.example/live.m3u8").build(), byteArrayOf(),
        )
        return PlaybackException("HTTP $code", cause, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
    }
}

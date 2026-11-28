package dev.siyovush.parentcast.tv.iptv

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

class LiveConnectivityCheckerTest {
    private val spec = LiveStreamSpec("channel@SD", "stream", "https://cdn.example/live.m3u8")

    @Test
    fun successfulManifestCheckIsBoundedAndDoesNotClaimPlayback() {
        val requests = mutableListOf<Request>()
        val checker = checkerWith { request ->
            requests += request
            response(request, 200, "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=128000\n")
        }

        val result = checker.check(spec)

        assertEquals(StreamAvailability.AVAILABLE, result.availability)
        assertTrue(result.evidence.contains("Декодирование и воспроизведение не проверялись"))
        assertEquals(1, requests.size)
        assertEquals(spec.url, requests.single().url.toString())
        assertFalse(requests.single().headers.names().any {
            it.equals("Authorization", true) || it.equals("Cookie", true)
        })
    }

    @Test
    fun httpErrorsHtmlAndOversizeAreHonestFailures() {
        val statuses = listOf(404, 503)
        statuses.forEach { code ->
            val result = checkerWith { response(it, code, "failure") }.check(spec)
            assertEquals(StreamAvailability.UNAVAILABLE, result.availability)
            assertTrue(result.evidence.contains("HTTP $code"))
        }
        val html = checkerWith { response(it, 200, "<html>not HLS</html>") }.check(spec)
        assertEquals(StreamAvailability.UNAVAILABLE, html.availability)
        assertTrue(html.evidence.contains("#EXTM3U"))
        val large = LiveConnectivityChecker(
            OkHttpClient.Builder().addInterceptor { chain ->
                response(chain.request(), 200, "#EXTM3U\n0123456789")
            }.build(), maxBytes = 16,
        ).check(spec)
        assertEquals(StreamAvailability.UNAVAILABLE, large.availability)
        assertTrue(large.evidence.contains("16"))
    }

    @Test
    fun policyAndTimeoutFailuresDoNotLeakDetails() {
        val policy = checkerWith { throw LiveHttpGuard.PolicyException("private host and secret") }.check(spec)
        assertEquals(StreamAvailability.UNAVAILABLE, policy.availability)
        assertTrue(policy.evidence.contains("безопасности"))
        assertFalse(policy.evidence.contains("private host"))
        assertFalse(policy.evidence.contains("secret"))
        val timeout = checkerWith { throw SocketTimeoutException("secret timeout") }.check(spec)
        assertEquals(StreamAvailability.UNAVAILABLE, timeout.availability)
        assertFalse(timeout.evidence.contains("secret"))
    }

    private fun checkerWith(responder: (Request) -> Response): LiveConnectivityChecker =
        LiveConnectivityChecker(OkHttpClient.Builder().addInterceptor(
            Interceptor { chain -> responder(chain.request()) },
        ).build())

    private fun response(request: Request, code: Int, body: String): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("fixture")
        .body(body.toResponseBody())
        .build()
}

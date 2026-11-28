package dev.siyovush.parentcast.tv.iptv

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class IptvImportTransportTest {
    @Test
    fun emptyOversizeAndHttpErrorsAreNotSuccessfulUpdates() {
        assertEquals("EMPTY_RESPONSE", failure(""))
        assertEquals("RESPONSE_TOO_LARGE", failure("0123456789", maxBytes = 4))
        assertEquals("HTTP_503", failure("failure", code = 503))
    }

    @Test
    fun guardedPolicyFailureRemainsDistinct() {
        val transport = IptvImportTransport(OkHttpClient.Builder().addInterceptor(
            Interceptor { throw LiveHttpGuard.PolicyException("private target") },
        ).build())
        val error = assertThrows(IptvImportException::class.java) {
            transport.getText("https://cdn.example/data.json", 16)
        }
        assertEquals("UNSAFE_URL", error.code)
    }

    private fun failure(body: String, code: Int = 200, maxBytes: Int = 16): String {
        val transport = IptvImportTransport(OkHttpClient.Builder().addInterceptor(
            Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("fixture")
                    .body(body.toResponseBody())
                    .build()
            },
        ).build())
        val error = assertThrows(IptvImportException::class.java) {
            transport.getText("https://cdn.example/data.json", maxBytes)
        }
        return error.code
    }
}

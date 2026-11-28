package dev.siyovush.parentcast.tv.iptv

import okhttp3.Call
import okhttp3.Connection
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

class LiveHttpGuardTest {
    @Test
    fun clientHasGuardedDnsNoCookiesAndNoAutomaticRedirects() {
        val client = LiveHttpGuard.okHttpClient()
        assertTrue(client.dns is LiveHttpGuard.GuardedDns)
        assertSame(CookieJar.NO_COOKIES, client.cookieJar)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertTrue(client.interceptors.any { it is LiveHttpGuard.GuardedRedirectInterceptor })
    }

    @Test
    fun secureUrlRejectsSchemesCredentialsPortsFragmentsAndPrivateLiterals() {
        val rejected = listOf(
            "http://example.com/live.m3u8",
            "https://user:pass@example.com/live.m3u8",
            "https://example.com:444/live.m3u8",
            "https://example.com/live.m3u8#fragment",
            "https://127.0.0.1/live.m3u8",
            "https://2130706433/live.m3u8",
            "https://[::1]/live.m3u8",
            "https://[fc00::1]/live.m3u8",
        )
        rejected.forEach { url ->
            assertThrows(url, IOException::class.java) {
                LiveHttpGuard.requireSecureUrl(url.toHttpUrl())
            }
        }
        LiveHttpGuard.requireSecureUrl("https://example.com/live.m3u8".toHttpUrl())
        LiveHttpGuard.requireSecureUrl("https://8.8.8.8/live.m3u8".toHttpUrl())
    }

    @Test
    fun publicAddressPolicyRejectsSpecialUseIpv4AndIpv6() {
        val rejected = listOf(
            "0.0.0.0", "10.0.0.1", "100.64.0.1", "127.0.0.1", "169.254.1.1",
            "172.16.0.1", "192.0.0.1", "192.0.2.1", "192.88.99.1", "192.168.1.1",
            "198.18.0.1", "198.51.100.1", "203.0.113.1", "224.0.0.1", "240.0.0.1",
            "255.255.255.255", "::", "::1", "fc00::1", "fe80::1", "ff02::1",
            "100::1", "2001:1::1", "2001:db8::1", "2001:2::1",
            "2002:7f00:1::1", "64:ff9b::7f00:1", "64:ff9b:1::1",
        )
        rejected.forEach { address ->
            assertFalse(address, LiveHttpGuard.isPublicAddress(InetAddress.getByName(address)))
        }
        val mappedLoopback = ByteArray(16)
        mappedLoopback[10] = 0xFF.toByte()
        mappedLoopback[11] = 0xFF.toByte()
        mappedLoopback[12] = 127
        mappedLoopback[15] = 1
        assertFalse(LiveHttpGuard.isPublicAddress(Inet6Address.getByAddress(null, mappedLoopback, -1)))
        listOf("8.8.8.8", "1.1.1.1", "2606:4700:4700::1111").forEach {
            assertTrue(it, LiveHttpGuard.isPublicAddress(InetAddress.getByName(it)))
        }
    }

    @Test
    fun localUseNat64RejectsWhole48ForAddressLiteralAndDns() {
        val numeric = "64:ff9b:1:1234::a00:1"
        val address = InetAddress.getByName(numeric)
        assertFalse(LiveHttpGuard.isPublicAddress(address))
        assertThrows(LiveHttpGuard.PolicyException::class.java) {
            LiveHttpGuard.requireSecureUrl("https://[$numeric]/live.m3u8".toHttpUrl())
        }
        assertThrows(LiveHttpGuard.PolicyException::class.java) {
            LiveHttpGuard.GuardedDns { listOf(address) }.lookup("nat64.example")
        }
    }

    @Test
    fun dnsRejectsEmptyPrivateAndMixedAnswers() {
        assertThrows(IOException::class.java) { LiveHttpGuard.GuardedDns { emptyList() }.lookup("empty.example") }
        assertThrows(IOException::class.java) {
            LiveHttpGuard.GuardedDns { listOf(InetAddress.getByName("127.0.0.1")) }.lookup("private.example")
        }
        assertThrows(IOException::class.java) {
            LiveHttpGuard.GuardedDns {
                listOf(InetAddress.getByName("8.8.8.8"), InetAddress.getByName("10.0.0.1"))
            }.lookup("mixed.example")
        }
        val public = listOf(InetAddress.getByName("8.8.8.8"), InetAddress.getByName("1.1.1.1"))
        assertEquals(public, LiveHttpGuard.GuardedDns { public }.lookup("public.example"))
    }

    @Test
    fun everyHlsSubrequestPathPassesTheSameGuard() {
        val paths = listOf("/master.m3u8", "/variant.m3u8", "/audio.m3u8", "/segment.ts", "/init.mp4", "/encryption.key")
        paths.forEach { path ->
            val privateRequest = Request.Builder().url("https://127.0.0.1$path").build()
            val blocked = FakeChain(privateRequest) { request, _ -> response(request, 200) }
            assertThrows(path, IOException::class.java) {
                LiveHttpGuard.GuardedRedirectInterceptor(2).intercept(blocked)
            }
            assertTrue(blocked.requests.isEmpty())

            val publicRequest = Request.Builder().url("https://cdn.example$path").build()
            val allowed = FakeChain(publicRequest) { request, _ -> response(request, 200) }
            assertEquals(200, LiveHttpGuard.GuardedRedirectInterceptor(2).intercept(allowed).code)
            assertEquals(1, allowed.requests.size)
        }
    }

    @Test
    fun everyRedirectIsRevalidatedAndCredentialsAreNeverForwarded() {
        val initial = Request.Builder().url("https://origin.example/master.m3u8")
            .header("Authorization", "Bearer must-not-forward")
            .header("Proxy-Authorization", "must-not-forward")
            .header("Cookie", "session=must-not-forward")
            .header("Cookie2", "session=must-not-forward")
            .build()
        val chain = FakeChain(initial) { request, call ->
            if (call == 1) response(request, 302, "https://cdn.example/variant.m3u8") else response(request, 200)
        }

        assertEquals(200, LiveHttpGuard.GuardedRedirectInterceptor(4).intercept(chain).code)
        assertEquals(listOf("origin.example", "cdn.example"), chain.requests.map { it.url.host })
        chain.requests.forEach { request ->
            assertFalse(request.headers.names().any {
                it.equals("Authorization", true) || it.equals("Proxy-Authorization", true) ||
                    it.equals("Cookie", true) || it.equals("Cookie2", true)
            })
        }
    }

    @Test
    fun redirectsRejectHttpPrivateUserInfoPortsAndNestedSchemes() {
        val targets = listOf(
            "http://cdn.example/live.m3u8",
            "https://127.0.0.1/live.m3u8",
            "https://user@cdn.example/live.m3u8",
            "https://cdn.example:444/live.m3u8",
            "file:///etc/passwd",
            "data:text/plain,not-hls",
            "//127.0.0.1/live.m3u8",
        )
        targets.forEach { target ->
            val initial = Request.Builder().url("https://origin.example/master.m3u8").build()
            val chain = FakeChain(initial) { request, _ -> response(request, 302, target) }
            assertThrows(target, IOException::class.java) {
                LiveHttpGuard.GuardedRedirectInterceptor(4).intercept(chain)
            }
            assertEquals(target, 1, chain.requests.size)
        }
    }

    @Test
    fun redirectLimitIsBounded() {
        val initial = Request.Builder().url("https://origin.example/master.m3u8").build()
        val chain = FakeChain(initial) { request, _ -> response(request, 302, "/next.m3u8") }
        assertThrows(IOException::class.java) {
            LiveHttpGuard.GuardedRedirectInterceptor(2).intercept(chain)
        }
        assertEquals(3, chain.requests.size)
    }

    private fun response(request: Request, code: Int, location: String? = null): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("fixture")
            .body(byteArrayOf().toResponseBody())
            .apply { location?.let { header("Location", it) } }
            .build()
}

private class FakeChain(
    private val initial: Request,
    private val responder: (Request, Int) -> Response,
) : Interceptor.Chain {
    val requests = mutableListOf<Request>()
    override fun request(): Request = initial
    override fun proceed(request: Request): Response {
        requests += request
        return responder(request, requests.size)
    }
    override fun connection(): Connection? = null
    override fun call(): Call = throw UnsupportedOperationException()
    override fun connectTimeoutMillis(): Int = 1_000
    override fun readTimeoutMillis(): Int = 1_000
    override fun writeTimeoutMillis(): Int = 1_000
    override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
}

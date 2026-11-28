package dev.siyovush.parentcast.tv.iptv

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * Separate live IPTV transport: no YouTube cookies, no API tokens, no Authorization.
 * Every request (master/variant/media/audio/segment/key/init) passes the same checks:
 * HTTPS-only URL, no user info, default port, no private IP literals, DNS answers must
 * contain public addresses only (rebinding included), redirects are followed manually
 * with each target revalidated before any connection. Test fixtures add no bypass.
 */
object LiveHttpGuard {
    private const val MAX_REDIRECTS = 4

    class PolicyException(message: String, cause: Throwable? = null) : IOException(message, cause)

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun dataSourceFactory(userAgent: String = "ParentCast-IPTV/1.0"): DataSource.Factory =
        OkHttpDataSource.Factory(okHttpClient()).setUserAgent(userAgent)

    internal fun okHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .dns(GuardedDns())
        .cookieJar(okhttp3.CookieJar.NO_COOKIES)
        .addInterceptor(GuardedRedirectInterceptor(MAX_REDIRECTS))
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    fun requireSecureUrl(url: HttpUrl) {
        if (!url.isHttps) throw PolicyException("IPTV allows HTTPS only")
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw PolicyException("IPTV URL must not contain user info")
        }
        if (url.port != 443) throw PolicyException("IPTV allows the default HTTPS port only")
        if (url.fragment != null) throw PolicyException("IPTV URL must not contain a fragment")
        if (looksLikeIpLiteral(url.host)) {
            val literal = try {
                InetAddress.getByName(url.host)
            } catch (error: Exception) {
                throw PolicyException("Invalid IPTV IP literal", error)
            }
            if (!isPublicAddress(literal)) throw PolicyException("IPTV host must be a public address")
        }
    }

    fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) {
            return false
        }
        val bytes = address.address
        return when (bytes.size) {
            4 -> isPublicIpv4(bytes)
            16 -> isPublicIpv6(address, bytes)
            else -> false
        }
    }

    private fun isPublicIpv4(bytes: ByteArray): Boolean {
        val first = bytes[0].toInt() and 0xFF
        val second = bytes[1].toInt() and 0xFF
        val third = bytes[2].toInt() and 0xFF
        return when {
            first == 0 || first == 10 || first == 127 -> false
            first == 100 && second in 64..127 -> false
            first == 169 && second == 254 -> false
            first == 172 && second in 16..31 -> false
            first == 192 && second == 0 && third in setOf(0, 2) -> false
            first == 192 && second == 88 && third == 99 -> false
            first == 192 && second == 168 -> false
            first == 198 && second in setOf(18, 19) -> false
            first == 198 && second == 51 && third == 100 -> false
            first == 203 && second == 0 && third == 113 -> false
            first >= 224 -> false
            else -> true
        }
    }

    private fun isPublicIpv6(address: InetAddress, bytes: ByteArray): Boolean {
        if (address is Inet6Address && (bytes[0].toInt() and 0xFE) == 0xFC) return false
        if (bytes.take(10).all { it == 0.toByte() } && bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()) {
            return isPublicIpv4(bytes.copyOfRange(12, 16))
        }
        if (bytes.copyOfRange(0, 12).all { it == 0.toByte() }) return false
        if (bytes[0] == 0x20.toByte() && bytes[1] == 0x01.toByte() &&
            (bytes[2].toInt() and 0xFE) == 0
        ) return false
        if (bytes[0] == 0x20.toByte() && bytes[1] == 0x01.toByte() &&
            bytes[2] == 0x0D.toByte() && bytes[3] == 0xB8.toByte()
        ) return false
        if (bytes[0] == 0x20.toByte() && bytes[1] == 0x02.toByte()) {
            return isPublicIpv4(bytes.copyOfRange(2, 6))
        }
        if (bytes[0] == 0x01.toByte() && bytes.copyOfRange(1, 8).all { it == 0.toByte() }) return false
        if (bytes[0] == 0x00.toByte() && bytes[1] == 0x64.toByte() &&
            bytes[2] == 0xFF.toByte() && bytes[3] == 0x9B.toByte()
        ) {
            if (bytes[4] == 0x00.toByte() && bytes[5] == 0x01.toByte()) return false
            if (bytes.copyOfRange(4, 12).all { it == 0.toByte() }) {
                return isPublicIpv4(bytes.copyOfRange(12, 16))
            }
        }
        return true
    }

    private fun looksLikeIpLiteral(host: String): Boolean =
        host.contains(':') || Regex("[0-9.]+").matches(host)

    class GuardedDns(
        private val delegate: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    ) : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = delegate(hostname)
            if (addresses.isEmpty()) throw IOException("IPTV DNS returned no addresses")
            addresses.forEach { address ->
                if (!isPublicAddress(address)) {
                    throw PolicyException("IPTV host $hostname resolves to a non-public address")
                }
            }
            return addresses
        }
    }

    class GuardedRedirectInterceptor(private val maxRedirects: Int) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            var request = withoutCredentials(chain.request())
            requireSecureUrl(request.url)
            var redirects = 0
            while (true) {
                val response = chain.proceed(request)
                val location = response.header("Location")
                if (!response.isRedirect || location == null) return response
                response.close()
                if (++redirects > maxRedirects) throw PolicyException("Too many IPTV redirects")
                val target = request.url.resolve(location)
                    ?: throw PolicyException("Invalid IPTV redirect location")
                requireSecureUrl(target)
                request = withoutCredentials(request.newBuilder().url(target).build())
            }
        }

        private fun withoutCredentials(request: okhttp3.Request): okhttp3.Request = request.newBuilder()
            .removeHeader("Authorization")
            .removeHeader("Proxy-Authorization")
            .removeHeader("Cookie")
            .removeHeader("Cookie2")
            .build()
    }
}

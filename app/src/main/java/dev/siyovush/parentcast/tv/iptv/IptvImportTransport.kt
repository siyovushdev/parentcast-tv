package dev.siyovush.parentcast.tv.iptv

import okhttp3.Call
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

class IptvImportTransport(
    private val client: Call.Factory = LiveHttpGuard.okHttpClient().newBuilder()
        .callTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build(),
) {
    fun getText(url: String, maxBytes: Int): String = getStream(url, maxBytes) { input ->
        val output = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        input.copyTo(output)
        if (output.size() == 0) throw IptvImportException("EMPTY_RESPONSE")
        output.toString(Charsets.UTF_8)
    }

    fun <T> getStream(url: String, maxBytes: Int, reader: (InputStream) -> T): T {
        require(maxBytes in 1..64 * 1024 * 1024)
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/plain, application/x-mpegURL, application/vnd.apple.mpegurl")
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (response.code != 200) throw IptvImportException("HTTP_${response.code}")
                val body = response.body ?: throw IptvImportException("EMPTY_RESPONSE")
                return body.byteStream().use { input -> reader(BoundedInputStream(input, maxBytes)) }
            }
        } catch (error: IptvImportException) {
            throw error
        } catch (_: LiveHttpGuard.PolicyException) {
            throw IptvImportException("UNSAFE_URL")
        } catch (_: IOException) {
            throw IptvImportException("NETWORK_ERROR")
        }
    }
}

private class BoundedInputStream(input: InputStream, private val maxBytes: Int) : FilterInputStream(input) {
    private var count = 0

    override fun read(): Int {
        if (count >= maxBytes) {
            if (super.read() >= 0) throw IptvImportException("RESPONSE_TOO_LARGE")
            return -1
        }
        return super.read().also { if (it >= 0) count++ }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val read = super.read(buffer, offset, minOf(length, maxBytes + 1 - count))
        if (read > 0) {
            count += read
            if (count > maxBytes) throw IptvImportException("RESPONSE_TOO_LARGE")
        }
        return read
    }
}

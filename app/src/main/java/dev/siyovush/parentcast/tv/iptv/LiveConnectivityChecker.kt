package dev.siyovush.parentcast.tv.iptv

import okhttp3.Call
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

data class LiveCheckOutcome(
    val availability: StreamAvailability,
    val evidence: String,
)

class LiveConnectivityChecker(
    private val client: Call.Factory = LiveHttpGuard.okHttpClient().newBuilder()
        .callTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build(),
    private val maxBytes: Int = 64 * 1024,
) {
    init {
        require(maxBytes in 1..64 * 1024)
    }

    fun check(spec: LiveStreamSpec): LiveCheckOutcome {
        val request = Request.Builder()
            .url(spec.url)
            .header("Accept", "application/vnd.apple.mpegurl, application/x-mpegURL, text/plain")
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (response.code != 200) {
                    return@use LiveCheckOutcome(
                        StreamAvailability.UNAVAILABLE,
                        "Сервер вернул HTTP ${response.code} вместо 200. Плеер и программа не изменены.",
                    )
                }
                val body = response.body ?: return@use LiveCheckOutcome(
                    StreamAvailability.UNAVAILABLE,
                    "Сервер не вернул тело плейлиста. Плеер и программа не изменены.",
                )
                val bytes = readLimited(body.byteStream())
                when {
                    bytes.size > maxBytes -> LiveCheckOutcome(
                        StreamAvailability.UNAVAILABLE,
                        "Плейлист превышает $maxBytes байт. Чтение остановлено; плеер и программа не изменены.",
                    )
                    !bytes.toString(StandardCharsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                        .startsWith("#EXTM3U") -> LiveCheckOutcome(
                        StreamAvailability.UNAVAILABLE,
                        "Ответ не является HLS-плейлистом #EXTM3U. Плеер и программа не изменены.",
                    )
                    else -> LiveCheckOutcome(
                        StreamAvailability.AVAILABLE,
                        "HTTP 200; получен HLS-плейлист размером до $maxBytes байт. " +
                            "Декодирование и воспроизведение не проверялись.",
                    )
                }
            }
        } catch (_: LiveHttpGuard.PolicyException) {
            LiveCheckOutcome(
                StreamAvailability.UNAVAILABLE,
                "Адрес, DNS или перенаправление запрещены правилами безопасности. Плеер и программа не изменены.",
            )
        } catch (_: SocketTimeoutException) {
            LiveCheckOutcome(
                StreamAvailability.UNAVAILABLE,
                "Проверка не уложилась во время ожидания. Плеер и программа не изменены.",
            )
        } catch (_: IOException) {
            LiveCheckOutcome(
                StreamAvailability.UNAVAILABLE,
                "Не удалось получить плейлист. Проверьте сеть; плеер и программа не изменены.",
            )
        }
    }

    private fun readLimited(input: java.io.InputStream): ByteArray {
        val output = ByteArrayOutputStream(maxBytes + 1)
        val buffer = ByteArray(8_192)
        while (output.size() <= maxBytes) {
            val count = input.read(buffer, 0, minOf(buffer.size, maxBytes + 1 - output.size()))
            if (count < 0) break
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }
}

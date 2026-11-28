package dev.siyovush.parentcast.tv.iptv

import java.net.URI
import java.security.MessageDigest

class M3uCatalogAdapter(
    private val transport: IptvImportTransport,
) {
    fun fetch(url: String, query: IptvCatalogQuery): IptvImportBatch =
        parse(transport.getText(url, MAX_M3U_BYTES), query)

    fun parse(text: String, query: IptvCatalogQuery = IptvCatalogQuery()): IptvImportBatch {
        if (text.toByteArray().size > MAX_M3U_BYTES) throw IptvImportException("M3U_TOO_LARGE")
        val issues = ImportIssues()
        val channels = linkedMapOf<String, MutableChannel>()
        var current: M3uEntry? = null
        var records = 0

        fun flush() {
            val entry = current ?: return
            current = null
            records++
            if (records > 1_000) throw IptvImportException("RECORD_LIMIT")
            if (entry.url.isBlank()) {
                issues.add("URL_MISSING", null, "Запись EXTINF без URL пропущена")
                return
            }
            val rawId = entry.attributes["tvg-id"].orEmpty()
            val name = entry.attributes["tvg-name"].orEmpty().ifBlank { entry.name.ifBlank { rawId } }
            val channelId = if (ID_PATTERN.matches(rawId)) rawId else "m3u_" + sha256("$rawId|$name").take(16)
            val feedId = entry.attributes["tvg-feed"]?.takeIf { ID_PATTERN.matches(it) } ?: "main"
            val key = "$channelId@$feedId"
            val stream = try {
                IptvStream(stableStreamId("m3u", key, entry.url), entry.url)
            } catch (_: Exception) {
                issues.add("STREAM_REJECTED", key, "Поток отклонён: только публичный HTTPS HLS .m3u8")
                return
            }
            val candidate = try {
                IptvChannel(
                    id = channelId,
                    feedId = feedId,
                    name = entry.attributes["tvg-name"].orEmpty().ifBlank { name },
                    language = entry.attributes["tvg-language"]?.substringBefore(',')?.lowercase()
                        ?.takeIf { Regex("[a-z]{2,3}").matches(it) } ?: "und",
                    origin = ChannelOrigin.MANUAL,
                    description = entry.attributes["group-title"]?.takeIf { it.isNotBlank() }?.take(1000) ?: "M3U import",
                    streams = listOf(stream),
                    logoUrl = entry.attributes["tvg-logo"]?.takeIf(::safeHttpsResource),
                )
            } catch (_: Exception) {
                issues.add("CHANNEL_REJECTED", key, "Запись пропущена: некорректные идентификаторы или метаданные")
                return
            }
            val channel = channels.getOrPut(key) {
                MutableChannel(
                    id = candidate.id,
                    feedId = candidate.feedId,
                    name = candidate.name,
                    language = candidate.language,
                    description = candidate.description,
                    logoUrl = candidate.logoUrl,
                )
            }
            if (channel.streams.any { it.url == stream.url }) {
                issues.add("DUPLICATE_STREAM", key, "Повторный URL пропущен")
                return
            }
            if (channel.streams.size >= 20) {
                issues.add("CHANNEL_REJECTED", key, "Поток пропущен: в канале не более 20 потоков")
                return
            }
            channel.streams += stream
        }

        text.lineSequence().forEachIndexed { index, rawLine ->
            val line = rawLine.trim()
            if (line.length > 8_192) throw IptvImportException("LINE_TOO_LONG")
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    flush()
                    current = parseExtInf(line)
                }
                line.startsWith("#EXTM3U", ignoreCase = true) -> Unit
                line.startsWith("#") -> {
                    if (line.startsWith("#EXTVLCOPT", ignoreCase = true)) {
                        issues.add("DIRECTIVE_IGNORED", null, "EXTVLCOPT и внешние headers/cookies не выполняются")
                    } else {
                        issues.add("DIRECTIVE_IGNORED", null, "Неизвестная директива M3U пропущена")
                    }
                }
                else -> {
                    val entry = current
                    if (entry == null) {
                        issues.add("ORPHAN_URL", null, "URL вне EXTINF пропущен")
                    } else if (entry.url.isNotBlank()) {
                        issues.add("MULTIPLE_URLS", null, "Дополнительный URL одной записи пропущен")
                    } else {
                        entry.url = line
                    }
                }
            }
            if (index > 200_000) throw IptvImportException("LINE_LIMIT")
        }
        flush()

        val result = channels.values.map { channel ->
            IptvChannel(
                id = channel.id,
                feedId = channel.feedId,
                name = channel.name,
                language = channel.language,
                origin = ChannelOrigin.MANUAL,
                description = channel.description,
                streams = channel.streams,
                logoUrl = channel.logoUrl,
            )
        }.filter(query::matches).sortedWith(compareBy<IptvChannel> { it.name.lowercase() }.thenBy { it.key })
            .take(query.limit)
        if (result.isEmpty()) issues.add("EMPTY_IMPORT", null, "В M3U нет допустимых кандидатов")
        return IptvImportBatch(IptvCatalog(result), issues.items)
    }

    fun manual(name: String, language: String, url: String): IptvImportBatch = try {
        val channelKey = "manual_${sha256(url).take(16)}@main"
        val stream = IptvStream(stableStreamId("manual", channelKey, url), url)
        val channel = IptvChannel(
            id = channelKey.substringBefore('@'),
            feedId = "main",
            name = name.ifBlank { "Ручной канал" },
            language = language,
            origin = ChannelOrigin.MANUAL,
            description = "Добавлено родителем вручную",
            streams = listOf(stream),
        )
        IptvImportBatch(IptvCatalog(listOf(channel)))
    } catch (_: Exception) {
        throw IptvImportException("BAD_MANUAL_INPUT")
    }

    private fun parseExtInf(line: String): M3uEntry {
        val attributes = linkedMapOf<String, String>()
        ATTRIBUTE.findAll(line).forEach { match ->
            val key = match.groupValues[1]
            val value = match.groupValues[2]
            if (value.length <= 2048 && value.none(Character::isISOControl)) attributes[key] = value
        }
        val name = line.substringAfterLast(',', "").take(200)
        return M3uEntry(attributes.toMutableMap(), name)
    }

    private fun safeHttpsResource(value: String): Boolean {
        if (value.isBlank() || value.length > 2048) return false
        val uri = try { URI(value) } catch (_: Exception) { return false }
        return uri.scheme?.lowercase() == "https" && !uri.host.isNullOrEmpty() &&
            uri.rawUserInfo == null && uri.rawFragment == null && (uri.port == -1 || uri.port == 443)
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        const val MAX_M3U_BYTES = 256 * 1024
        private val ID_PATTERN = Regex("[A-Za-z0-9._-]{1,200}")
        private val ATTRIBUTE = Regex("([A-Za-z0-9_-]+)=\"([^\"]*)\"")
    }
}

private data class M3uEntry(
    val attributes: MutableMap<String, String>,
    val name: String,
    var url: String = "",
)

private data class MutableChannel(
    val id: String,
    val feedId: String,
    val name: String,
    val language: String,
    val description: String,
    val logoUrl: String?,
    val streams: MutableList<IptvStream> = mutableListOf(),
)

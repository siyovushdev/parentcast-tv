package dev.siyovush.parentcast.tv.iptv

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.JsonToken
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import java.util.PriorityQueue

class IptvOrgCatalogAdapter(
    private val transport: IptvImportTransport,
    private val nexus: NexusMetadataAdapter? = null,
    private val documentObserver: (IptvDocumentStats) -> Unit = {},
) {
    fun fetch(query: IptvCatalogQuery, approved: List<LiveStreamSpec>): IptvImportBatch {
        val batch = readCatalog(query) { url, onRecord ->
            var bytes = 0L
            var records = 0
            try {
                transport.getStream(url, MAX_DOCUMENT_BYTES) { stream ->
                    val counting = CountingInputStream(stream)
                    try {
                        IptvOrgJson.readArray(counting) { record ->
                            records++
                            onRecord(record)
                        }
                    } finally {
                        bytes = counting.count
                    }
                    documentObserver(IptvDocumentStats(url, bytes, records))
                }
            } catch (error: IptvImportException) {
                documentObserver(IptvDocumentStats(url, bytes, records,
                    error.code + (error.safeDetail?.let { ":$it" } ?: "")))
                throw error
            }
        }
        return nexus?.enrich(batch, approved) ?: batch
    }

    internal fun parse(
        channelsJson: String,
        feedsJson: String,
        streamsJson: String,
        logosJson: String,
        query: IptvCatalogQuery,
    ): IptvImportBatch {
        val sources = mapOf(CHANNELS_URL to channelsJson, FEEDS_URL to feedsJson,
            STREAMS_URL to streamsJson, LOGOS_URL to logosJson)
        return readCatalog(query) { url, onRecord ->
            IptvOrgJson.readArray(ByteArrayInputStream(sources.getValue(url).toByteArray(Charsets.UTF_8)), onRecord)
        }
    }

    private fun readCatalog(
        query: IptvCatalogQuery,
        read: (String, (Map<String, Any?>) -> Unit) -> Unit,
    ): IptvImportBatch {
        val issues = ImportIssues()
        val channels = mutableMapOf<String, ChannelMetadata>()
        read(CHANNELS_URL) { record ->
            val id = record.text("id")
            if (id.isNotBlank()) {
                channels[id] = ChannelMetadata(
                    name = record.text("name"),
                    closed = record["closed"] != null,
                    network = record.text("network"),
                    country = record.text("country"),
                    categories = record.strings("categories"),
                    notMarkedAdult = record["is_nsfw"] == false,
                    website = record.text("website").takeIf(::safeHttpsUrl),
                )
            }
        }
        val feeds = mutableListOf<FeedMetadata>()
        read(FEEDS_URL) { record ->
            feeds += FeedMetadata(
                channelId = record.text("channel"),
                feedId = record.text("id"),
                languages = record.strings("languages"),
            )
        }
        val streams = mutableMapOf<String, MutableList<StreamMetadata>>()
        var indexedUrlChars = 0
        read(STREAMS_URL) { record ->
            val channel = record.text("channel")
            val feed = record.text("feed")
            val url = record.text("url")
            val key = "$channel@$feed"
            if (channel.isBlank() || feed.isBlank()) return@read
            val entries = streams.getOrPut(key) { mutableListOf() }
            if (entries.size >= 20 || entries.any { it.url == url }) return@read
            if (indexedUrlChars + url.length > MAX_INDEXED_URL_CHARS) {
                issues.add("SOURCE_INDEX_LIMIT", key, "Слишком большой индекс адресов источника; часть потоков пропущена")
                return@read
            }
            indexedUrlChars += url.length
            entries += StreamMetadata(url, record.text("quality"))
        }
        val logos = mutableMapOf<String, String>()
        val defaultLogos = mutableMapOf<String, String>()
        read(LOGOS_URL) { record ->
            val channel = record.text("channel")
            val url = record.text("url")
            if (channel.isBlank() || record["in_use"] != true || !safeHttpsUrl(url)) return@read
            val feed = record.text("feed")
            if (feed.isBlank()) defaultLogos.putIfAbsent(channel, url)
            else logos.putIfAbsent("$channel@$feed", url)
        }
        val comparator = compareBy<IptvChannel> { it.name.lowercase() }.thenBy { it.key }
        val candidates = PriorityQueue<IptvChannel>(query.limit, comparator.reversed())
        var matchingFeeds = 0
        fun offer(channel: IptvChannel) {
            matchingFeeds++
            if (candidates.size < query.limit) candidates.add(channel)
            else if (comparator.compare(channel, candidates.peek()) < 0) {
                candidates.poll()
                candidates.add(channel)
            }
        }
        feeds.forEach { feed ->
            val channelId = feed.channelId
            val feedId = feed.feedId
            val key = "$channelId@$feedId"
            val metadata = channels[channelId]
            if (metadata == null) {
                issues.add("CHANNEL_METADATA_MISSING", key, "Канал пропущен: нет записи channels.json")
                return@forEach
            }
            if (query.kidsOnly && (!metadata.notMarkedAdult || "kids" !in metadata.categories)) return@forEach
            if (metadata.closed) {
                issues.add("CHANNEL_CLOSED", key, "Канал закрыт в источнике")
                return@forEach
            }
            val language = feed.languages.firstOrNull().takeUnless { it.isNullOrBlank() } ?: "und"
            val channelStreams = streams[key].orEmpty().mapNotNull { stream ->
                try {
                    IptvStream(id = stableStreamId("iptvorg", key, stream.url), url = stream.url, label = stream.quality)
                } catch (_: Exception) {
                    issues.add("STREAM_REJECTED", key, "Поток отклонён: только публичный HTTPS HLS .m3u8")
                    null
                }
            }
            if (channelStreams.isEmpty()) {
                issues.add("NO_VALID_STREAM", key, "Кандидат пропущен: нет допустимого HLS-потока")
                return@forEach
            }
            val channel = try {
                val description = buildString {
                    metadata.network.takeIf { it.isNotBlank() }?.let { append(it).append(" · ") }
                    metadata.country.takeIf { it.isNotBlank() }?.let { append(it).append(" · ") }
                    if (metadata.categories.isNotEmpty()) append(metadata.categories.joinToString(", "))
                    else append("Источник: IPTV-org")
                }.take(1000)
                IptvChannel(
                    id = channelId,
                    feedId = feedId,
                    name = metadata.name,
                    language = language,
                    origin = ChannelOrigin.IPTV_ORG,
                    advertising = Advertising.UNKNOWN,
                    description = description,
                    sourceUrl = metadata.website,
                    streams = channelStreams,
                    logoUrl = logos[key] ?: defaultLogos[channelId],
                )
            } catch (_: Exception) {
                issues.add("CHANNEL_REJECTED", key, "Канал отклонён: некорректные идентификаторы или метаданные")
                null
            }
            if (channel != null && query.matches(channel)) offer(channel)
        }
        val limited = candidates.sortedWith(comparator)
        if (query.kidsOnly && matchingFeeds > query.limit)
            issues.add("CATALOG_LIMIT", null, "Найдено $matchingFeeds записей. Показано ${query.limit}. Уточните запрос, чтобы увидеть остальные.")
        if (limited.isEmpty()) issues.add("EMPTY_IMPORT", null, "По запросу не найдено допустимых кандидатов")
        return IptvImportBatch(IptvCatalog(limited), issues.items)
    }

    private data class ChannelMetadata(
        val name: String,
        val closed: Boolean,
        val network: String,
        val country: String,
        val categories: List<String>,
        val notMarkedAdult: Boolean,
        val website: String?,
    )

    private data class FeedMetadata(val channelId: String, val feedId: String, val languages: List<String>)
    private data class StreamMetadata(val url: String, val quality: String)

    private fun safeHttpsUrl(value: String): Boolean {
        if (value.isBlank() || value.length > 2048) return false
        val uri = try { URI(value) } catch (_: Exception) { return false }
        return uri.scheme?.lowercase() == "https" && !uri.host.isNullOrEmpty() &&
            uri.rawUserInfo == null && uri.rawFragment == null && (uri.port == -1 || uri.port == 443)
    }

    companion object {
        const val CHANNELS_URL = "https://iptv-org.github.io/api/channels.json"
        const val FEEDS_URL = "https://iptv-org.github.io/api/feeds.json"
        const val STREAMS_URL = "https://iptv-org.github.io/api/streams.json"
        const val LOGOS_URL = "https://iptv-org.github.io/api/logos.json"
        const val MAX_DOCUMENT_BYTES = 64 * 1024 * 1024
        private const val MAX_INDEXED_URL_CHARS = 8 * 1024 * 1024
    }
}

data class IptvDocumentStats(val url: String, val bytes: Long, val records: Int, val error: String? = null)

internal object IptvOrgJson {
    const val MAX_RECORDS = 100_000
    private const val MAX_DEPTH = 16
    const val MAX_VALUE_CHARS = 8 * 1024
    private const val MAX_CHILDREN = 256

    fun readArray(input: InputStream, onRecord: (Map<String, Any?>) -> Unit): Int {
        val parser = JsonFactory().createParser(BoundedJsonReader(input, MAX_VALUE_CHARS))
        var records = 0
        try {
            if (parser.nextToken() != JsonToken.START_ARRAY) throw IptvImportException("INVALID_JSON")
            while (true) {
                when (val token = parser.nextToken()) {
                    JsonToken.END_ARRAY -> {
                        if (parser.nextToken() != null) throw IptvImportException("INVALID_JSON")
                        return records
                    }
                    null -> throw IptvImportException("INVALID_JSON")
                    else -> {
                        records++
                        if (records > MAX_RECORDS) throw IptvImportException("RECORD_LIMIT")
                        val record = readValue(parser, token, 1)
                        if (record !is Map<*, *>) throw IptvImportException("INVALID_JSON")
                        @Suppress("UNCHECKED_CAST")
                        onRecord(record as Map<String, Any?>)
                    }
                }
            }
        } catch (error: IptvImportException) {
            throw error
        } catch (_: JsonProcessingException) {
            throw IptvImportException("INVALID_JSON")
        } finally {
            parser.close()
        }
    }

    private fun readValue(parser: com.fasterxml.jackson.core.JsonParser, token: JsonToken, depth: Int): Any? {
        if (depth > MAX_DEPTH) throw IptvImportException("JSON_DEPTH_LIMIT")
        return when (token) {
            JsonToken.START_OBJECT -> {
                val value = LinkedHashMap<String, Any?>()
                while (true) {
                    when (parser.nextToken()) {
                        JsonToken.END_OBJECT -> break
                        JsonToken.FIELD_NAME -> {
                            if (value.size >= MAX_CHILDREN || parser.currentName.length > MAX_VALUE_CHARS) {
                                throw IptvImportException("FIELD_LIMIT")
                            }
                            val key = parser.currentName
                            value[key] = readValue(parser, parser.nextToken(), depth + 1)
                        }
                        else -> throw IptvImportException("INVALID_JSON")
                    }
                }
                value
            }
            JsonToken.START_ARRAY -> {
                val value = mutableListOf<Any?>()
                while (true) {
                    val child = parser.nextToken()
                    if (child == JsonToken.END_ARRAY) break
                    if (child == null || value.size >= MAX_CHILDREN) throw IptvImportException("FIELD_LIMIT")
                    value += readValue(parser, child, depth + 1)
                }
                value
            }
            JsonToken.VALUE_STRING, JsonToken.VALUE_NUMBER_INT, JsonToken.VALUE_NUMBER_FLOAT -> {
                if (parser.textLength > MAX_VALUE_CHARS) {
                    throw IptvImportException("FIELD_TOO_LONG", "${parser.currentName}:${parser.textLength}")
                }
                when (token) {
                    JsonToken.VALUE_STRING -> parser.text
                    JsonToken.VALUE_NUMBER_INT -> parser.longValue
                    else -> parser.doubleValue
                }
            }
            JsonToken.VALUE_TRUE -> true
            JsonToken.VALUE_FALSE -> false
            JsonToken.VALUE_NULL -> null
            else -> throw IptvImportException("INVALID_JSON")
        }
    }
}

private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
    var count = 0L
        private set

    override fun read(): Int = super.read().also { if (it >= 0) count++ }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        super.read(buffer, offset, length).also { if (it > 0) count += it }
}

internal fun stableStreamId(prefix: String, channelKey: String, url: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("$channelKey|$url".toByteArray())
        .joinToString("") { "%02x".format(it) }
    return "${prefix}_${digest.take(24)}"
}

internal class ImportIssues(initial: List<IptvImportIssue> = emptyList()) {
    val items = initial.take(500).toMutableList()
    private var truncated = false

    fun add(code: String, channelKey: String?, detail: String) {
        if (items.size < 500) {
            items += IptvImportIssue(code, detail, channelKey)
        } else if (!truncated) {
            truncated = true
            items += IptvImportIssue("ISSUES_TRUNCATED", "Показаны только первые 500 замечаний", null)
        }
    }
}

private fun Map<String, Any?>.text(key: String): String = this[key] as? String ?: ""

private fun Map<String, Any?>.strings(key: String): List<String> =
    (this[key] as? List<*>)?.filterIsInstance<String>() ?: emptyList()

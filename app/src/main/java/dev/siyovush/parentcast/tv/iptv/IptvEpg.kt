package dev.siyovush.parentcast.tv.iptv

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.zip.GZIPInputStream

private const val EPG_SOURCE_URL = "https://dearbulut.github.io/iptv/epg/guide.xml.gz"
private const val EPG_COMPRESSED_LIMIT = 16 * 1024 * 1024
private const val EPG_DECOMPRESSED_LIMIT = 64 * 1024 * 1024
private const val EPG_CACHE_LIMIT = 1024 * 1024
private const val EPG_MAX_PROGRAMMES = 250_000
private const val EPG_CACHE_PROGRAMMES = 2_000
private const val EPG_CACHE_CHANNELS = 200
private const val EPG_CACHE_TTL_MS = 6 * 60 * 60 * 1000L

class IptvEpgException(val code: String) : RuntimeException(code)

data class EpgProgramme(
    val channelKey: String,
    val title: String,
    val startMs: Long,
    val stopMs: Long,
) {
    init {
        require(channelKey.length <= 300 && channelKey.isNotBlank())
        require(title.isNotBlank() && title.length <= 300 && title.none(Character::isISOControl))
        require(startMs >= 0 && stopMs > startMs && stopMs - startMs <= 86_400_000L)
    }
}

data class IptvEpgStats(
    val compressedBytes: Int,
    val compressedSha256: String,
    val decompressedBytes: Int,
    val decompressedSha256: String,
    val channels: Int,
    val programmes: Int,
    val matchedChannels: Int,
    val matchedProgrammes: Int,
    val invalidProgrammes: Int,
    val minStartMs: Long?,
    val maxStopMs: Long?,
)

data class IptvEpgFetchResult(
    val programmes: List<EpgProgramme>,
    val stats: IptvEpgStats,
)

class IptvEpgFetcher(
    private val transport: IptvImportTransport = IptvImportTransport(),
    private val sourceUrl: String = EPG_SOURCE_URL,
) {
    fun fetch(selectedChannels: Set<String>, nowMs: Long): IptvEpgFetchResult {
        require(selectedChannels.size <= 2_000)
        if (sourceUrl != EPG_SOURCE_URL) throw IptvEpgException("SOURCE_NOT_ALLOWED")
        LiveHttpGuard.requireSecureUrl(sourceUrl.toHttpUrl())
        return transport.getStream(sourceUrl, EPG_COMPRESSED_LIMIT) { network ->
            parseCompressed(network, selectedChannels, nowMs)
        }
    }

    internal fun parseCompressed(network: InputStream, selectedChannels: Set<String>, nowMs: Long): IptvEpgFetchResult {
        val compressed = CountingDigestInputStream(network)
        val pushback = PushbackInputStream(compressed, 2)
        val signature = pushback.readNBytes(2)
        pushback.unread(signature)
        val decompressed = if (signature.size == 2 &&
            signature[0] == 0x1f.toByte() && signature[1] == 0x8b.toByte()
        ) {
            GZIPInputStream(pushback)
        } else {
            pushback
        }
        val bounded = EpgBoundedInputStream(decompressed, EPG_DECOMPRESSED_LIMIT)
        val counted = CountingDigestInputStream(bounded)
        val parsed = IptvEpgXml.parse(counted, selectedChannels, nowMs)
        return IptvEpgFetchResult(
            parsed.first,
            IptvEpgStats(
                compressedBytes = compressed.count,
                compressedSha256 = compressed.digest(),
                decompressedBytes = counted.count,
                decompressedSha256 = counted.digest(),
                channels = parsed.second.channels,
                programmes = parsed.second.programmes,
                matchedChannels = parsed.second.matchedChannels,
                matchedProgrammes = parsed.second.matchedProgrammes,
                invalidProgrammes = parsed.second.invalidProgrammes,
                minStartMs = parsed.second.minStartMs,
                maxStopMs = parsed.second.maxStopMs,
            ),
        )
    }
}

internal data class EpgXmlStats(
    var channels: Int = 0,
    var programmes: Int = 0,
    var matchedChannels: Int = 0,
    var matchedProgrammes: Int = 0,
    var invalidProgrammes: Int = 0,
    var minStartMs: Long? = null,
    var maxStopMs: Long? = null,
)

internal object IptvEpgXml {
    fun parse(input: InputStream, selected: Set<String>, nowMs: Long): Pair<List<EpgProgramme>, EpgXmlStats> {
        val safe = XmlTokenLimitInputStream(DtdRejectingInputStream(input))
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = false
        factory.isValidating = false
        val parser = factory.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        try {
            parser.setInput(safe, StandardCharsets.UTF_8.name())
        } catch (error: Exception) {
            throw xmlError(error)
        }
        val stats = EpgXmlStats()
        val channelIds = mutableSetOf<String>()
        val matchedIds = mutableSetOf<String>()
        val cached = mutableListOf<EpgProgramme>()
        var event = try {
            parser.eventType
        } catch (error: Exception) {
            throw xmlError(error)
        }
        var depth = 0
        var sawRoot = false
        var programmeKey: String? = null
        var programmeStart: String? = null
        var programmeStop: String? = null
        var programmeTitle: String? = null
        try {
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        depth++
                        if (depth > 8) throw IptvEpgException("XML_DEPTH_LIMIT")
                        when (parser.name) {
                            "tv" -> if (depth == 1) sawRoot = true
                            "channel" -> {
                                val id = parser.getAttributeValue(null, "id").orEmpty()
                                if (id.isBlank() || id.length > 300) throw IptvEpgException("INVALID_XML")
                                channelIds += id
                                if (channelIds.size > 100_000) throw IptvEpgException("RECORD_LIMIT")
                                stats.channels = channelIds.size
                            }
                            "programme" -> {
                                stats.programmes++
                                if (stats.programmes > EPG_MAX_PROGRAMMES) {
                                    throw IptvEpgException("RECORD_LIMIT")
                                }
                                programmeKey = parser.getAttributeValue(null, "channel")
                                programmeStart = parser.getAttributeValue(null, "start")
                                programmeStop = parser.getAttributeValue(null, "stop")
                                programmeTitle = null
                            }
                            "title" -> if (programmeKey != null && programmeTitle == null) {
                                programmeTitle = parser.nextText()
                                depth--
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name == "programme" && programmeKey != null) {
                            val start = parseTime(programmeStart)
                            val stop = parseTime(programmeStop)
                            val title = programmeTitle?.trim().orEmpty()
                            val valid = start != null && stop != null && stop > start &&
                                stop - start <= 86_400_000L && title.isNotBlank() && title.length <= 300 &&
                                title.none(Character::isISOControl)
                            if (!valid) {
                                stats.invalidProgrammes++
                            } else {
                                stats.minStartMs = minOf(stats.minStartMs ?: Long.MAX_VALUE, start!!)
                                stats.maxStopMs = maxOf(stats.maxStopMs ?: Long.MIN_VALUE, stop!!)
                                if (programmeKey in selected) {
                                    stats.matchedProgrammes++
                                    if (matchedIds.add(programmeKey!!)) {
                                        if (matchedIds.size > EPG_CACHE_CHANNELS) {
                                            throw IptvEpgException("CACHE_LIMIT")
                                        }
                                        stats.matchedChannels = matchedIds.size
                                    }
                                    if (stop > nowMs - 86_400_000L && start < nowMs + 172_800_000L) {
                                        cached += EpgProgramme(programmeKey!!, title, start, stop)
                                        if (cached.size > EPG_CACHE_PROGRAMMES) {
                                            throw IptvEpgException("CACHE_LIMIT")
                                        }
                                    }
                                }
                            }
                            programmeKey = null
                            programmeStart = null
                            programmeStop = null
                            programmeTitle = null
                        }
                        depth--
                    }
                }
                event = parser.next()
            }
        } catch (error: IptvEpgException) {
            throw error
        } catch (error: Exception) {
            throw xmlError(error)
        }
        if (!sawRoot || depth != 0) throw IptvEpgException("INVALID_XML")
        return cached.sortedWith(compareBy(EpgProgramme::channelKey, EpgProgramme::startMs)) to stats
    }

    private fun xmlError(error: Exception): IptvEpgException {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is IptvEpgException) return cause
            for (code in listOf("DTD_FORBIDDEN", "TOKEN_TOO_LONG", "NAME_TOO_LONG", "DECOMPRESSED_TOO_LARGE")) {
                if (cause.message?.contains(code) == true) return IptvEpgException(code)
            }
            cause = cause.cause
        }
        return IptvEpgException("INVALID_XML").apply { initCause(error) }
    }

    private fun parseTime(raw: String?): Long? {
        val value = raw?.trim()?.takeIf { it.length in 16..32 } ?: return null
        val format = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.ROOT)
        format.isLenient = false
        val position = ParsePosition(0)
        val parsed = format.parse(value, position) ?: return null
        return if (position.index == value.length) parsed.time else null
    }
}

data class EpgCache(
    val fetchedAtMs: Long,
    val programmes: List<EpgProgramme>,
) {
    init {
        require(fetchedAtMs > 0 && programmes.size <= EPG_CACHE_PROGRAMMES)
    }
}

interface IptvEpgStore {
    fun read(): EpgCache?
    fun write(cache: EpgCache)
}

class AtomicIptvEpgStore(private val file: File) : IptvEpgStore {
    @Synchronized
    override fun read(): EpgCache? {
        if (!file.isFile) return null
        if (file.length() > EPG_CACHE_LIMIT) throw IptvEpgException("CACHE_LIMIT")
        return decodeEpgCache(String(file.readBytes(), StandardCharsets.UTF_8))
    }

    @Synchronized
    override fun write(cache: EpgCache) {
        val bytes = encodeEpgCache(cache).toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > EPG_CACHE_LIMIT) throw IptvEpgException("CACHE_LIMIT")
        val target = file.toPath().toAbsolutePath()
        val parent = target.parent ?: throw IllegalArgumentException("EPG cache has no parent")
        Files.createDirectories(parent)
        val temporary = Files.createTempFile(parent, file.name, ".tmp")
        try {
            FileOutputStream(temporary.toFile()).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}

private fun encodeEpgCache(cache: EpgCache): String = JSONObject()
    .put("version", 1)
    .put("fetchedAtMs", cache.fetchedAtMs)
    .put("programmes", JSONArray().apply {
        cache.programmes.forEach { programme ->
            put(JSONObject().put("channelKey", programme.channelKey).put("title", programme.title)
                .put("startMs", programme.startMs).put("stopMs", programme.stopMs))
        }
    }).toString()

private fun decodeEpgCache(serialized: String): EpgCache {
    val root = JSONObject(serialized)
    if (root.getInt("version") != 1) throw IptvEpgException("CACHE_INVALID")
    val programmes = root.getJSONArray("programmes")
    if (programmes.length() > EPG_CACHE_PROGRAMMES) throw IptvEpgException("CACHE_LIMIT")
    return EpgCache(
        root.getLong("fetchedAtMs"),
        List(programmes.length()) { index ->
            val item = programmes.getJSONObject(index)
            EpgProgramme(item.getString("channelKey"), item.getString("title"),
                item.getLong("startMs"), item.getLong("stopMs"))
        },
    )
}

enum class EpgRefreshStatus { SUCCESS, EMPTY, ERROR }

class IptvEpgManager(
    private val store: IptvEpgStore,
    private val fetch: (Set<String>, Long) -> IptvEpgFetchResult,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(file: File, fetcher: IptvEpgFetcher = IptvEpgFetcher()) : this(
        AtomicIptvEpgStore(file), fetcher::fetch,
    )

    private data class State(
        val cache: EpgCache?,
        val lastError: String?,
        val lastAttemptAtMs: Long,
        val lastStatus: EpgRefreshStatus?,
    )

    private val refreshLock = Any()

    @Volatile
    var lastFetchStats: IptvEpgStats? = null
        private set

    @Volatile
    private var state = try {
        State(store.read(), null, 0L, null)
    } catch (_: Exception) {
        State(null, "CACHE_READ_ERROR", 0L, EpgRefreshStatus.ERROR)
    }

    fun refresh(selectedChannels: Set<String>): EpgRefreshStatus = synchronized(refreshLock) {
        if (selectedChannels.isEmpty()) {
            state = state.copy(lastError = "NO_APPROVED_CHANNELS", lastAttemptAtMs = clock(),
                lastStatus = EpgRefreshStatus.EMPTY)
            return@synchronized EpgRefreshStatus.EMPTY
        }
        try {
            val fetched = fetch(selectedChannels, clock())
            val cache = EpgCache(clock(), fetched.programmes)
            store.write(cache)
            lastFetchStats = fetched.stats
            state = State(cache, null, clock(), EpgRefreshStatus.SUCCESS)
            EpgRefreshStatus.SUCCESS
        } catch (error: Exception) {
            val code = when (error) {
                is IptvImportException -> error.code
                is IptvEpgException -> error.code
                else -> "CACHE_WRITE_ERROR"
            }
            state = state.copy(lastError = code, lastAttemptAtMs = clock(), lastStatus = EpgRefreshStatus.ERROR)
            EpgRefreshStatus.ERROR
        }
    }

    fun channelJson(channelKey: String): JSONObject {
        val current = state
        val now = clock()
        val cache = current.cache
        val fresh = cache != null && now >= cache.fetchedAtMs - 300_000L &&
            now - cache.fetchedAtMs <= EPG_CACHE_TTL_MS
        val programmes = if (fresh) {
            cache!!.programmes.filter { it.channelKey == channelKey }.sortedBy { it.startMs }
        } else {
            emptyList()
        }
        val currentProgramme = programmes.firstOrNull { it.startMs <= now && now < it.stopMs }
        val next = programmes.firstOrNull { it.startMs > now }
        return JSONObject()
            .put("available", currentProgramme != null)
            .put("current", currentProgramme?.let(::programmeJson) ?: JSONObject.NULL)
            .put("next", next?.let(::programmeJson) ?: JSONObject.NULL)
            .put("fetchedAtMs", cache?.fetchedAtMs ?: JSONObject.NULL)
            .put("stale", cache != null && !fresh)
            .put("message", if (currentProgramme == null) "Программа недоступна" else JSONObject.NULL)
    }

    fun statusJson(): JSONObject {
        val current = state
        return JSONObject()
            .put("status", current.lastStatus?.name ?: "NEVER")
            .put("error", current.lastError ?: JSONObject.NULL)
            .put("lastAttemptAtMs", current.lastAttemptAtMs)
            .put("fetchedAtMs", current.cache?.fetchedAtMs ?: JSONObject.NULL)
            .put("cachedProgrammes", current.cache?.programmes?.size ?: 0)
            .put("source", EPG_SOURCE_URL)
    }

    private fun programmeJson(programme: EpgProgramme): JSONObject = JSONObject()
        .put("title", programme.title)
        .put("startMs", programme.startMs)
        .put("stopMs", programme.stopMs)
}

private class EpgBoundedInputStream(input: InputStream, private val maxBytes: Int) : FilterInputStream(input) {
    private var count = 0
    override fun read(): Int {
        if (count >= maxBytes) {
            if (super.read() >= 0) throw IptvEpgException("DECOMPRESSED_TOO_LARGE")
            return -1
        }
        return super.read().also { if (it >= 0) count++ }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val read = super.read(buffer, offset, minOf(length, maxBytes + 1 - count))
        if (read > 0) {
            count += read
            if (count > maxBytes) throw IptvEpgException("DECOMPRESSED_TOO_LARGE")
        }
        return read
    }
}

private class CountingDigestInputStream(input: InputStream) : FilterInputStream(input) {
    private val digest = MessageDigest.getInstance("SHA-256")
    var count = 0
        private set

    override fun read(): Int = super.read().also { value ->
        if (value >= 0) {
            count++
            digest.update(value.toByte())
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        super.read(buffer, offset, length).also { read ->
            if (read > 0) {
                count += read
                digest.update(buffer, offset, read)
            }
        }

    fun digest(): String = digest.digest().joinToString("") { "%02x".format(it) }
}

private class DtdRejectingInputStream(input: InputStream) : FilterInputStream(input) {
    private val window = StringBuilder()

    override fun read(): Int {
        val value = super.read()
        if (value >= 0) inspect(value.toChar())
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = super.read(buffer, offset, length)
        if (read > 0) {
            for (index in offset until offset + read) inspect(buffer[index].toInt().toChar())
        }
        return read
    }

    private fun inspect(char: Char) {
        window.append(char.uppercaseChar())
        if (window.length > 16) window.deleteAt(0)
        if (window.contains("<!DOCTYPE") || window.contains("<!ENTITY")) {
            throw IptvEpgException("DTD_FORBIDDEN")
        }
    }
}

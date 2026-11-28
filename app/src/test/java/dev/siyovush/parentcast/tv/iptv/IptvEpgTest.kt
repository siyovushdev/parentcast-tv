package dev.siyovush.parentcast.tv.iptv

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.zip.GZIPOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class IptvEpgTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now = Instant.parse("2026-11-09T12:00:00Z").toEpochMilli()
    private val key = "PBSKids.us@SD"

    @Test fun exactMappingTimezoneCurrentNextAndGaps() {
        val xml = """
            <tv><channel id="$key"/><channel id="Other.us@SD"/>
            <programme channel="$key" start="20261109110000 +0000" stop="20261109130000 +0000"><title>Current</title></programme>
            <programme channel="$key" start="20261109160000 +0300" stop="20261109170000 +0300"><title>Next</title></programme>
            <programme channel="Other.us@SD" start="20261109110000 +0000" stop="20261109130000 +0000"><title>Wrong channel</title></programme>
            </tv>
        """.trimIndent()
        val parsed = IptvEpgXml.parse(ByteArrayInputStream(xml.toByteArray()), setOf(key), now)
        assertEquals(listOf("Current", "Next"), parsed.first.map { it.title })
        assertEquals(2, parsed.second.channels)
        assertEquals(3, parsed.second.programmes)
        assertEquals(1, parsed.second.matchedChannels)
        assertEquals(2, parsed.second.matchedProgrammes)
        assertEquals("2026-11-09T11:00:00Z", Instant.ofEpochMilli(parsed.first[0].startMs).toString())
        assertEquals("2026-11-09T13:00:00Z", Instant.ofEpochMilli(parsed.first[1].startMs).toString())

        val manager = IptvEpgManager(MemoryEpgStore(), { _, _ -> result(parsed.first) }, { now })
        assertEquals(EpgRefreshStatus.SUCCESS, manager.refresh(setOf(key)))
        val epg = manager.channelJson(key)
        assertEquals("Current", epg.getJSONObject("current").getString("title"))
        assertEquals("Next", epg.getJSONObject("next").getString("title"))
        assertTrue(manager.channelJson("Other.us@SD").isNull("current"))
        assertEquals("Программа недоступна", manager.channelJson("Other.us@SD").getString("message"))
        assertEquals(EpgRefreshStatus.EMPTY, IptvEpgManager(MemoryEpgStore(), { _, _ -> error("No fetch") }, { now })
            .refresh(emptySet()))
    }

    @Test fun staleCacheAndMissingCurrentAreNeverPresentedAsLiveProgramme() {
        val current = programme(key, "Old but timed", now - 3_600_000, now + 3_600_000)
        val store = MemoryEpgStore(EpgCache(now - 21_600_001L, listOf(current)))
        val manager = IptvEpgManager(store, { _, _ -> error("No refresh expected") }, { now })
        val epg = manager.channelJson(key)
        assertTrue(epg.getBoolean("stale"))
        assertFalse(epg.getBoolean("available"))
        assertTrue(epg.isNull("current"))
        assertEquals("Программа недоступна", epg.getString("message"))

        val gap = IptvEpgManager(MemoryEpgStore(EpgCache(now, listOf(
            programme(key, "Future", now + 3_600_000, now + 7_200_000),
        ))), { _, _ -> error("No refresh expected") }, { now }).channelJson(key)
        assertFalse(gap.getBoolean("available"))
        assertTrue(gap.isNull("current"))
        assertEquals("Future", gap.getJSONObject("next").getString("title"))
    }

    @Test fun dtdXxeMalformedAndDeepXmlAreRejected() {
        val dtd = """<!DOCTYPE tv [<!ENTITY xxe SYSTEM "https://example.invalid/secret">]><tv><programme><title>&xxe;</title></programme></tv>"""
        val error = assertThrows(IptvEpgException::class.java) {
            IptvEpgXml.parse(ByteArrayInputStream(dtd.toByteArray()), setOf(key), now)
        }
        assertEquals("DTD_FORBIDDEN", error.code)
        assertThrows(IptvEpgException::class.java) {
            IptvEpgXml.parse(ByteArrayInputStream("<tv><broken></tv>".toByteArray()), setOf(key), now)
        }
        val deep = "<tv><a><b><c><d><e><f><g><h></h></g></f></e></d></c></b></a></tv>"
        val depth = assertThrows(IptvEpgException::class.java) {
            IptvEpgXml.parse(ByteArrayInputStream(deep.toByteArray()), setOf(key), now)
        }
        assertEquals("XML_DEPTH_LIMIT", depth.code)
    }

    @Test fun gzipProductionParserChecksHashesAndExactContent() {
        val xml = "<tv><channel id=\"$key\"/><programme channel=\"$key\" start=\"20261109110000 +0000\" stop=\"20261109130000 +0000\"><title>Gzip current</title></programme></tv>"
        val compressed = gzip(xml.toByteArray())
        val result = IptvEpgFetcher().parseCompressed(ByteArrayInputStream(compressed), setOf(key), now)
        assertEquals("Gzip current", result.programmes.single().title)
        assertEquals(compressed.size, result.stats.compressedBytes)
        assertEquals(xml.toByteArray().size, result.stats.decompressedBytes)
        assertEquals(sha256(compressed), result.stats.compressedSha256)
        assertEquals(sha256(xml.toByteArray()), result.stats.decompressedSha256)
        assertEquals(1, result.stats.matchedProgrammes)
    }

    @Test fun gzipBombStopsAtDecompressedLimit() {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { gzip ->
            gzip.write("<tv>".toByteArray())
            val chunk = ByteArray(8_000) { ' '.code.toByte() }
            repeat(9_000) {
                gzip.write("<!--".toByteArray())
                gzip.write(chunk)
                gzip.write("-->".toByteArray())
            }
            gzip.write("</tv>".toByteArray())
        }
        val error = assertThrows(IptvEpgException::class.java) {
            IptvEpgFetcher().parseCompressed(ByteArrayInputStream(output.toByteArray()), setOf(key), now)
        }
        assertEquals("DECOMPRESSED_TOO_LARGE", error.code)
    }

    @Test fun failedRefreshAndAtomicFailureKeepPreviousGoodCache() {
        val good = programme(key, "Trusted", now - 1000, now + 100_000)
        val file = temporary.newFile("epg.json")
        val atomic = AtomicIptvEpgStore(file)
        atomic.write(EpgCache(now, listOf(good)))
        val failing = FailingEpgStore(atomic)
        val manager = IptvEpgManager(failing, { _, _ -> throw IptvImportException("HTTP_404") }, { now })
        assertEquals(EpgRefreshStatus.ERROR, manager.refresh(setOf(key)))
        assertEquals("Trusted", manager.channelJson(key).getJSONObject("current").getString("title"))
        assertEquals("HTTP_404", manager.statusJson().getString("error"))
        assertEquals("Trusted", atomic.read()!!.programmes.single().title)

        failing.failWrites = true
        val replacement = IptvEpgManager(failing, { _, _ ->
            result(listOf(programme(key, "Untrusted replacement", now - 1000, now + 100_000)))
        }, { now })
        assertEquals(EpgRefreshStatus.ERROR, replacement.refresh(setOf(key)))
        assertEquals("CACHE_WRITE_ERROR", replacement.statusJson().getString("error"))
        assertEquals("Trusted", replacement.channelJson(key).getJSONObject("current").getString("title"))
        assertEquals("Trusted", atomic.read()!!.programmes.single().title)
    }

    @Test fun invalidProgrammeCountsAndSourceWhitelistAreExplicit() {
        val xml = """
            <tv><channel id="$key"/>
            <programme channel="$key" start="bad" stop="20261109130000 +0000"><title>Bad time</title></programme>
            <programme channel="$key" start="20261109110000 +0000" stop="20261109130000 +0000"><title></title></programme>
            </tv>
        """.trimIndent()
        val parsed = IptvEpgXml.parse(ByteArrayInputStream(xml.toByteArray()), setOf(key), now)
        assertTrue(parsed.first.isEmpty())
        assertEquals(2, parsed.second.invalidProgrammes)
        val rejected = assertThrows(IptvEpgException::class.java) {
            IptvEpgFetcher(sourceUrl = "https://example.com/guide.xml.gz").fetch(setOf(key), now)
        }
        assertEquals("SOURCE_NOT_ALLOWED", rejected.code)
    }

    private fun programme(channel: String, title: String, start: Long, stop: Long) =
        EpgProgramme(channel, title, start, stop)

    private fun result(programmes: List<EpgProgramme>) = IptvEpgFetchResult(
        programmes,
        IptvEpgStats(0, "", 0, "", 0, 0, 0, 0, 0, null, null),
    )

    private fun gzip(data: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(data) }
        return output.toByteArray()
    }

    private fun sha256(data: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(data).joinToString("") { "%02x".format(it) }
}

private class MemoryEpgStore(private var value: EpgCache? = null) : IptvEpgStore {
    override fun read(): EpgCache? = value
    override fun write(cache: EpgCache) { value = cache }
}

private class FailingEpgStore(private val delegate: AtomicIptvEpgStore) : IptvEpgStore {
    var failWrites = false
    override fun read(): EpgCache? = delegate.read()
    override fun write(cache: EpgCache) {
        if (failWrites) throw IOException("synthetic EPG write failure")
        delegate.write(cache)
    }
}

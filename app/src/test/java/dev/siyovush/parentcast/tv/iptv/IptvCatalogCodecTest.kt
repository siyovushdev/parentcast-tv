package dev.siyovush.parentcast.tv.iptv

import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class IptvCatalogCodecTest {
    private val stream = IptvStream(
        id = "s1",
        url = "https://cdn.example.com/live/main.m3u8",
        approved = true,
        check = StreamCheck(StreamAvailability.AVAILABLE, 1_762_000_000_000L, "Ubuntu: HTTP 200, #EXTM3U"),
        label = "основной",
    )
    private val channel = IptvChannel(
        id = "RadostMoya.ru",
        feedId = "SD",
        name = "Радость моя",
        language = "ru",
        origin = ChannelOrigin.IPTV_ORG,
        advertising = Advertising.UNKNOWN,
        description = "Семейный образовательный канал",
        sourceUrl = "https://radostmoya.ru/",
        streams = listOf(stream),
        notes = "Православная направленность",
        favorite = true,
    )

    @Test
    fun fullCatalogRoundTrips() {
        val catalog = IptvCatalog(listOf(channel))

        assertEquals(catalog, IptvCatalogCodec.decode(IptvCatalogCodec.encode(catalog)))
    }

    @Test
    fun emptyCatalogRoundTrips() {
        assertEquals(IptvCatalog.Empty, IptvCatalogCodec.decode(IptvCatalogCodec.encode(IptvCatalog.Empty)))
    }

    @Test
    fun missingOptionalFieldsUseSafeDefaults() {
        val serialized = """
            {"version":1,"channels":[{"id":"Example.ru","name":"Example","streams":[
            {"id":"s1","url":"https://cdn.example.com/live/main.m3u8"}]}]}
        """.trimIndent()

        val decoded = IptvCatalogCodec.decode(serialized).channels.single()

        assertEquals("main", decoded.feedId)
        assertEquals("und", decoded.language)
        assertEquals(ChannelOrigin.MANUAL, decoded.origin)
        assertEquals(Advertising.UNKNOWN, decoded.advertising)
        assertFalse(decoded.favorite)
        assertFalse(decoded.streams.single().approved)
        assertNull(decoded.streams.single().check)
        assertEquals(StreamFormat.HLS, decoded.streams.single().format)
    }

    @Test
    fun multipleChannelsFeedsAndStreamsRoundTrip() {
        val backup = stream.copy(
            id = "s2",
            url = "https://cdn.example.com/live/backup.m3u8",
            check = null,
            label = "резерв",
        )
        val second = channel.copy(
            id = "PBSKids.us",
            feedId = "HD",
            name = "PBS Kids",
            language = "en",
            streams = listOf(stream.copy(approved = false, check = null), backup),
            favorite = false,
            notes = "",
        )
        val third = channel.copy(
            id = "SpacetoonArabic.ae",
            name = "Spacetoon Arabic",
            language = "ar",
            streams = emptyList(),
        )
        val catalog = IptvCatalog(listOf(third, second, channel))

        val decoded = IptvCatalogCodec.decode(IptvCatalogCodec.encode(catalog))

        assertEquals(catalog, decoded)
        assertEquals(listOf(third.key, second.key, channel.key), decoded.channels.map { it.key })
        assertEquals(listOf("ar", "en", "ru"), decoded.channels.map { it.language })
        assertEquals(listOf("s2"), decoded.channel(second.key)!!.approvedStreams.map { it.id })
        assertEquals(listOf("s1"), decoded.channel(channel.key)!!.approvedStreams.map { it.id })
        assertTrue(decoded.channel(third.key)!!.streams.isEmpty())
    }

    @Test
    fun missingOrNullStreamsFieldDefaultsToEmpty() {
        val withoutStreams = """{"version":1,"channels":[{"id":"Example.ru","name":"Example"}]}"""
        val nullStreams = """{"version":1,"channels":[{"id":"Example.ru","name":"Example","streams":null}]}"""

        assertTrue(IptvCatalogCodec.decode(withoutStreams).channels.single().streams.isEmpty())
        assertTrue(IptvCatalogCodec.decode(nullStreams).channels.single().streams.isEmpty())
    }

    @Test
    fun wrongTypedStreamsFieldIsRejected() {
        val objectStreams = """{"version":1,"channels":[{"id":"Example.ru","name":"Example","streams":{}}]}"""
        val stringStreams = """{"version":1,"channels":[{"id":"Example.ru","name":"Example","streams":"none"}]}"""

        assertThrows(JSONException::class.java) { IptvCatalogCodec.decode(objectStreams) }
        assertThrows(JSONException::class.java) { IptvCatalogCodec.decode(stringStreams) }
    }

    @Test
    fun unsupportedVersionIsRejected() {
        val serialized = JSONObject(IptvCatalogCodec.encode(IptvCatalog(listOf(channel))))
            .put("version", 3).toString()

        assertThrows(JSONException::class.java) { IptvCatalogCodec.decode(serialized) }
        assertThrows(JSONException::class.java) { IptvCatalogCodec.decode("{\"version\":0,\"channels\":[]}") }
    }

    @Test
    fun corruptSnapshotIsRejected() {
        assertThrows(JSONException::class.java) { IptvCatalogCodec.decode("not-json") }
        assertThrows(JSONException::class.java) { IptvCatalogCodec.decode("{\"channels\":[]}") }
    }

    @Test
    fun insecureStreamUrlInSnapshotIsRejected() {
        val serialized = JSONObject(IptvCatalogCodec.encode(IptvCatalog(listOf(channel))))
        serialized.getJSONArray("channels").getJSONObject(0)
            .getJSONArray("streams").getJSONObject(0)
            .put("url", "http://cdn.example.com/live/main.m3u8")

        assertThrows(IllegalArgumentException::class.java) { IptvCatalogCodec.decode(serialized.toString()) }
    }

    @Test
    fun missingApprovalFlagDefaultsToNotApproved() {
        val serialized = JSONObject(IptvCatalogCodec.encode(IptvCatalog(listOf(channel))))
        serialized.getJSONArray("channels").getJSONObject(0)
            .getJSONArray("streams").getJSONObject(0).remove("approved")

        val decoded = IptvCatalogCodec.decode(serialized.toString())

        assertTrue(decoded.childVisibleChannels.isEmpty())
    }

    @Test
    fun snapshotDoesNotContainSecretsOrForeignState() {
        val serialized = IptvCatalogCodec.encode(IptvCatalog(listOf(channel)))

        assertFalse(serialized.contains("pin"))
        assertFalse(serialized.contains("token"))
        assertFalse(serialized.contains("queueItemId"))
        assertFalse(serialized.contains("cookies"))
    }
}

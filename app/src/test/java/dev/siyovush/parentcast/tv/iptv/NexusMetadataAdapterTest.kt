package dev.siyovush.parentcast.tv.iptv

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NexusMetadataAdapterTest {
    private val spec = LiveStreamSpec("channelA@SD", "one", "https://cdn.example/a.m3u8")

    @Test
    fun onlyExactFeedAndUrlReceiveCiEvidenceWithoutSubstitution() {
        val adapter = NexusMetadataAdapter(IptvImportTransport(client()))
        val channel = IptvChannel(
            id = "channelA", feedId = "SD", name = "A", language = "eng",
            origin = ChannelOrigin.IPTV_ORG,
            streams = listOf(IptvStream("one", spec.url), IptvStream("two", "https://cdn.example/other.m3u8"),
        ))
        val enriched = adapter.enrich(
            IptvImportBatch(IptvCatalog(listOf(channel))),
            listOf(spec, spec.copy(streamId = "two", url = "https://cdn.example/other.m3u8")),
        )
        val stream = enriched.catalog.channel(spec.channelKey)!!.streams.single { it.url == spec.url }

        assertEquals(StreamAvailability.AVAILABLE, stream.nexusCheck?.availability)
        assertTrue(stream.nexusCheck?.evidence?.contains("Nexus CI") == true)
        assertTrue(stream.nexusCheck?.evidence?.contains("Домашняя доступность") == true)
        assertNull(stream.check)
        assertTrue(enriched.issues.any { it.code == "NEXUS_NO_MATCH" })
        assertNull(enriched.catalog.channel(spec.channelKey)!!.streams.single { it.url == "https://cdn.example/other.m3u8" }.check)
    }

    private fun client(): OkHttpClient = OkHttpClient.Builder().addInterceptor(
        Interceptor { chain ->
            val url = chain.request().url.toString()
            val body = when {
                url.endsWith("index.json") -> """{"name":"IPTV Nexus","endpoints":{"channel_detail":"https://nexus.test/channels/{id}.json"}}"""
                url.endsWith("channelA.json") -> """
                    {"id":"channelA","streams":[{"channel":"channelA","feed":"SD","url":"https://cdn.example/a.m3u8","health":{"status":"online","score":93.5,"uptime":98.2,"checked_at":"2026-11-08T10:00:00Z"}}]}
                """.trimIndent()
                else -> throw AssertionError("Unexpected URL $url")
            }
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("fixture")
                .body(body.toResponseBody())
                .build()
        },
    ).build()
}

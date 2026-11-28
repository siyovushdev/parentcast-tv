package dev.siyovush.parentcast.tv.iptv

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class M3uCatalogAdapterTest {
    private val adapter = M3uCatalogAdapter(IptvImportTransport(OkHttpClient()))

    @Test
    fun hostileDirectivesDuplicatesAndPrivateUrlsAreRejectedWithoutGrantingApproval() {
        val text = """
            #EXTM3U
            #EXTINF:-1 tvg-id="ChannelA" tvg-name="Alpha" tvg-language="eng" tvg-logo="https://img.example/a.png" group-title="Kids",Alpha
            https://cdn.example/a.m3u8
            #EXTVLCOPT:http-referrer=https://private.example
            #EXTINF:-1 tvg-id="ChannelA",Alpha duplicate
            https://cdn.example/a.m3u8
            #EXTINF:-1 tvg-id="ChannelB",Beta
            http://127.0.0.1/private.m3u8
            #EXTINF:-1 tvg-id="ChannelC",Gamma
            https://cdn.example/c.m3u8
        """.trimIndent()

        val batch = adapter.parse(text)

        assertEquals(listOf("ChannelA@main", "ChannelC@main"), batch.catalog.channels.map { it.key })
        val alpha = batch.catalog.channel("ChannelA@main")!!
        assertEquals(1, alpha.streams.size)
        assertEquals("eng", alpha.language)
        assertEquals("https://img.example/a.png", alpha.logoUrl)
        assertFalse(alpha.streams.single().approved)
        assertTrue(batch.issues.any { it.code == "DIRECTIVE_IGNORED" })
        assertTrue(batch.issues.any { it.code == "DUPLICATE_STREAM" })
        assertTrue(batch.issues.any { it.code == "STREAM_REJECTED" })
    }

    @Test
    fun queryAndManualPreviewRemainExplicitAndUnapproved() {
        val text = """
            #EXTM3U
            #EXTINF:-1 tvg-id="ChannelA",Alpha
            https://cdn.example/a.m3u8
            #EXTINF:-1 tvg-id="ChannelC",Gamma
            https://cdn.example/c.m3u8
        """.trimIndent()
        val filtered = adapter.parse(text, IptvCatalogQuery("gamma"))
        assertEquals(listOf("ChannelC@main"), filtered.catalog.channels.map { it.key })

        val manual = adapter.manual("Manual", "eng", "https://cdn.example/manual.m3u8")
        assertEquals("Manual", manual.catalog.channels.single().name)
        assertFalse(manual.catalog.channels.single().streams.single().approved)
        assertThrows(IptvImportException::class.java) {
            adapter.manual("Bad", "eng", "http://127.0.0.1/private.m3u8")
        }
    }

    @Test
    fun oversizedInputIsRejectedInsteadOfTruncated() {
        val error = assertThrows(IptvImportException::class.java) {
            adapter.parse("a".repeat(256 * 1024 + 1))
        }
        assertEquals("M3U_TOO_LARGE", error.code)
    }
}

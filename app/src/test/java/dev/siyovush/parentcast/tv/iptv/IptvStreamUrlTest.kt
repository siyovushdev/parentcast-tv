package dev.siyovush.parentcast.tv.iptv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class IptvStreamUrlTest {
    @Test
    fun httpsHlsPlaylistIsAccepted() {
        val url = "https://cdn.example.com/live/channel/playlist.m3u8?token=abc"
        assertEquals(url, IptvStreamUrl.requireValid(url, StreamFormat.HLS))
    }

    @Test
    fun uppercasePlaylistExtensionIsAccepted() {
        val url = "https://CDN.example.com/live/PLAYLIST.M3U8"
        assertEquals(url, IptvStreamUrl.requireValid(url, StreamFormat.HLS))
    }

    @Test
    fun invalidUrlsAreRejected() {
        val invalid = listOf(
            "http://cdn.example.com/live/main.m3u8",
            "ftp://cdn.example.com/live/main.m3u8",
            "https://user:password@cdn.example.com/live/main.m3u8",
            "https://cdn.example.com:8443/live/main.m3u8",
            "https://cdn.example.com/live/main.m3u8#fragment",
            "https://cdn.example.com/live/manifest.mpd",
            "https://cdn.example.com/live/",
            "https:///live/main.m3u8",
            "not a url",
            " https://cdn.example.com/live/main.m3u8",
            "https://cdn.example.com/live/main.m3u8 ",
            "",
        )

        invalid.forEach { url ->
            assertThrows(url, IllegalArgumentException::class.java) {
                IptvStreamUrl.requireValid(url, StreamFormat.HLS)
            }
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun overlongUrlIsRejected() {
        IptvStreamUrl.requireValid(
            "https://cdn.example.com/" + "a".repeat(2048) + "/main.m3u8",
            StreamFormat.HLS,
        )
    }
}

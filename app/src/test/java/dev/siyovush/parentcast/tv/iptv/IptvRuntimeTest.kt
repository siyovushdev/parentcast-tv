package dev.siyovush.parentcast.tv.iptv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class IptvRuntimeTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun exactApprovedIdentityIsCheckedByRuntime() {
        val file = temporaryFolder.newFile("iptv-catalog.json")
        val url = "https://cdn.example/live/channel.m3u8"
        val channel = IptvChannel(
            id = "channel", feedId = "SD", name = "Channel", language = "eng",
            origin = ChannelOrigin.OFFICIAL,
            streams = listOf(IptvStream("stream", url, approved = true)),
        )
        AtomicIptvCatalogStore(file).write(IptvCatalog(listOf(channel)))
        val runtime = IptvRuntime(file)
        val exact = LiveStreamSpec(channel.key, "stream", url)

        assertTrue(runtime.isApproved(exact))
        assertFalse(runtime.isApproved(exact.copy(channelKey = "other@SD")))
        assertFalse(runtime.isApproved(exact.copy(streamId = "other")))
        assertFalse(runtime.isApproved(exact.copy(url = "https://cdn.example/live/other.m3u8")))
    }

    @Test
    fun reloadNotifiesAndDamagedCatalogFailsClosedWithoutOverwrite() {
        val file = File(temporaryFolder.root, "iptv-catalog.json")
        val runtime = IptvRuntime(file)
        var notifications = 0
        runtime.onCatalogChanged = { notifications++ }
        runtime.reload()
        assertEquals(1, notifications)
        assertNull(runtime.loadError)

        file.writeText("{broken")
        runtime.reload()

        assertEquals(2, notifications)
        assertEquals(IptvCatalog.Empty, runtime.catalog)
        assertTrue(runtime.loadError != null)
        assertFalse(runtime.isApproved(LiveStreamSpec("channel@SD", "stream", "https://cdn.example/live/channel.m3u8")))
        assertEquals("{broken", file.readText())
    }
}

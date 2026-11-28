package dev.siyovush.parentcast.tv.iptv

import dev.siyovush.parentcast.tv.playback.LivePlaybackPlayer
import dev.siyovush.parentcast.tv.playback.PlaybackCoordinator
import dev.siyovush.parentcast.tv.playback.PlaybackPlayer
import dev.siyovush.parentcast.tv.queue.QueueState
import dev.siyovush.parentcast.tv.queue.QueueStore
import dev.siyovush.parentcast.tv.web.CallDispatcher
import dev.siyovush.parentcast.tv.web.IptvApi
import dev.siyovush.parentcast.tv.youtube.ResolvedVideo
import dev.siyovush.parentcast.tv.youtube.YouTubeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant

class IptvEpgApiTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now = Instant.parse("2026-11-09T12:00:00Z").toEpochMilli()
    private val spec = LiveStreamSpec("a@SD", "one", "https://cdn.example/a.m3u8")

    @Test fun parentRefreshReturnsOnlyCurrentNextAndStatus() {
        val runtime = runtime()
        val coordinator = coordinator(runtime)
        val manager = IptvEpgManager(ApiEpgStore(), { _, _ ->
            result(listOf(
                EpgProgramme(spec.channelKey, "Current", now - 1000, now + 100_000),
                EpgProgramme(spec.channelKey, "Next", now + 100_000, now + 200_000),
                EpgProgramme("Other.us@SD", "Must not leak", now - 1000, now + 100_000),
            ))
        }, { now })
        val api = IptvApi(runtime, coordinator, direct(), epg = manager)
        val response = api.epgRefresh()
        assertEquals(200, response.first)
        val body = JSONObject(response.second)
        val epg = body.getJSONArray("channels").getJSONObject(0).getJSONObject("epg")
        assertEquals("Current", epg.getJSONObject("current").getString("title"))
        assertEquals("Next", epg.getJSONObject("next").getString("title"))
        assertEquals("SUCCESS", body.getJSONObject("epgRefresh").getString("status"))
        assertFalse(response.second.contains("Must not leak"))
        assertFalse(response.second.contains("<tv"))
        coordinator.close()
    }

    @Test fun unavailableEpgDoesNotBlockOrSwitchApprovedLive() {
        val runtime = runtime()
        val coordinator = coordinator(runtime)
        assertTrue(coordinator.playLive(spec))
        val manager = IptvEpgManager(ApiEpgStore(), { _, _ -> throw IptvImportException("HTTP_404") }, { now })
        val api = IptvApi(runtime, coordinator, direct(), epg = manager)
        val response = api.epgRefresh()
        assertEquals(200, response.first)
        val body = JSONObject(response.second)
        assertEquals("HTTP_404", body.getJSONObject("epgRefresh").getString("error"))
        val channel = body.getJSONArray("channels").getJSONObject(0)
        assertTrue(channel.getJSONObject("epg").isNull("current"))
        assertEquals("Программа недоступна", channel.getJSONObject("epg").getString("message"))
        assertTrue(channel.getJSONArray("streams").getJSONObject(0).getBoolean("approved"))
        assertEquals(spec, coordinator.currentSnapshot().live?.spec)
        assertTrue(runtime.isApproved(spec))
        coordinator.close()
    }

    private fun runtime(): IptvRuntime {
        val store = object : IptvCatalogStore {
            private var value = IptvCatalog(listOf(IptvChannel(
                id = "a", feedId = "SD", name = "A", language = "eng", origin = ChannelOrigin.IPTV_ORG,
                streams = listOf(IptvStream("one", spec.url, approved = true)),
            )))
            override fun read() = value
            override fun write(catalog: IptvCatalog) { value = catalog }
        }
        return IptvRuntime(temporary.newFile(), store)
    }

    private fun coordinator(runtime: IptvRuntime): PlaybackCoordinator {
        val queue = object : QueueStore {
            private var value = QueueState.Empty
            override fun read() = value
            override fun write(state: QueueState) { value = state }
        }
        return PlaybackCoordinator(
            object : YouTubeSource {
                override suspend fun resolve(videoId: String): ResolvedVideo = error("No video expected")
            }, queue, EpgApiPlayer(), CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined, autoResumeOnStartup = false,
            liveApproval = runtime::isApproved,
        ).also { it.start() }
    }

    private fun direct() = object : CallDispatcher {
        override fun <T> call(block: () -> T): T = block()
    }

    private fun result(programmes: List<EpgProgramme>) = IptvEpgFetchResult(
        programmes, IptvEpgStats(0, "", 0, "", 0, 0, 0, 0, 0, null, null),
    )
}

private class ApiEpgStore(private var cache: EpgCache? = null) : IptvEpgStore {
    override fun read(): EpgCache? = cache
    override fun write(cache: EpgCache) { this.cache = cache }
}

private class EpgApiPlayer : PlaybackPlayer, LivePlaybackPlayer {
    override fun setListener(listener: PlaybackPlayer.Listener) = Unit
    override fun prepare(generation: Long, video: ResolvedVideo, positionMs: Long, playWhenReady: Boolean) = Unit
    override fun prepareLive(generation: Long, spec: LiveStreamSpec, playWhenReady: Boolean) = Unit
    override fun play() = Unit
    override fun pause() = Unit
    override fun stop() = Unit
    override fun currentPositionMs() = 0L
    override fun release() = Unit
}

package dev.siyovush.parentcast.tv.iptv

import android.os.Handler
import android.os.Looper
import dev.siyovush.parentcast.tv.playback.LivePlaybackPlayer
import dev.siyovush.parentcast.tv.playback.OnlineRecovery
import dev.siyovush.parentcast.tv.playback.PlaybackCoordinator
import dev.siyovush.parentcast.tv.playback.PlaybackErrorKind
import dev.siyovush.parentcast.tv.playback.PlaybackFailure
import dev.siyovush.parentcast.tv.playback.PlaybackPlayer
import dev.siyovush.parentcast.tv.queue.QueueState
import dev.siyovush.parentcast.tv.queue.QueueStore
import dev.siyovush.parentcast.tv.web.IptvApi
import dev.siyovush.parentcast.tv.web.MainThreadDispatcher
import dev.siyovush.parentcast.tv.youtube.ResolvedVideo
import dev.siyovush.parentcast.tv.youtube.YouTubeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class Stage5FixRegressionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val a = LiveStreamSpec("a@SD", "one", "https://cdn.example/a.m3u8")
    private val b = LiveStreamSpec("a@SD", "two", "https://cdn.example/b.m3u8")
    private val now = Instant.parse("2026-11-09T12:00:00Z").toEpochMilli()
    private val network = PlaybackFailure(PlaybackErrorKind.NETWORK, onlineRecovery = OnlineRecovery.NETWORK)

    @Test fun lateOriginRevokeStopsCompletedSwitchButNotNewExplicitPlay() = runTest {
        val f = fixture()
        val worker = Executors.newSingleThreadExecutor()
        try {
            repeatRetries(f)
            f.coordinator.onError(f.coordinator.currentSnapshot().generation, network)
            assertEquals(b, f.coordinator.currentSnapshot().live?.spec)
            val decisions = worker.submit<Pair<Int, String>> {
                f.api.revoke(request(a))
                f.api.approve(request(a))
            }
            drain(decisions)
            assertTrue(f.runtime.isApproved(a))
            assertTrue(f.runtime.isApproved(b))
            assertNull(f.coordinator.currentSnapshot().live)
            assertTrue(f.coordinator.playLive(a))
            assertTrue(f.coordinator.playLive(b))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(b, f.coordinator.currentSnapshot().live?.spec)
        } finally {
            worker.shutdown()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
            f.coordinator.close()
        }
    }

    @Test fun policyAndStopFailuresNeverBypassThroughBackup() = runTest {
        val policy = fixture()
        policy.coordinator.onError(policy.coordinator.currentSnapshot().generation,
            PlaybackFailure(PlaybackErrorKind.UNSUPPORTED, diagnostic = "LIVE_URL_POLICY"))
        advanceUntilIdle()
        assertEquals(a, policy.coordinator.currentSnapshot().live?.spec)
        assertEquals(listOf(a), policy.player.calls)
        policy.coordinator.close()

        val stopped = fixture()
        stopped.coordinator.onError(stopped.coordinator.currentSnapshot().generation,
            PlaybackFailure(PlaybackErrorKind.NETWORK, stopRequested = true))
        advanceUntilIdle()
        assertEquals(a, stopped.coordinator.currentSnapshot().live?.spec)
        assertEquals(listOf(a), stopped.player.calls)
        stopped.coordinator.close()
    }

    @Test fun validEscapesCdataUtf8AndSmallBuffersSurviveTokenGuard() {
        val xml = """
            <tv><channel id="a@SD"/>
            <programme channel="a@SD" start="20261109110000 +0000" stop="20261109130000 +0000"><title>A &amp; &quot;B&quot;</title></programme>
            <programme channel="a@SD" start="20261109130000 +0000" stop="20261109140000 +0000"><title><![CDATA[Тест <>&]]></title></programme>
            </tv>
        """.trimIndent()
        val input = TinyChunkInput(xml.toByteArray(), 3)
        val result = IptvEpgFetcher().parseCompressed(input, setOf(a.channelKey), now)
        assertEquals(listOf("A & \"B\"", "Тест <>&"), result.programmes.map { it.title })
        assertEquals(xml.toByteArray().size, result.stats.decompressedBytes)
    }

    @Test fun oversizedElementNameIsRejectedBeforeParserAllocation() {
        val xml = "<" + "n".repeat(1024 * 1024) + "/>"
        val input = TinyChunkInput(xml.toByteArray(), 17)
        val error = assertThrows(IptvEpgException::class.java) {
            IptvEpgFetcher().parseCompressed(input, setOf(a.channelKey), now)
        }
        assertEquals("NAME_TOO_LONG", error.code)
        assertTrue(input.count <= 64 * 1024)
    }

    @Test fun tokenFailureKeepsPreviousGoodCache() {
        val good = EpgProgramme(a.channelKey, "Trusted", now - 1000, now + 100_000)
        val store = object : IptvEpgStore {
            private var cache = EpgCache(now, listOf(good))
            override fun read() = cache
            override fun write(cache: EpgCache) { this.cache = cache }
        }
        val xml = "<tv><programme channel=\"a@SD\" start=\"20261109110000 +0000\" " +
            "stop=\"20261109130000 +0000\"><title>" + "x".repeat(1024 * 1024) + "</title></programme></tv>"
        val manager = IptvEpgManager(store, { _, _ ->
            IptvEpgFetcher().parseCompressed(ByteArrayInputStream(xml.toByteArray()), setOf(a.channelKey), now)
        }, { now })
        assertEquals(EpgRefreshStatus.ERROR, manager.refresh(setOf(a.channelKey)))
        assertEquals("TOKEN_TOO_LONG", manager.statusJson().getString("error"))
        assertEquals("Trusted", manager.channelJson(a.channelKey).getJSONObject("current").getString("title"))
        assertEquals("Trusted", store.read()!!.programmes.single().title)
    }

    private fun TestScope.fixture(): S5FixFixture {
        val store = object : IptvCatalogStore {
            private var value = IptvCatalog(listOf(IptvChannel(
                id = "a", feedId = "SD", name = "A", language = "eng", origin = ChannelOrigin.IPTV_ORG,
                streams = listOf(IptvStream("one", a.url, approved = true), IptvStream("two", b.url, approved = true)),
            )))
            override fun read() = value
            override fun write(catalog: IptvCatalog) { value = catalog }
        }
        val runtime = IptvRuntime(temporary.newFile(), store)
        assertEquals(IptvWriteResult.APPLIED, runtime.setBackup(b, 1))
        val queue = object : QueueStore {
            private var value = QueueState.Empty
            override fun read() = value
            override fun write(state: QueueState) { value = state }
        }
        val player = S5FixPlayer()
        val coordinator = PlaybackCoordinator(
            object : YouTubeSource {
                override suspend fun resolve(videoId: String): ResolvedVideo = error("No video expected")
            }, queue, player, this, ioDispatcher = StandardTestDispatcher(testScheduler),
            autoResumeOnStartup = false, liveApproval = runtime::isApproved,
        )
        val handler = Handler(Looper.getMainLooper())
        val api = IptvApi(runtime, coordinator, MainThreadDispatcher(handler))
        runtime.onCatalogChanged = { handler.post { coordinator.onLiveApprovalChanged() } }
        coordinator.start()
        advanceUntilIdle()
        assertTrue(coordinator.playLive(a))
        return S5FixFixture(runtime, coordinator, api, player)
    }

    private fun TestScope.repeatRetries(f: S5FixFixture) {
        listOf(1_000L, 2_000L, 4_000L).forEach { wait ->
            f.coordinator.onError(f.coordinator.currentSnapshot().generation, network)
            advanceTimeBy(wait)
            runCurrent()
        }
    }

    private fun request(spec: LiveStreamSpec) = JSONObject().put("channelKey", spec.channelKey)
        .put("streamId", spec.streamId).put("url", spec.url)

    private fun drain(future: Future<*>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!future.isDone && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(future.isDone)
    }
}

private data class S5FixFixture(
    val runtime: IptvRuntime,
    val coordinator: PlaybackCoordinator,
    val api: IptvApi,
    val player: S5FixPlayer,
)

private class S5FixPlayer : PlaybackPlayer, LivePlaybackPlayer {
    val calls = mutableListOf<LiveStreamSpec>()
    override fun setListener(listener: PlaybackPlayer.Listener) = Unit
    override fun prepare(generation: Long, video: ResolvedVideo, positionMs: Long, playWhenReady: Boolean) = Unit
    override fun prepareLive(generation: Long, spec: LiveStreamSpec, playWhenReady: Boolean) { calls += spec }
    override fun play() = Unit
    override fun pause() = Unit
    override fun stop() = Unit
    override fun currentPositionMs() = 0L
    override fun release() = Unit
}

private class TinyChunkInput(bytes: ByteArray, private val chunk: Int) : FilterInputStream(ByteArrayInputStream(bytes)) {
    var count = 0
        private set
    override fun read(): Int = super.read().also { if (it >= 0) count++ }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        super.read(buffer, offset, minOf(length, chunk)).also { if (it > 0) count += it }
}

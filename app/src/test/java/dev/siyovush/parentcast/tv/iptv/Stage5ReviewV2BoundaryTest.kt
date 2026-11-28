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
import kotlinx.coroutines.test.advanceUntilIdle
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class Stage5ReviewV2BoundaryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val a = LiveStreamSpec("a@SD", "one", "https://cdn.example/a.m3u8")
    private val b = LiveStreamSpec("a@SD", "two", "https://cdn.example/b.m3u8")
    private val c = LiveStreamSpec("a@SD", "three", "https://cdn.example/c.m3u8")
    private val permanentNetwork = PlaybackFailure(PlaybackErrorKind.NETWORK, onlineRecovery = OnlineRecovery.NONE)

    @Test fun newExplicitPlayOfCurrentBackupSurvivesQueuedOriginRevoke() = runTest {
        explicitPlayBeforeOldCallbacks(b)
    }

    @Test fun newExplicitPlayOfOriginSurvivesQueuedOriginRevoke() = runTest {
        explicitPlayBeforeOldCallbacks(a)
    }

    private fun TestScope.explicitPlayBeforeOldCallbacks(selected: LiveStreamSpec) {
        val f = fixture()
        val denied = CountDownLatch(1)
        val reapproved = CountDownLatch(1)
        f.runtime.onCatalogChanged = {
            if (f.runtime.revocationGeneration(a) > 0) {
                if (f.runtime.isApproved(a)) reapproved.countDown() else denied.countDown()
            }
            f.handler.post { f.coordinator.onLiveApprovalChanged() }
        }
        val workers = Executors.newFixedThreadPool(2)
        val futures = mutableListOf<Future<Pair<Int, String>>>()
        try {
            f.coordinator.onError(f.coordinator.currentSnapshot().generation, permanentNetwork)
            assertEquals(b, f.coordinator.currentSnapshot().live?.spec)
            futures += workers.submit<Pair<Int, String>> { f.api.revoke(request(a)) }
            assertTrue(denied.await(2, TimeUnit.SECONDS))
            futures += workers.submit<Pair<Int, String>> { f.api.approve(request(a)) }
            assertTrue(reapproved.await(2, TimeUnit.SECONDS))
            assertEquals(200, f.api.play(request(selected)).first)
            drain(futures)
            futures.forEach { assertEquals(200, it.get().first) }
            assertTrue(f.runtime.isApproved(a))
            assertEquals("An old origin callback must not cancel the new explicit play",
                selected, f.coordinator.currentSnapshot().live?.spec)
        } finally {
            drain(futures)
            workers.shutdown()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
            f.coordinator.close()
        }
    }

    @Test fun anotherFallbackBeforeFirstFrameMustRetainRevocationOfOriginalTransition() = runTest {
        val f = fixture()
        val denied = CountDownLatch(1)
        f.runtime.onCatalogChanged = {
            if (!f.runtime.isApproved(a)) denied.countDown()
            f.handler.post { f.coordinator.onLiveApprovalChanged() }
        }
        val worker = Executors.newSingleThreadExecutor()
        val futures = mutableListOf<Future<Pair<Int, String>>>()
        try {
            f.coordinator.onError(f.coordinator.currentSnapshot().generation, permanentNetwork)
            assertEquals(b, f.coordinator.currentSnapshot().live?.spec)
            futures += worker.submit<Pair<Int, String>> { f.api.revoke(request(a)) }
            assertTrue(denied.await(2, TimeUnit.SECONDS))
            f.coordinator.onError(f.coordinator.currentSnapshot().generation, permanentNetwork)
            if (f.coordinator.currentSnapshot().live != null) {
                f.coordinator.onFirstFrame(f.coordinator.currentSnapshot().generation)
            }
            drain(futures)
            assertEquals(200, futures.single().get().first)
            assertFalse(f.runtime.isApproved(a))
            assertNull("A revoke must cancel the unfinished A->B->C chain",
                f.coordinator.currentSnapshot().live)
            assertTrue("C must not be prepared after the pending origin was revoked", c !in f.player.calls)
        } finally {
            drain(futures)
            worker.shutdown()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
            f.coordinator.close()
        }
    }

    @Test fun fragmentedCdataMustNotBypassAggregateTextLimitOrReplaceGoodCache() {
        val now = Instant.parse("2026-11-09T12:00:00Z").toEpochMilli()
        val xml = buildString {
            append("<tv><channel id=\"a@SD\"/><programme channel=\"a@SD\" start=\"20261109110000 +0000\" stop=\"20261109130000 +0000\"><title>")
            repeat(256) { append("<![CDATA["); append("x".repeat(4096)); append("]]>") }
            append("</title></programme></tv>")
        }
        val source = ReviewerS5V2CountingInput(xml.toByteArray())
        val store = object : IptvEpgStore {
            private var value = EpgCache(now, listOf(EpgProgramme(a.channelKey, "Trusted", now - 1000, now + 100_000)))
            override fun read() = value
            override fun write(cache: EpgCache) { value = cache }
        }
        val manager = IptvEpgManager(store, { selected, at ->
            IptvEpgFetcher().parseCompressed(source, selected, at)
        }, { now })
        val status = manager.refresh(setOf(a.channelKey))
        assertTrue("Adjacent small CDATA sections must not accumulate a 1 MiB parser text value; read=${source.count}",
            source.count <= 64 * 1024)
        assertEquals(EpgRefreshStatus.ERROR, status)
        assertEquals("Trusted", store.read().programmes.single().title)
        assertEquals("Trusted", manager.channelJson(a.channelKey).getJSONObject("current").getString("title"))
    }

    private fun TestScope.fixture(): ReviewerS5V2Fixture {
        val store = object : IptvCatalogStore {
            private var value = IptvCatalog(listOf(IptvChannel(
                id = "a", feedId = "SD", name = "A", language = "eng", origin = ChannelOrigin.IPTV_ORG,
                streams = listOf(IptvStream("one", a.url, approved = true),
                    IptvStream("two", b.url, approved = true), IptvStream("three", c.url, approved = true)),
            )))
            override fun read() = value
            override fun write(catalog: IptvCatalog) { value = catalog }
        }
        val runtime = IptvRuntime(temporary.newFile(), store)
        assertEquals(IptvWriteResult.APPLIED, runtime.setBackup(b, 1))
        assertEquals(IptvWriteResult.APPLIED, runtime.setBackup(c, 2))
        val queue = object : QueueStore {
            private var value = QueueState.Empty
            override fun read() = value
            override fun write(state: QueueState) { value = state }
        }
        val player = ReviewerS5V2Player()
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
        coordinator.onFirstFrame(coordinator.currentSnapshot().generation)
        return ReviewerS5V2Fixture(runtime, coordinator, api, handler, player)
    }

    private fun request(spec: LiveStreamSpec) = JSONObject().put("channelKey", spec.channelKey)
        .put("streamId", spec.streamId).put("url", spec.url)

    private fun drain(futures: List<Future<*>>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (futures.any { !it.isDone } && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("API workers did not complete after drain", futures.all { it.isDone })
    }
}

private data class ReviewerS5V2Fixture(
    val runtime: IptvRuntime, val coordinator: PlaybackCoordinator, val api: IptvApi,
    val handler: Handler, val player: ReviewerS5V2Player,
)

private class ReviewerS5V2CountingInput(bytes: ByteArray) : FilterInputStream(ByteArrayInputStream(bytes)) {
    var count = 0
        private set
    override fun read(): Int = super.read().also { if (it >= 0) count++ }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        super.read(buffer, offset, length).also { if (it > 0) count += it }
}

private class ReviewerS5V2Player : PlaybackPlayer, LivePlaybackPlayer {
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

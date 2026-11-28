package dev.siyovush.parentcast.tv.iptv

import dev.siyovush.parentcast.tv.playback.LivePlaybackPlayer
import dev.siyovush.parentcast.tv.playback.PlaybackCoordinator
import dev.siyovush.parentcast.tv.playback.PlaybackFailure
import dev.siyovush.parentcast.tv.playback.PlaybackErrorKind
import dev.siyovush.parentcast.tv.playback.PlaybackPlayer
import dev.siyovush.parentcast.tv.playback.PlaybackStatus
import dev.siyovush.parentcast.tv.playback.OnlineRecovery
import dev.siyovush.parentcast.tv.queue.PlaybackIntent
import dev.siyovush.parentcast.tv.queue.QueueItem
import dev.siyovush.parentcast.tv.queue.QueueState
import dev.siyovush.parentcast.tv.queue.QueueStore
import dev.siyovush.parentcast.tv.web.CallDispatcher
import dev.siyovush.parentcast.tv.web.IptvApi
import dev.siyovush.parentcast.tv.youtube.ResolvedVideo
import dev.siyovush.parentcast.tv.youtube.StreamSpec
import dev.siyovush.parentcast.tv.youtube.YouTubeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class Stage5FallbackTest {
    @get:Rule val temporary = TemporaryFolder()
    private val a = LiveStreamSpec("a@SD", "one", "https://cdn.example/a.m3u8")
    private val b = LiveStreamSpec("a@SD", "two", "https://cdn.example/b.m3u8")
    private val c = LiveStreamSpec("a@SD", "three", "https://cdn.example/c.m3u8")
    private val failure = PlaybackFailure(PlaybackErrorKind.NETWORK, onlineRecovery = OnlineRecovery.NETWORK)

    @Test fun boundedRetriesUseApprovedBackupsInOrderThenStopAtExhaustion() = runTest {
        val f = fixture()
        f.exhaustRetries()
        assertEquals(b, f.coordinator.currentSnapshot().live?.spec)
        f.exhaustRetries()
        assertEquals(c, f.coordinator.currentSnapshot().live?.spec)
        f.exhaustRetries()
        assertEquals(PlaybackStatus.ERROR, f.coordinator.currentSnapshot().status)
        assertEquals(c, f.coordinator.currentSnapshot().live?.spec)
        assertEquals(12, f.player.liveCalls.size)
        assertEquals(listOf(a, b, c), f.player.liveCalls.map { it.spec }.distinct())
        assertTrue(f.coordinator.currentSnapshot().diagnostics.contains("резервы не помогли"))
        f.coordinator.close()
    }

    @Test fun revokingCurrentStreamStopsInsteadOfBypassingApprovalWithBackup() = runTest {
        val f = fixture()
        f.exhaustRetries()
        assertEquals(b, f.coordinator.currentSnapshot().live?.spec)
        val calls = f.player.liveCalls.size
        assertEquals(IptvWriteResult.APPLIED, f.runtime.revoke(b))
        assertNull(f.coordinator.currentSnapshot().live)
        assertEquals(calls, f.player.liveCalls.size)
        assertTrue(f.player.liveCalls.none { it.spec == c })
        assertEquals(IptvWriteResult.APPLIED, f.runtime.approve(b))
        assertNull(f.coordinator.currentSnapshot().live)
        f.coordinator.close()
    }

    @Test fun revokedBackupIsNeverStartedAndOtherBackupIsNotSelectedAutomatically() = runTest {
        val f = fixture()
        assertEquals(IptvWriteResult.APPLIED, f.runtime.revoke(c))
        f.exhaustRetries()
        assertEquals(b, f.coordinator.currentSnapshot().live?.spec)
        f.exhaustRetries()
        assertEquals(PlaybackStatus.ERROR, f.coordinator.currentSnapshot().status)
        assertEquals(b, f.coordinator.currentSnapshot().live?.spec)
        assertTrue(f.player.liveCalls.none { it.spec == c })
        f.coordinator.close()
    }

    @Test fun stopPauseAndChannelChangeCancelRetryAndLateCallbacks() = runTest {
        val stopped = fixture()
        stopped.coordinator.onError(stopped.coordinator.currentSnapshot().generation, failure)
        stopped.coordinator.stop()
        advanceTimeBy(60_000)
        runCurrent()
        assertNull(stopped.coordinator.currentSnapshot().live)
        assertEquals(1, stopped.player.liveCalls.size)
        stopped.coordinator.close()

        val paused = fixture()
        paused.coordinator.onError(paused.coordinator.currentSnapshot().generation, failure)
        paused.coordinator.pauseResume()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(PlaybackIntent.PAUSE, paused.coordinator.currentSnapshot().live?.intent)
        assertEquals(1, paused.player.liveCalls.size)
        paused.coordinator.close()

        val changed = fixture()
        val stale = changed.coordinator.currentSnapshot().generation
        changed.coordinator.onError(stale, failure)
        assertTrue(changed.coordinator.playLive(b))
        changed.coordinator.onError(stale, failure)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(b, changed.coordinator.currentSnapshot().live?.spec)
        assertEquals(listOf(a, b), changed.player.liveCalls.map { it.spec })
        changed.coordinator.stopLive()
        advanceUntilIdle()
        assertEquals(42_000L, changed.store.state.positionMs)
        assertEquals("video000001", changed.player.videoCalls.last().first)
        assertEquals(42_000L, changed.player.videoCalls.last().second)
        changed.coordinator.close()
    }

    private fun TestScope.fixture(): FallbackFixture {
        val store = object : IptvCatalogStore {
            private var value = IptvCatalog(listOf(IptvChannel(
                id = "a", feedId = "SD", name = "A", language = "eng", origin = ChannelOrigin.IPTV_ORG,
                streams = listOf(
                    IptvStream("one", a.url, approved = true),
                    IptvStream("two", b.url, approved = true),
                    IptvStream("three", c.url, approved = true),
                ),
            )))
            override fun read() = value
            override fun write(catalog: IptvCatalog) { value = catalog }
        }
        val runtime = IptvRuntime(temporary.newFile(), store)
        assertEquals(IptvWriteResult.APPLIED, runtime.setBackup(b, 1))
        assertEquals(IptvWriteResult.APPLIED, runtime.setBackup(c, 2))
        val queue = FallbackQueueStore(QueueState.Empty.add(QueueItem("q1", "video000001")).play().withPosition(42_000))
        val player = FallbackPlayer()
        val coordinator = PlaybackCoordinator(
            FallbackSource(), queue, player, this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            autoResumeOnStartup = false,
            liveApproval = runtime::isApproved,
        )
        val dispatcher = object : CallDispatcher {
            override fun <T> call(block: () -> T): T = block()
        }
        IptvApi(runtime, coordinator, dispatcher)
        runtime.onCatalogChanged = { coordinator.onLiveApprovalChanged() }
        coordinator.start()
        advanceUntilIdle()
        assertTrue(coordinator.playLive(a))
        return FallbackFixture(runtime, coordinator, queue, player, this)
    }

    private fun FallbackFixture.exhaustRetries() {
        listOf(1_000L, 2_000L, 4_000L).forEach { wait ->
            coordinator.onError(coordinator.currentSnapshot().generation, failure)
            scope.advanceTimeBy(wait)
            scope.runCurrent()
        }
        coordinator.onError(coordinator.currentSnapshot().generation, failure)
        scope.runCurrent()
    }

    private data class FallbackFixture(
        val runtime: IptvRuntime,
        val coordinator: PlaybackCoordinator,
        val store: FallbackQueueStore,
        val player: FallbackPlayer,
        val scope: TestScope,
    )
}

private class FallbackQueueStore(var state: QueueState) : QueueStore {
    override fun read(): QueueState = state
    override fun write(state: QueueState) { this.state = state }
}

private class FallbackSource : YouTubeSource {
    override suspend fun resolve(videoId: String) = ResolvedVideo(
        videoId, videoId, 300,
        StreamSpec("https://media.invalid/$videoId.mp4", "video/mp4", emptyMap()), null, "fixture",
    )
}

private data class FallbackLiveCall(val generation: Long, val spec: LiveStreamSpec)

private class FallbackPlayer : PlaybackPlayer, LivePlaybackPlayer {
    val liveCalls = mutableListOf<FallbackLiveCall>()
    val videoCalls = mutableListOf<Pair<String, Long>>()
    override fun setListener(listener: PlaybackPlayer.Listener) = Unit
    override fun prepare(generation: Long, video: ResolvedVideo, positionMs: Long, playWhenReady: Boolean) {
        videoCalls += video.videoId to positionMs
    }
    override fun prepareLive(generation: Long, spec: LiveStreamSpec, playWhenReady: Boolean) {
        liveCalls += FallbackLiveCall(generation, spec)
    }
    override fun play() = Unit
    override fun pause() = Unit
    override fun stop() = Unit
    override fun currentPositionMs() = 42_000L
    override fun release() = Unit
}

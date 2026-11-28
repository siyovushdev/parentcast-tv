package dev.siyovush.parentcast.tv.playback

import dev.siyovush.parentcast.tv.iptv.LiveStreamSpec
import dev.siyovush.parentcast.tv.queue.PlaybackIntent
import dev.siyovush.parentcast.tv.queue.QueueItem
import dev.siyovush.parentcast.tv.queue.QueueState
import dev.siyovush.parentcast.tv.queue.QueueStore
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LivePlaybackCoordinatorTest {
    private val specA = LiveStreamSpec("channel@SD", "stream-a", "https://cdn.example/live/a.m3u8")
    private val specB = LiveStreamSpec("channel@SD", "stream-b", "https://cdn.example/live/b.m3u8")
    private val networkFailure = PlaybackFailure(PlaybackErrorKind.NETWORK, onlineRecovery = OnlineRecovery.NETWORK)

    @Test
    fun exactApprovalIsRequiredAndDeniedChannelLeavesVideoUntouched() = runTest {
        val f = fixture()
        val stops = f.player.stopCalls
        val denied = listOf(
            specA.copy(channelKey = "other@SD"),
            specA.copy(streamId = "other"),
            specA.copy(url = "https://cdn.example/live/other.m3u8"),
        )

        denied.forEach { assertFalse(f.coordinator.playLive(it)) }
        f.approvals.remove(specA)
        assertFalse(f.coordinator.playLive(specA))

        assertNull(f.coordinator.currentSnapshot().live)
        assertEquals(PlaybackIntent.PLAY, f.store.state.intent)
        assertEquals(stops, f.player.stopCalls)
        assertEquals(1, f.player.videoCalls.size)
        f.coordinator.close()
    }

    @Test
    fun stopLiveRestoresPlayingVideoAtActualPositionAndUsesOnePlayer() = runTest {
        val f = fixture()
        assertTrue(f.coordinator.playLive(specA))
        assertEquals(PlaybackIntent.STOP, f.store.state.intent)
        assertEquals(42_000, f.store.state.positionMs)
        assertEquals(specA, f.coordinator.currentSnapshot().live?.spec)
        assertEquals(1, f.player.liveCalls.size)
        assertTrue(f.player.liveCalls.single().playWhenReady)

        f.coordinator.pauseResume()
        assertEquals(PlaybackIntent.PAUSE, f.coordinator.currentSnapshot().live?.intent)
        assertEquals(PlaybackIntent.STOP, f.store.state.intent)
        assertEquals(PlaybackStatus.PAUSED, f.coordinator.currentSnapshot().status)
        assertEquals(1, f.player.pauseCalls)

        f.coordinator.play()
        assertEquals(PlaybackIntent.PLAY, f.coordinator.currentSnapshot().live?.intent)
        assertEquals(1, f.player.liveCalls.size)
        assertEquals(1, f.player.playCalls)

        f.coordinator.stopLive()
        advanceUntilIdle()
        assertNull(f.coordinator.currentSnapshot().live)
        assertEquals(PlaybackIntent.PLAY, f.store.state.intent)
        assertEquals(42_000, f.store.state.positionMs)
        assertEquals(2, f.player.videoCalls.size)
        assertEquals(VideoCall("video000001", 42_000, true), f.player.videoCalls.last())
        f.coordinator.close()
    }

    @Test
    fun stopLiveRestoresPausedVideoWithoutAutoplay() = runTest {
        val f = fixture(PlaybackIntent.PAUSE)
        assertTrue(f.coordinator.playLive(specA))

        f.coordinator.stopLive()
        advanceUntilIdle()

        assertEquals(PlaybackIntent.PAUSE, f.store.state.intent)
        assertEquals(VideoCall("video000001", 42_000, false), f.player.videoCalls.last())
        assertEquals(PlaybackStatus.PAUSED, f.coordinator.currentSnapshot().status)
        assertEquals(0, f.player.playCalls)
        f.coordinator.close()
    }

    @Test
    fun channelSwitchInvalidatesCallbacksAndCancelsRetry() = runTest {
        val f = fixture()
        assertTrue(f.coordinator.playLive(specA))
        val oldGeneration = f.coordinator.currentSnapshot().generation
        f.coordinator.onError(oldGeneration, networkFailure)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(1, f.player.liveCalls.size)

        assertTrue(f.coordinator.playLive(specB))
        val newGeneration = f.coordinator.currentSnapshot().generation
        f.coordinator.onFirstFrame(newGeneration)
        assertEquals(PlaybackStatus.PLAYING, f.coordinator.currentSnapshot().status)
        f.coordinator.onError(oldGeneration, networkFailure)
        f.coordinator.onEnded(oldGeneration)
        advanceTimeBy(60_000)
        runCurrent()

        assertEquals(listOf(specA, specB), f.player.liveCalls.map { it.spec })
        assertEquals(specB, f.coordinator.currentSnapshot().live?.spec)
        assertEquals(PlaybackStatus.PLAYING, f.coordinator.currentSnapshot().status)
        assertEquals("q1", f.store.state.currentItem?.queueItemId)
        f.coordinator.close()
    }

    @Test
    fun networkRetryReopensExactLiveWithBackoffAndResetsAfterPlayback() = runTest {
        val f = fixture()
        assertTrue(f.coordinator.playLive(specA))
        var expectedCalls = 1
        for (wait in listOf(1_000L, 2_000L, 4_000L)) {
            f.coordinator.onError(f.coordinator.currentSnapshot().generation, networkFailure)
            advanceTimeBy(wait - 1)
            runCurrent()
            assertEquals(expectedCalls, f.player.liveCalls.size)
            advanceTimeBy(1)
            runCurrent()
            expectedCalls++
            assertEquals(expectedCalls, f.player.liveCalls.size)
            assertEquals(specA, f.player.liveCalls.last().spec)
            assertTrue(f.player.liveCalls.last().playWhenReady)
        }

        f.coordinator.onFirstFrame(f.coordinator.currentSnapshot().generation)
        f.coordinator.onError(f.coordinator.currentSnapshot().generation, networkFailure)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(expectedCalls + 1, f.player.liveCalls.size)
        f.coordinator.close()
    }

    @Test
    fun pauseStopAndCloseCancelPendingRetry() = runTest {
        for (action in listOf("PAUSE", "STOP", "CLOSE")) {
            val f = fixture()
            assertTrue(f.coordinator.playLive(specA))
            f.coordinator.onError(f.coordinator.currentSnapshot().generation, networkFailure)
            when (action) {
                "PAUSE" -> f.coordinator.pauseResume()
                "STOP" -> f.coordinator.stop()
                else -> f.coordinator.close()
            }
            advanceTimeBy(60_000)
            runCurrent()
            advanceUntilIdle()

            assertEquals(action, 1, f.player.liveCalls.size)
            if (action == "PAUSE") assertEquals(PlaybackIntent.PAUSE, f.coordinator.currentSnapshot().live?.intent)
            if (action == "STOP") {
                assertNull(f.coordinator.currentSnapshot().live)
                assertEquals(1, f.player.videoCalls.size)
                assertEquals(PlaybackIntent.STOP, f.store.state.intent)
            }
            f.coordinator.close()
        }
    }

    @Test
    fun revocationStopsLiveCancelsRetryAndKeepsStopped() = runTest {
        val f = fixture()
        assertTrue(f.coordinator.playLive(specA))
        f.coordinator.onError(f.coordinator.currentSnapshot().generation, networkFailure)

        f.approvals.remove(specA)
        f.coordinator.onLiveApprovalChanged()
        advanceTimeBy(60_000)
        runCurrent()
        advanceUntilIdle()

        assertNull(f.coordinator.currentSnapshot().live)
        assertEquals(1, f.player.liveCalls.size)
        assertEquals(1, f.player.videoCalls.size)
        assertEquals(42_000, f.store.state.positionMs)
        assertEquals(PlaybackIntent.STOP, f.store.state.intent)
        f.coordinator.close()
    }

    @Test
    fun delayedRetryRechecksApprovalEvenWithoutNotification() = runTest {
        val f = fixture()
        assertTrue(f.coordinator.playLive(specA))
        f.coordinator.onError(f.coordinator.currentSnapshot().generation, networkFailure)
        f.approvals.remove(specA)

        advanceTimeBy(1_000)
        runCurrent()
        advanceUntilIdle()

        assertNull(f.coordinator.currentSnapshot().live)
        assertEquals(1, f.player.liveCalls.size)
        assertEquals(1, f.player.videoCalls.size)
        assertEquals(PlaybackIntent.STOP, f.store.state.intent)
        f.coordinator.close()
    }

    @Test
    fun staleLiveCallbacksAfterStopDoNotControlRestoredVideo() = runTest {
        val f = fixture()
        assertTrue(f.coordinator.playLive(specA))
        val staleGeneration = f.coordinator.currentSnapshot().generation
        f.coordinator.stopLive()
        advanceUntilIdle()
        f.coordinator.onFirstFrame(f.coordinator.currentSnapshot().generation)
        assertEquals(PlaybackStatus.PLAYING, f.coordinator.currentSnapshot().status)

        f.coordinator.onError(staleGeneration, networkFailure)
        f.coordinator.onEnded(staleGeneration)
        f.coordinator.onDiagnostics(staleGeneration, "stale")
        advanceTimeBy(60_000)
        runCurrent()

        assertEquals(PlaybackStatus.PLAYING, f.coordinator.currentSnapshot().status)
        assertNull(f.coordinator.currentSnapshot().live)
        assertEquals("q1", f.store.state.currentItem?.queueItemId)
        assertEquals(2, f.player.videoCalls.size)
        f.coordinator.close()
    }

    @Test
    fun nonNetworkFailureAndNaturalEndDoNotRetryOrAdvanceQueue() = runTest {
        val f = fixture()
        assertTrue(f.coordinator.playLive(specA))
        f.coordinator.onError(
            f.coordinator.currentSnapshot().generation,
            PlaybackFailure(PlaybackErrorKind.DECODER),
        )
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(PlaybackStatus.ERROR, f.coordinator.currentSnapshot().status)
        assertEquals(1, f.player.liveCalls.size)

        f.coordinator.play()
        assertEquals(2, f.player.liveCalls.size)
        f.coordinator.onEnded(f.coordinator.currentSnapshot().generation)
        advanceTimeBy(60_000)
        runCurrent()

        assertEquals(PlaybackStatus.ENDED, f.coordinator.currentSnapshot().status)
        assertEquals(PlaybackIntent.STOP, f.coordinator.currentSnapshot().live?.intent)
        assertEquals("q1", f.store.state.currentItem?.queueItemId)
        assertFalse(f.store.state.finished)
        assertEquals(2, f.player.liveCalls.size)
        f.coordinator.close()
    }

    private fun TestScope.fixture(intent: PlaybackIntent = PlaybackIntent.PLAY): LiveFixture {
        var initial = QueueState.Empty
            .add(QueueItem("q1", "video000001"))
            .add(QueueItem("q2", "video000002"))
            .withPosition(12_000)
        initial = when (intent) {
            PlaybackIntent.PLAY -> initial.play()
            PlaybackIntent.PAUSE -> initial.play().togglePause()
            PlaybackIntent.STOP -> initial
        }
        val store = LiveStore(initial)
        val player = LivePlayer()
        val approvals = mutableSetOf(specA, specB)
        val coordinator = PlaybackCoordinator(
            LiveSource(), store, player, this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            liveApproval = { it in approvals },
        )
        coordinator.start()
        advanceUntilIdle()
        player.position = 42_000
        return LiveFixture(coordinator, store, player, approvals)
    }
}

private data class LiveFixture(
    val coordinator: PlaybackCoordinator,
    val store: LiveStore,
    val player: LivePlayer,
    val approvals: MutableSet<LiveStreamSpec>,
)

private class LiveStore(var state: QueueState) : QueueStore {
    override fun read(): QueueState = state
    override fun write(state: QueueState) { this.state = state }
}

private class LiveSource : YouTubeSource {
    override suspend fun resolve(videoId: String) = ResolvedVideo(
        videoId, "Test $videoId", 300,
        StreamSpec("https://media.invalid/$videoId.mp4", "video/mp4", emptyMap()),
        null, "fixture",
    )
}

private data class VideoCall(val videoId: String, val positionMs: Long, val playWhenReady: Boolean)
private data class LiveCall(val generation: Long, val spec: LiveStreamSpec, val playWhenReady: Boolean)

private class LivePlayer : PlaybackPlayer, LivePlaybackPlayer {
    val videoCalls = mutableListOf<VideoCall>()
    val liveCalls = mutableListOf<LiveCall>()
    var position = 0L
    var playCalls = 0
    var pauseCalls = 0
    var stopCalls = 0

    override fun setListener(listener: PlaybackPlayer.Listener) = Unit
    override fun prepare(generation: Long, video: ResolvedVideo, positionMs: Long, playWhenReady: Boolean) {
        position = positionMs
        videoCalls += VideoCall(video.videoId, positionMs, playWhenReady)
    }
    override fun prepareLive(generation: Long, spec: LiveStreamSpec, playWhenReady: Boolean) {
        position = 0
        liveCalls += LiveCall(generation, spec, playWhenReady)
    }
    override fun play() { playCalls++ }
    override fun pause() { pauseCalls++ }
    override fun stop() { stopCalls++; position = 0 }
    override fun currentPositionMs(): Long = position
    override fun release() = Unit
}

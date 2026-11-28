package dev.siyovush.parentcast.tv.playback

import dev.siyovush.parentcast.tv.iptv.AtomicIptvCatalogStore
import dev.siyovush.parentcast.tv.iptv.ChannelOrigin
import dev.siyovush.parentcast.tv.iptv.IptvCatalog
import dev.siyovush.parentcast.tv.iptv.IptvChannel
import dev.siyovush.parentcast.tv.iptv.IptvRuntime
import dev.siyovush.parentcast.tv.iptv.IptvStream
import dev.siyovush.parentcast.tv.iptv.LiveStreamSpec
import dev.siyovush.parentcast.tv.queue.AtomicQueueStore
import dev.siyovush.parentcast.tv.queue.BatchAddResult
import dev.siyovush.parentcast.tv.queue.PlaybackIntent
import dev.siyovush.parentcast.tv.queue.ProgrammeCommand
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class LiveStage2FixesTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val spec = LiveStreamSpec("channel@SD", "stream-a", "https://cdn.example/live/a.m3u8")
    private val retryable = PlaybackFailure(PlaybackErrorKind.NETWORK, onlineRecovery = OnlineRecovery.NETWORK)

    @Test
    fun generalStopNeverRestartsPreviousVideoAndExplicitReturnRemainsSeparate() = runTest {
        val f = fixture()
        assertTrue(f.coordinator.playLive(spec))
        val staleGeneration = f.coordinator.currentSnapshot().generation
        val stops = f.player.stopCalls

        f.coordinator.stop()
        advanceTimeBy(60_000)
        runCurrent()
        advanceUntilIdle()

        assertNull(f.coordinator.currentSnapshot().live)
        assertEquals(PlaybackIntent.STOP, f.store.state.intent)
        assertEquals(42_000, f.store.state.positionMs)
        assertEquals(PlaybackStatus.STOPPED, f.coordinator.currentSnapshot().status)
        assertTrue(f.player.stopCalls > stops)
        assertEquals(1, f.player.videoCalls.size)
        assertEquals(1, f.player.liveCalls.size)
        f.coordinator.onError(staleGeneration, retryable)
        f.coordinator.stopLive()
        advanceUntilIdle()
        assertEquals(1, f.player.videoCalls.size)
        assertEquals(1, f.player.liveCalls.size)
        f.coordinator.close()
    }

    @Test
    fun programmeChangesAndReceiptsSurviveExplicitReturnAndStoreReread() = runTest {
        val file = temporaryFolder.newFile("queue.json")
        val store = AtomicQueueStore(file)
        store.write(initialState())
        val player = FixPlayer()
        val coordinator = start(store, player) { it == spec }
        assertTrue(coordinator.playLive(spec))
        val addVersion = coordinator.currentSnapshot().queueState.version
        assertEquals(
            BatchAddResult.APPLIED,
            coordinator.addBatch(listOf("video000003"), addVersion, "live-add-0001"),
        )
        assertEquals(
            BatchAddResult.REPLAY,
            coordinator.addBatch(listOf("video000003"), addVersion, "live-add-0001"),
        )
        coordinator.deletePending("q2")

        fun apply(command: ProgrammeCommand, key: String) {
            val version = coordinator.currentSnapshot().queueState.version
            assertEquals(
                BatchAddResult.APPLIED,
                coordinator.programmeCommand(command, version, key, "fp_$key"),
            )
        }
        apply(ProgrammeCommand.CreateGroup("Group", listOf("video000001")), "live-group-0001")
        val groupId = coordinator.currentSnapshot().queueState.groups.single().id
        apply(ProgrammeCommand.UpdateGroup(groupId, name = "Renamed", favorite = true), "live-group-meta1")
        apply(ProgrammeCommand.Child(true, listOf(groupId)), "live-child-0001")
        apply(ProgrammeCommand.Favorite("video000001", true), "live-favorite-1")
        apply(ProgrammeCommand.AddBookmark("video000001", "Bookmark", 10_000), "live-bookmark-1")
        val beforeExit = coordinator.currentSnapshot().queueState
        assertEquals(spec, coordinator.currentSnapshot().live?.spec)

        coordinator.stopLive()
        advanceUntilIdle()
        val reread = AtomicQueueStore(file).read()

        assertEquals(listOf("video000001", "video000003"), reread.items.map { it.videoId })
        assertFalse(reread.items.any { it.queueItemId == "q2" })
        assertEquals(beforeExit.groups, reread.groups)
        assertEquals(beforeExit.favorites, reread.favorites)
        assertEquals(beforeExit.childScreen, reread.childScreen)
        assertEquals(beforeExit.progress, reread.progress)
        assertEquals(beforeExit.batchReceipts, reread.batchReceipts)
        assertEquals(42_000, reread.positionMs)
        assertEquals(PlaybackIntent.PLAY, reread.intent)
        assertEquals(
            BatchAddResult.REPLAY,
            coordinator.addBatch(listOf("video000003"), addVersion, "live-add-0001"),
        )
        coordinator.close()
    }

    @Test
    fun failingQueueStoreCannotPreventGeneralStopOrLateCallbacks() = runTest {
        val f = fixture()
        assertTrue(f.coordinator.playLive(spec))
        val staleGeneration = f.coordinator.currentSnapshot().generation
        f.coordinator.onError(staleGeneration, retryable)
        f.store.failWrites = true

        f.coordinator.stop()
        f.coordinator.onError(staleGeneration, retryable)
        advanceTimeBy(60_000)
        runCurrent()
        advanceUntilIdle()

        assertNull(f.coordinator.currentSnapshot().live)
        assertEquals(PlaybackIntent.STOP, f.coordinator.currentSnapshot().queueState.intent)
        assertEquals(PlaybackStatus.STOPPED, f.coordinator.currentSnapshot().status)
        assertTrue(f.coordinator.currentSnapshot().storageWarning)
        assertEquals(listOf("q1", "q2"), f.store.state.items.map { it.queueItemId })
        assertEquals(42_000, f.store.state.positionMs)
        assertEquals(1, f.player.liveCalls.size)
        assertEquals(1, f.player.videoCalls.size)
        f.coordinator.close()
    }

    @Test
    fun failingQueueStoreCannotPreventRevocation() = runTest {
        val f = fixture()
        assertTrue(f.coordinator.playLive(spec))
        val staleGeneration = f.coordinator.currentSnapshot().generation
        f.coordinator.onError(staleGeneration, retryable)
        f.store.failWrites = true
        f.approvals.remove(spec)

        f.coordinator.onLiveApprovalChanged()
        f.coordinator.onError(staleGeneration, retryable)
        advanceTimeBy(60_000)
        runCurrent()
        advanceUntilIdle()

        assertNull(f.coordinator.currentSnapshot().live)
        assertEquals(PlaybackIntent.STOP, f.coordinator.currentSnapshot().queueState.intent)
        assertTrue(f.coordinator.currentSnapshot().storageWarning)
        assertEquals(1, f.player.liveCalls.size)
        assertEquals(1, f.player.videoCalls.size)
        f.coordinator.close()
    }

    @Test
    fun corruptedCatalogReloadStopsLiveEvenWhenQueueWritesFail() = runTest {
        val catalogFile = temporaryFolder.newFile("iptv-catalog.json")
        AtomicIptvCatalogStore(catalogFile).write(
            IptvCatalog(listOf(approvedChannel())),
        )
        val runtime = IptvRuntime(catalogFile)
        val store = FixStore(initialState())
        val player = FixPlayer()
        val coordinator = start(store, player, runtime::isApproved)
        runtime.onCatalogChanged = { coordinator.onLiveApprovalChanged() }
        assertTrue(coordinator.playLive(spec))
        coordinator.onError(coordinator.currentSnapshot().generation, retryable)
        store.failWrites = true

        catalogFile.writeText("{broken")
        runtime.reload()
        advanceTimeBy(60_000)
        runCurrent()
        advanceUntilIdle()

        assertTrue(runtime.loadError != null)
        assertNull(coordinator.currentSnapshot().live)
        assertEquals(PlaybackIntent.STOP, coordinator.currentSnapshot().queueState.intent)
        assertTrue(coordinator.currentSnapshot().storageWarning)
        assertEquals(listOf("q1", "q2"), store.state.items.map { it.queueItemId })
        assertEquals(1, player.liveCalls.size)
        assertEquals(1, player.videoCalls.size)
        coordinator.close()
    }

    @Test
    fun playNowLeavesLiveCancelsRetryAndPreparesOnlySelectedVideo() = runTest {
        val f = fixture()
        assertTrue(f.coordinator.playLive(spec))
        val staleGeneration = f.coordinator.currentSnapshot().generation
        f.coordinator.onError(staleGeneration, retryable)

        f.coordinator.playNow("video000002")
        f.coordinator.onError(staleGeneration, retryable)
        advanceTimeBy(60_000)
        runCurrent()
        advanceUntilIdle()

        assertNull(f.coordinator.currentSnapshot().live)
        assertEquals("q2", f.store.state.currentItem?.queueItemId)
        assertEquals(PlaybackIntent.PLAY, f.store.state.intent)
        assertEquals(FixVideoCall("video000002", 0, true), f.player.videoCalls.last())
        assertEquals(2, f.player.videoCalls.size)
        assertEquals(1, f.player.liveCalls.size)
        f.coordinator.close()
    }

    @Test
    fun selectQueuedLeavesLiveCancelsRetryAndPreparesOnlySelectedVideo() = runTest {
        val f = fixture()
        assertTrue(f.coordinator.playLive(spec))
        val staleGeneration = f.coordinator.currentSnapshot().generation
        f.coordinator.onError(staleGeneration, retryable)
        val version = f.coordinator.currentSnapshot().queueState.version

        val result = f.coordinator.selectQueued(
            "q2", version, 5_000, true, "select-live-0001", "select-fingerprint",
        )
        f.coordinator.onError(staleGeneration, retryable)
        advanceTimeBy(60_000)
        runCurrent()
        advanceUntilIdle()

        assertEquals(BatchAddResult.APPLIED, result)
        assertNull(f.coordinator.currentSnapshot().live)
        assertEquals("q2", f.store.state.currentItem?.queueItemId)
        assertEquals(FixVideoCall("video000002", 5_000, true), f.player.videoCalls.last())
        assertEquals(2, f.player.videoCalls.size)
        assertEquals(1, f.player.liveCalls.size)
        assertTrue(f.store.state.batchReceipts.any { it.key == "select-live-0001" })
        f.coordinator.close()
    }

    @Test
    fun clearAllDuringLiveCannotResurrectPreviousQueue() = runTest {
        val f = fixture()
        assertTrue(f.coordinator.playLive(spec))
        val version = f.coordinator.currentSnapshot().queueState.version

        assertTrue(f.coordinator.clearAll(version))
        f.coordinator.stopLive()
        advanceUntilIdle()

        assertNull(f.coordinator.currentSnapshot().live)
        assertTrue(f.store.state.items.isEmpty())
        assertEquals(PlaybackIntent.STOP, f.store.state.intent)
        assertEquals(1, f.player.liveCalls.size)
        assertEquals(1, f.player.videoCalls.size)
        f.coordinator.close()
    }

    @Test
    fun removingCurrentVideoDuringLiveKeepsActualQueueAndStopsLive() = runTest {
        val f = fixture()
        assertTrue(f.coordinator.playLive(spec))
        val version = f.coordinator.currentSnapshot().queueState.version

        val result = f.coordinator.programmeCommand(
            ProgrammeCommand.RemoveVideos(listOf("video000001")),
            version, "remove-live-0001", "remove-fingerprint",
        )
        f.coordinator.stopLive()
        advanceUntilIdle()

        assertEquals(BatchAddResult.APPLIED, result)
        assertNull(f.coordinator.currentSnapshot().live)
        assertEquals(listOf("q2"), f.store.state.items.map { it.queueItemId })
        assertEquals("q2", f.store.state.currentItem?.queueItemId)
        assertFalse(f.store.state.items.any { it.queueItemId == "q1" })
        assertEquals(PlaybackIntent.STOP, f.store.state.intent)
        assertEquals(1, f.player.liveCalls.size)
        assertEquals(1, f.player.videoCalls.size)
        f.coordinator.close()
    }

    @Test
    fun permanentLivePolicyFailureDoesNotReopenMaster() = runTest {
        val f = fixture()
        assertTrue(f.coordinator.playLive(spec))
        val failure = PlaybackFailure(
            PlaybackErrorKind.UNSUPPORTED,
            diagnostic = "LIVE_URL_POLICY",
            onlineRecovery = OnlineRecovery.NONE,
        )

        f.coordinator.onError(f.coordinator.currentSnapshot().generation, failure)
        advanceTimeBy(60_000)
        runCurrent()

        assertEquals(PlaybackStatus.ERROR, f.coordinator.currentSnapshot().status)
        assertEquals("LIVE_URL_POLICY", f.coordinator.currentSnapshot().error?.diagnostic)
        assertEquals(1, f.player.liveCalls.size)
        assertEquals(1, f.player.videoCalls.size)
        f.coordinator.close()
    }

    private fun TestScope.fixture(): FixFixture {
        val store = FixStore(initialState())
        val player = FixPlayer()
        val approvals = mutableSetOf(spec)
        val coordinator = start(store, player) { it in approvals }
        return FixFixture(coordinator, store, player, approvals)
    }

    private fun TestScope.start(
        store: QueueStore,
        player: FixPlayer,
        approval: (LiveStreamSpec) -> Boolean,
    ): PlaybackCoordinator {
        val coordinator = PlaybackCoordinator(
            FixSource(), store, player, this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            liveApproval = approval,
        )
        coordinator.start()
        advanceUntilIdle()
        player.position = 42_000
        return coordinator
    }

    private fun initialState(): QueueState = QueueState.Empty
        .add(QueueItem("q1", "video000001"))
        .add(QueueItem("q2", "video000002"))
        .withPosition(12_000)
        .play()

    private fun approvedChannel() = IptvChannel(
        id = "channel", feedId = "SD", name = "Channel", language = "eng",
        origin = ChannelOrigin.OFFICIAL,
        streams = listOf(IptvStream(spec.streamId, spec.url, approved = true)),
    )
}

private data class FixFixture(
    val coordinator: PlaybackCoordinator,
    val store: FixStore,
    val player: FixPlayer,
    val approvals: MutableSet<LiveStreamSpec>,
)

private class FixStore(var state: QueueState) : QueueStore {
    var failWrites = false
    override fun read(): QueueState = state
    override fun write(state: QueueState) {
        if (failWrites) throw IOException("synthetic queue write failure")
        this.state = state
    }
}

private class FixSource : YouTubeSource {
    override suspend fun resolve(videoId: String) = ResolvedVideo(
        videoId, "Test $videoId", 300,
        StreamSpec("https://media.invalid/$videoId.mp4", "video/mp4", emptyMap()),
        null, "fixture",
    )
}

private data class FixVideoCall(val videoId: String, val positionMs: Long, val playWhenReady: Boolean)
private data class FixLiveCall(val generation: Long, val spec: LiveStreamSpec, val playWhenReady: Boolean)

private class FixPlayer : PlaybackPlayer, LivePlaybackPlayer {
    val videoCalls = mutableListOf<FixVideoCall>()
    val liveCalls = mutableListOf<FixLiveCall>()
    var position = 0L
    var stopCalls = 0

    override fun setListener(listener: PlaybackPlayer.Listener) = Unit
    override fun prepare(generation: Long, video: ResolvedVideo, positionMs: Long, playWhenReady: Boolean) {
        position = positionMs
        videoCalls += FixVideoCall(video.videoId, positionMs, playWhenReady)
    }
    override fun prepareLive(generation: Long, spec: LiveStreamSpec, playWhenReady: Boolean) {
        position = 0
        liveCalls += FixLiveCall(generation, spec, playWhenReady)
    }
    override fun play() = Unit
    override fun pause() = Unit
    override fun stop() { stopCalls++; position = 0 }
    override fun currentPositionMs(): Long = position
    override fun release() = Unit
}

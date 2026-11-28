package dev.siyovush.parentcast.tv.iptv

import dev.siyovush.parentcast.tv.playback.LivePlaybackPlayer
import dev.siyovush.parentcast.tv.playback.PlaybackCoordinator
import dev.siyovush.parentcast.tv.playback.PlaybackPlayer
import dev.siyovush.parentcast.tv.queue.PlaybackIntent
import dev.siyovush.parentcast.tv.queue.QueueItem
import dev.siyovush.parentcast.tv.queue.QueueState
import dev.siyovush.parentcast.tv.queue.QueueStore
import dev.siyovush.parentcast.tv.youtube.ResolvedVideo
import dev.siyovush.parentcast.tv.youtube.StreamSpec
import dev.siyovush.parentcast.tv.youtube.YouTubeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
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
class IptvRuntimeStage3Test {
    @get:Rule
    val temporaryFolder = TemporaryFolder()
    private val spec = LiveStreamSpec("channel@SD", "one", "https://cdn.example/one.m3u8")
    private val otherSpec = LiveStreamSpec("channel@SD", "two", "https://cdn.example/two.m3u8")

    @Test
    fun defaultSeedHasNoApprovedChannels() {
        val runtime = IptvRuntime(temporaryFolder.newFile("iptv.json").also { it.delete() })
        assertTrue(runtime.catalog.childVisibleChannels.isEmpty())
        assertTrue(runtime.catalog.channels.flatMap { it.streams }.none { it.approved })
        assertTrue(approvedChannelCardsForTest(runtime.catalog).isEmpty())
    }

    @Test
    fun exactApprovalMetadataOrderAndCheckPersistWithoutGrantingOtherStreams() = runTest {
        val file = temporaryFolder.newFile("iptv.json")
        AtomicIptvCatalogStore(file).write(IptvCatalog(listOf(channel("channel", false), channel("other", false))))
        val runtime = IptvRuntime(file)

        assertEquals(IptvWriteResult.APPLIED, runtime.approve(spec))
        assertEquals(IptvWriteResult.UNCHANGED, runtime.approve(spec))
        assertEquals(IptvWriteResult.NOT_FOUND, runtime.approve(spec.copy(url = "https://cdn.example/changed.m3u8")))
        assertEquals(IptvWriteResult.APPLIED, runtime.setFavorite(spec.channelKey, true))
        assertEquals(IptvWriteResult.APPLIED, runtime.setNotes(spec.channelKey, "Семейная заметка"))
        assertEquals(IptvWriteResult.APPLIED, runtime.setLanguage(spec.channelKey, "ara"))
        assertEquals(IptvWriteResult.APPLIED, runtime.moveChannel("other@SD", true))
        assertEquals(
            IptvWriteResult.APPLIED,
            runtime.recordCheck(spec, StreamCheck(StreamAvailability.AVAILABLE, 100, "HTTP 200; synthetic")),
        )
        assertEquals(
            IptvWriteResult.APPLIED,
            runtime.recordCheck(otherSpec, StreamCheck(StreamAvailability.UNAVAILABLE, 101, "Synthetic failure")),
        )

        runtime.reload()
        val channels = runtime.catalog.channels
        assertEquals(listOf("other@SD", "channel@SD"), channels.map { it.key })
        val changed = runtime.catalog.channel(spec.channelKey)!!
        assertTrue(changed.favorite)
        assertEquals("Семейная заметка", changed.notes)
        assertEquals("ara", changed.language)
        assertTrue(changed.streams.single { it.id == spec.streamId }.approved)
        assertEquals(StreamAvailability.AVAILABLE, changed.streams.single { it.id == spec.streamId }.availability)
        assertFalse(changed.streams.single { it.id == otherSpec.streamId }.approved)
        assertEquals(StreamAvailability.UNAVAILABLE, changed.streams.single { it.id == otherSpec.streamId }.availability)
    }

    @Test
    fun revokeStorageFailureFailsClosedAndStopsCurrentLive() = runTest {
        val store = FailingCatalogStore(IptvCatalog(listOf(channel("channel", true))))
        val runtime = IptvRuntime(temporaryFolder.newFile("iptv.json"), store)
        val player = Stage3Player()
        val queueStore = Stage3QueueStore(QueueState.Empty.add(QueueItem("q1", "video000001")).play())
        val coordinator = PlaybackCoordinator(
            Stage3Source(), queueStore, player, this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            liveApproval = runtime::isApproved,
        )
        runtime.onCatalogChanged = { coordinator.onLiveApprovalChanged() }
        coordinator.start()
        advanceUntilIdle()
        player.position = 42_000
        assertTrue(coordinator.playLive(spec))
        store.failWrites = true

        assertEquals(IptvWriteResult.STORAGE_ERROR, runtime.revoke(spec))
        advanceTimeBy(60_000)
        runCurrent()
        advanceUntilIdle()

        assertNull(coordinator.currentSnapshot().live)
        assertEquals(PlaybackIntent.STOP, coordinator.currentSnapshot().queueState.intent)
        assertFalse(runtime.isApproved(spec))
        assertTrue(store.read().approvedStream(spec) != null)
        assertEquals(1, player.liveCalls.size)
        assertEquals(1, player.videoCalls.size)
        coordinator.close()
    }

    @Test
    fun checkStorageFailureDoesNotStopLiveOrChangeApproval() = runTest {
        val store = FailingCatalogStore(IptvCatalog(listOf(channel("channel", true))))
        val runtime = IptvRuntime(temporaryFolder.newFile("iptv.json"), store)
        val player = Stage3Player()
        val queueStore = Stage3QueueStore(QueueState.Empty.add(QueueItem("q1", "video000001")).play())
        val coordinator = PlaybackCoordinator(
            Stage3Source(), queueStore, player, this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            liveApproval = runtime::isApproved,
        )
        runtime.onCatalogChanged = { coordinator.onLiveApprovalChanged() }
        coordinator.start()
        advanceUntilIdle()
        player.position = 42_000
        assertTrue(coordinator.playLive(spec))
        store.failWrites = true

        assertEquals(
            IptvWriteResult.STORAGE_ERROR,
            runtime.recordCheck(spec, StreamCheck(StreamAvailability.AVAILABLE, 100, "synthetic")),
        )
        advanceTimeBy(60_000)
        runCurrent()
        advanceUntilIdle()

        assertEquals(spec, coordinator.currentSnapshot().live?.spec)
        assertTrue(runtime.isApproved(spec))
        assertNull(runtime.loadError)
        assertNull(runtime.catalog.channel(spec.channelKey)?.streams?.single { it.id == spec.streamId }?.check)
        assertEquals(1, player.liveCalls.size)
        assertEquals(1, player.videoCalls.size)
        coordinator.close()
    }

    private fun channel(id: String, approved: Boolean) = IptvChannel(
        id = id, feedId = "SD", name = id, language = "eng", origin = ChannelOrigin.OFFICIAL,
        streams = listOf(
            IptvStream("one", "https://cdn.example/one.m3u8", approved = approved),
            IptvStream("two", "https://cdn.example/two.m3u8", approved = false),
        ),
    )
}

private class FailingCatalogStore(var catalog: IptvCatalog) : IptvCatalogStore {
    var failWrites = false
    override fun read(): IptvCatalog = catalog
    override fun write(catalog: IptvCatalog) {
        if (failWrites) throw IOException("synthetic catalog write failure")
        this.catalog = catalog
    }
}

private class Stage3QueueStore(var state: QueueState) : QueueStore {
    override fun read(): QueueState = state
    override fun write(state: QueueState) { this.state = state }
}

private class Stage3Source : YouTubeSource {
    override suspend fun resolve(videoId: String) = ResolvedVideo(
        videoId, videoId, 300,
        StreamSpec("https://media.invalid/$videoId.mp4", "video/mp4", emptyMap()), null, "fixture",
    )
}

private class Stage3Player : PlaybackPlayer, LivePlaybackPlayer {
    val liveCalls = mutableListOf<LiveStreamSpec>()
    val videoCalls = mutableListOf<String>()
    var position = 0L
    override fun setListener(listener: PlaybackPlayer.Listener) = Unit
    override fun prepare(generation: Long, video: ResolvedVideo, positionMs: Long, playWhenReady: Boolean) {
        position = positionMs
        videoCalls += video.videoId
    }
    override fun prepareLive(generation: Long, spec: LiveStreamSpec, playWhenReady: Boolean) {
        position = 0
        liveCalls += spec
    }
    override fun play() = Unit
    override fun pause() = Unit
    override fun stop() { position = 0 }
    override fun currentPositionMs(): Long = position
    override fun release() = Unit
}

private fun approvedChannelCardsForTest(catalog: IptvCatalog): List<LiveStreamSpec> =
    catalog.childVisibleChannels.flatMap { channel ->
        channel.approvedStreams.map { LiveStreamSpec(channel.key, it.id, it.url) }
    }

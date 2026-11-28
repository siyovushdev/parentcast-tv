package dev.siyovush.parentcast.tv.iptv

import android.os.Handler
import android.os.Looper
import dev.siyovush.parentcast.tv.playback.LivePlaybackPlayer
import dev.siyovush.parentcast.tv.playback.PlaybackCoordinator
import dev.siyovush.parentcast.tv.playback.PlaybackPlayer
import dev.siyovush.parentcast.tv.queue.AtomicQueueStore
import dev.siyovush.parentcast.tv.queue.QueueState
import dev.siyovush.parentcast.tv.web.IptvApi
import dev.siyovush.parentcast.tv.web.MainThreadDispatcher
import dev.siyovush.parentcast.tv.youtube.ResolvedVideo
import dev.siyovush.parentcast.tv.youtube.YouTubeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class Stage4RuntimeConcurrencyTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun revokeWritesOffMainAndPublishesStopBeforeStorageRelease() {
        val spec = LiveStreamSpec("a@SD", "one", "https://cdn.example/a.m3u8")
        val enteredWrite = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val store = object : IptvCatalogStore {
            private var value = IptvCatalog(listOf(IptvChannel(
                id = "a", feedId = "SD", name = "A", language = "eng", origin = ChannelOrigin.IPTV_ORG,
                streams = listOf(IptvStream("one", spec.url, approved = true)),
            )))
            override fun read() = value
            override fun write(catalog: IptvCatalog) {
                enteredWrite.countDown()
                check(releaseWrite.await(5, TimeUnit.SECONDS))
                value = catalog
            }
        }
        val runtime = IptvRuntime(temporary.newFile(), store)
        val queueFile = temporary.newFile()
        AtomicQueueStore(queueFile).write(QueueState.Empty)
        val coordinator = PlaybackCoordinator(
            object : YouTubeSource {
                override suspend fun resolve(videoId: String): ResolvedVideo = error("No video expected")
            },
            AtomicQueueStore(queueFile),
            ConcurrencyPlayer(),
            CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined,
            autoResumeOnStartup = false,
            liveApproval = runtime::isApproved,
        )
        val handler = Handler(Looper.getMainLooper())
        val dispatcher = MainThreadDispatcher(handler)
        runtime.onCatalogChanged = { handler.post { coordinator.onLiveApprovalChanged() } }
        coordinator.start()
        assertTrue(coordinator.playLive(spec))
        val api = IptvApi(runtime, coordinator, dispatcher)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val response = worker.submit<Pair<Int, String>> {
                api.revoke(JSONObject().put("channelKey", spec.channelKey)
                    .put("streamId", spec.streamId).put("url", spec.url))
            }
            assertTrue(enteredWrite.await(2, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(dispatcher.call { runtime.isApproved(spec) })
            assertNull(coordinator.currentSnapshot().live)
            releaseWrite.countDown()
            while (!response.isDone) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertEquals(200, response.get(2, TimeUnit.SECONDS).first)
        } finally {
            releaseWrite.countDown()
            worker.shutdown()
            coordinator.close()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}

private class ConcurrencyPlayer : PlaybackPlayer, LivePlaybackPlayer {
    override fun setListener(listener: PlaybackPlayer.Listener) = Unit
    override fun prepare(generation: Long, video: ResolvedVideo, positionMs: Long, playWhenReady: Boolean) = Unit
    override fun prepareLive(generation: Long, spec: LiveStreamSpec, playWhenReady: Boolean) = Unit
    override fun play() = Unit
    override fun pause() = Unit
    override fun stop() = Unit
    override fun currentPositionMs() = 0L
    override fun release() = Unit
}

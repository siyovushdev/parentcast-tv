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
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class Stage4ReviewV3ConcurrencyTest {
    @get:Rule val temporary = TemporaryFolder()
    private val spec = LiveStreamSpec("a@SD", "one", "https://cdn.example/a.m3u8")

    @Test fun revokeMustPublishDenialWhileAnEarlierImportWriteIsBlocked() {
        val enteredImportWrite = CountDownLatch(1)
        val releaseImportWrite = CountDownLatch(1)
        val revokeAttempted = CountDownLatch(1)
        val denied = CountDownLatch(1)
        val writes = AtomicInteger()
        val store = object : IptvCatalogStore {
            private var value = initial()
            override fun read() = value
            override fun write(catalog: IptvCatalog) {
                if (writes.getAndIncrement() == 0) {
                    enteredImportWrite.countDown()
                    check(releaseImportWrite.await(10, TimeUnit.SECONDS))
                }
                value = catalog
            }
        }
        val runtime = IptvRuntime(temporary.newFile(), store)
        val coordinator = coordinator(runtime)
        val handler = Handler(Looper.getMainLooper())
        runtime.onCatalogChanged = {
            if (!runtime.isApproved(spec)) denied.countDown()
            handler.post { coordinator.onLiveApprovalChanged() }
        }
        val api = IptvApi(runtime, coordinator, MainThreadDispatcher(handler))
        val workers = Executors.newFixedThreadPool(2)
        val futures = mutableListOf<Future<*>>()
        try {
            futures += workers.submit<IptvWriteResult> {
                runtime.mergeImported(IptvCatalog(listOf(channel("b", false))))
            }
            assertTrue(enteredImportWrite.await(2, TimeUnit.SECONDS))
            futures += workers.submit<Pair<Int, String>> {
                revokeAttempted.countDown()
                api.revoke(request())
            }
            assertTrue(revokeAttempted.await(2, TimeUnit.SECONDS))
            val deniedBeforeRelease = denied.await(1, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            val allowedBeforeRelease = runtime.isApproved(spec)
            val liveBeforeRelease = coordinator.currentSnapshot().live
            releaseImportWrite.countDown()
            drain(futures)
            assertTrue("Revoke waited for unrelated disk I/O before publishing denial", deniedBeforeRelease)
            assertFalse(allowedBeforeRelease)
            assertNull(liveBeforeRelease)
            assertFalse("Late import publication must not undo the revoke", runtime.isApproved(spec))
        } finally {
            releaseImportWrite.countDown()
            drain(futures)
            workers.shutdown()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
            coordinator.close()
        }
    }

    @Test fun laterExplicitApproveMustNotEraseAnAlreadyRequestedLiveStop() {
        val revokedPublished = CountDownLatch(1)
        val approvedPublished = CountDownLatch(1)
        val store = object : IptvCatalogStore {
            private var value = initial()
            override fun read() = value
            override fun write(catalog: IptvCatalog) { value = catalog }
        }
        val runtime = IptvRuntime(temporary.newFile(), store)
        val coordinator = coordinator(runtime)
        val handler = Handler(Looper.getMainLooper())
        runtime.onCatalogChanged = {
            if (runtime.isApproved(spec)) approvedPublished.countDown() else revokedPublished.countDown()
            handler.post { coordinator.onLiveApprovalChanged() }
        }
        val api = IptvApi(runtime, coordinator, MainThreadDispatcher(handler))
        val workers = Executors.newFixedThreadPool(2)
        val futures = mutableListOf<Future<*>>()
        try {
            val revoke = workers.submit<Pair<Int, String>> { api.revoke(request()) }
            futures += revoke
            assertTrue(revokedPublished.await(2, TimeUnit.SECONDS))
            val approve = workers.submit<Pair<Int, String>> { api.approve(request()) }
            futures += approve
            assertTrue(approvedPublished.await(2, TimeUnit.SECONDS))
            assertTrue(runtime.isApproved(spec))
            drain(futures)
            assertEquals(200, revoke.get().first)
            assertEquals(200, approve.get().first)
            assertTrue("An explicit new grant is allowed", runtime.isApproved(spec))
            assertNull("Approval is not a play command; the prior revoke must still stop live",
                coordinator.currentSnapshot().live)
        } finally {
            drain(futures)
            workers.shutdown()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
            coordinator.close()
        }
    }

    @Test fun lateRevokeCallbackMustNotStopSeparatelyStartedPlayback() {
        val other = LiveStreamSpec("b@SD", "one", "https://cdn.example/b.m3u8")
        val revokedPublished = CountDownLatch(1)
        val approvedPublished = CountDownLatch(1)
        val store = object : IptvCatalogStore {
            private var value = IptvCatalog(listOf(channel("a", true), channel("b", true)))
            override fun read() = value
            override fun write(catalog: IptvCatalog) { value = catalog }
        }
        val runtime = IptvRuntime(temporary.newFile(), store)
        val coordinator = coordinator(runtime)
        val handler = Handler(Looper.getMainLooper())
        runtime.onCatalogChanged = {
            if (runtime.isApproved(spec)) approvedPublished.countDown() else revokedPublished.countDown()
            handler.post { coordinator.onLiveApprovalChanged() }
        }
        val api = IptvApi(runtime, coordinator, MainThreadDispatcher(handler))
        val workers = Executors.newFixedThreadPool(2)
        val futures = mutableListOf<Future<*>>()
        try {
            val revoke = workers.submit<Pair<Int, String>> { api.revoke(request()) }
            futures += revoke
            assertTrue(revokedPublished.await(2, TimeUnit.SECONDS))
            val approve = workers.submit<Pair<Int, String>> { api.approve(request()) }
            futures += approve
            assertTrue(approvedPublished.await(2, TimeUnit.SECONDS))
            assertTrue("A separate explicit play starts a new live identity", coordinator.playLive(other))

            drain(futures)

            assertEquals(200, revoke.get().first)
            assertEquals(200, approve.get().first)
            assertEquals(other, coordinator.currentSnapshot().live?.spec)
        } finally {
            drain(futures)
            workers.shutdown()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
            coordinator.close()
        }
    }

    @Test fun newerRevokeSurvivesBlockedApproveImportAndReload() {
        val firstWriteEntered = CountDownLatch(1)
        val releaseFirstWrite = CountDownLatch(1)
        val secondRevokePublished = CountDownLatch(1)
        val successfulWrites = AtomicInteger()
        val store = object : IptvCatalogStore {
            private var value = initial()
            var failWrites = false
            override fun read() = value
            override fun write(catalog: IptvCatalog) {
                if (failWrites) throw IOException("synthetic write failure")
                if (successfulWrites.getAndIncrement() == 0) {
                    firstWriteEntered.countDown()
                    check(releaseFirstWrite.await(10, TimeUnit.SECONDS))
                }
                value = catalog
            }
        }
        val runtime = IptvRuntime(temporary.newFile(), store)
        val coordinator = coordinator(runtime)
        val handler = Handler(Looper.getMainLooper())
        runtime.onCatalogChanged = {
            if (runtime.revocationGeneration(spec) >= 2L) secondRevokePublished.countDown()
            handler.post { coordinator.onLiveApprovalChanged() }
        }
        val api = IptvApi(runtime, coordinator, MainThreadDispatcher(handler))
        val workers = Executors.newFixedThreadPool(4)
        val futures = mutableListOf<Future<*>>()
        try {
            store.failWrites = true
            assertEquals(IptvWriteResult.STORAGE_ERROR, runtime.revoke(spec))
            store.failWrites = false
            runtime.reload()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(runtime.isApproved(spec))

            val approve = workers.submit<Pair<Int, String>> { api.approve(request()) }
            futures += approve
            assertTrue(firstWriteEntered.await(2, TimeUnit.SECONDS))
            val revoke = workers.submit<Pair<Int, String>> { api.revoke(request()) }
            futures += revoke
            assertTrue(secondRevokePublished.await(2, TimeUnit.SECONDS))
            val imported = workers.submit<IptvWriteResult> {
                runtime.mergeImported(IptvCatalog(listOf(channel("b", false))))
            }
            futures += imported
            val reloaded = workers.submit<Unit> { runtime.reload() }
            futures += reloaded
            assertFalse(runtime.isApproved(spec))

            releaseFirstWrite.countDown()
            drain(futures)

            assertEquals(200, approve.get().first)
            assertEquals(200, revoke.get().first)
            assertEquals(IptvWriteResult.APPLIED, imported.get())
            reloaded.get()
            assertFalse("An older approve must not clear a newer pending revoke", runtime.isApproved(spec))
            assertEquals(2L, runtime.revocationGeneration(spec))
            assertTrue(runtime.catalog.channels.any { it.key == "b@SD" })
            assertFalse(store.read().approvedStream(spec) != null)
            assertEquals(200, api.approve(request()).first)
            assertTrue("Only a later explicit approve grants the exact URL again", runtime.isApproved(spec))
        } finally {
            releaseFirstWrite.countDown()
            drain(futures)
            workers.shutdown()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
            coordinator.close()
        }
    }

    private fun request() = JSONObject().put("channelKey", spec.channelKey)
        .put("streamId", spec.streamId).put("url", spec.url)

    private fun initial() = IptvCatalog(listOf(channel("a", true)))

    private fun channel(id: String, approved: Boolean) = IptvChannel(
        id = id, feedId = "SD", name = id, language = "eng", origin = ChannelOrigin.IPTV_ORG,
        streams = listOf(IptvStream("one", "https://cdn.example/$id.m3u8", approved = approved)),
    )

    private fun coordinator(runtime: IptvRuntime): PlaybackCoordinator {
        val queue = AtomicQueueStore(temporary.newFile())
        queue.write(QueueState.Empty)
        return PlaybackCoordinator(
            object : YouTubeSource {
                override suspend fun resolve(videoId: String): ResolvedVideo = error("No video expected")
            }, queue, V3Player(), CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined, autoResumeOnStartup = false,
            liveApproval = runtime::isApproved,
        ).also { it.start(); assertTrue(it.playLive(spec)) }
    }

    private fun drain(futures: List<Future<*>>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (futures.any { !it.isDone } && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Workers did not complete after storage/main release", futures.all { it.isDone })
    }
}

private class V3Player : PlaybackPlayer, LivePlaybackPlayer {
    override fun setListener(listener: PlaybackPlayer.Listener) = Unit
    override fun prepare(generation: Long, video: ResolvedVideo, positionMs: Long, playWhenReady: Boolean) = Unit
    override fun prepareLive(generation: Long, spec: LiveStreamSpec, playWhenReady: Boolean) = Unit
    override fun play() = Unit
    override fun pause() = Unit
    override fun stop() = Unit
    override fun currentPositionMs() = 0L
    override fun release() = Unit
}

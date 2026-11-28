package dev.siyovush.parentcast.tv.iptv

import android.os.Handler
import android.os.Looper
import dev.siyovush.parentcast.tv.playback.LivePlaybackPlayer
import dev.siyovush.parentcast.tv.playback.PlaybackCoordinator
import dev.siyovush.parentcast.tv.playback.PlaybackPlayer
import dev.siyovush.parentcast.tv.queue.QueueState
import dev.siyovush.parentcast.tv.queue.QueueStore
import dev.siyovush.parentcast.tv.web.IptvApi
import dev.siyovush.parentcast.tv.web.CallDispatcher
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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class Stage4ReviewV4OrderingTest {
    @get:Rule val temporary = TemporaryFolder()
    private val spec = LiveStreamSpec("a@SD", "one", "https://cdn.example/a.m3u8")

    @Test fun revokeDuringFirstApproveMustSuppressItsLatePublication() {
        val enteredWrite = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val revokeObserved = CountDownLatch(1)
        val revokeThread = AtomicReference<Thread>()
        val store = object : IptvCatalogStore {
            private var value = catalog(false)
            private var writes = 0
            override fun read() = value
            override fun write(catalog: IptvCatalog) {
                if (writes++ == 0) {
                    enteredWrite.countDown()
                    check(releaseWrite.await(10, TimeUnit.SECONDS))
                }
                value = catalog
            }
        }
        val runtime = IptvRuntime(temporary.newFile(), store)
        val coordinator = coordinator(runtime)
        val handler = Handler(Looper.getMainLooper())
        runtime.onCatalogChanged = {
            if (runtime.revocationGeneration(spec) > 0) revokeObserved.countDown()
            handler.post { coordinator.onLiveApprovalChanged() }
        }
        val main = MainThreadDispatcher(handler)
        val dispatcher = object : CallDispatcher {
            override fun <T> call(block: () -> T): T {
                if (Thread.currentThread() === revokeThread.get()) revokeObserved.countDown()
                return main.call(block)
            }
            override fun post(block: () -> Unit) = main.post(block)
        }
        val api = IptvApi(runtime, coordinator, dispatcher)
        val workers = Executors.newFixedThreadPool(2)
        val futures = mutableListOf<Future<*>>()
        try {
            val approve = workers.submit<Pair<Int, String>> { api.approve(request()) }
            futures += approve
            assertTrue(enteredWrite.await(2, TimeUnit.SECONDS))
            val revoke = workers.submit<Pair<Int, String>> {
                revokeThread.set(Thread.currentThread())
                api.revoke(request())
            }
            futures += revoke
            assertTrue(revokeObserved.await(2, TimeUnit.SECONDS))
            val denyBeforeRelease = runtime.revocationGeneration(spec) > 0
            shadowOf(Looper.getMainLooper()).idle()
            releaseWrite.countDown()
            drain(futures)
            assertEquals(200, revoke.get().first)
            assertEquals(200, approve.get().first)
            assertFalse("Older first approve must not override the later explicit revoke", runtime.isApproved(spec))
            assertFalse("Successful revoke must also reach disk", store.read().approvedStream(spec) != null)
            assertTrue("Deny must be recorded even when the published channel is still unapproved", denyBeforeRelease)
        } finally {
            releaseWrite.countDown()
            drain(futures)
            workers.shutdown()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
            coordinator.close()
        }
    }

    @Test fun revokeDuringAnAlreadyAcceptedPlayMustNotBecomeItsStartingGeneration() {
        val enteredQueueWrite = CountDownLatch(1)
        val releaseQueueWrite = CountDownLatch(1)
        val revoked = CountDownLatch(1)
        val reapproved = CountDownLatch(1)
        val queue = object : QueueStore {
            private var value = QueueState.Empty
            var blockNextWrite = false
            override fun read() = value
            override fun write(state: QueueState) {
                if (blockNextWrite) {
                    blockNextWrite = false
                    enteredQueueWrite.countDown()
                    check(releaseQueueWrite.await(10, TimeUnit.SECONDS))
                }
                value = state
            }
        }
        val store = ReviewerV4CatalogStore(catalog(true))
        val runtime = IptvRuntime(temporary.newFile(), store)
        val coordinator = coordinator(runtime, queue)
        val handler = Handler(Looper.getMainLooper())
        runtime.onCatalogChanged = {
            if (runtime.isApproved(spec)) reapproved.countDown() else revoked.countDown()
            handler.post { coordinator.onLiveApprovalChanged() }
        }
        val api = IptvApi(runtime, coordinator, MainThreadDispatcher(handler))
        val workers = Executors.newFixedThreadPool(3)
        val futures = CopyOnWriteArrayList<Future<*>>()
        val responses = ConcurrentLinkedQueue<Pair<Int, String>>()
        try {
            queue.blockNextWrite = true
            val ordering = workers.submit {
                try {
                    check(enteredQueueWrite.await(2, TimeUnit.SECONDS))
                    futures += workers.submit<Pair<Int, String>> {
                        api.revoke(request()).also { responses.add(it) }
                    }
                    check(revoked.await(2, TimeUnit.SECONDS))
                    futures += workers.submit<Pair<Int, String>> {
                        api.approve(request()).also { responses.add(it) }
                    }
                    check(reapproved.await(2, TimeUnit.SECONDS))
                } finally {
                    releaseQueueWrite.countDown()
                }
            }
            futures += ordering
            api.play(request())
            ordering.get(2, TimeUnit.SECONDS)
            drain(futures)
            assertEquals(2, responses.size)
            assertTrue(responses.all { it.first == 200 })
            assertTrue("The later explicit grant may authorize a future separate play", runtime.isApproved(spec))
            assertNull("The pre-revoke play must still be cancelled; there was no later play request",
                coordinator.currentSnapshot().live)
        } finally {
            releaseQueueWrite.countDown()
            drain(futures)
            workers.shutdown()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
            coordinator.close()
        }
    }

    @Test fun separatelyRequestedSameSpecPlayAfterNewApproveSurvivesOldCallback() {
        val runtime = IptvRuntime(temporary.newFile(), ReviewerV4CatalogStore(catalog(true)))
        val coordinator = coordinator(runtime)
        val handler = Handler(Looper.getMainLooper())
        runtime.onCatalogChanged = { handler.post { coordinator.onLiveApprovalChanged() } }
        IptvApi(runtime, coordinator, MainThreadDispatcher(handler))
        assertTrue(coordinator.playLive(spec))
        val worker = Executors.newSingleThreadExecutor()
        try {
            worker.submit {
                assertEquals(IptvWriteResult.APPLIED, runtime.revoke(spec))
                assertEquals(IptvWriteResult.APPLIED, runtime.approve(spec))
            }.get(2, TimeUnit.SECONDS)
            assertTrue(coordinator.playLive(spec))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(spec, coordinator.currentSnapshot().live?.spec)
        } finally {
            worker.shutdown()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
            coordinator.close()
        }
    }

    private fun request() = JSONObject().put("channelKey", spec.channelKey)
        .put("streamId", spec.streamId).put("url", spec.url)

    private fun catalog(approved: Boolean) = IptvCatalog(listOf(IptvChannel(
        id = "a", feedId = "SD", name = "A", language = "eng", origin = ChannelOrigin.IPTV_ORG,
        streams = listOf(IptvStream("one", spec.url, approved = approved)),
    )))

    private fun coordinator(runtime: IptvRuntime, queue: QueueStore = object : QueueStore {
        private var value = QueueState.Empty
        override fun read() = value
        override fun write(state: QueueState) { value = state }
    }): PlaybackCoordinator = PlaybackCoordinator(
        object : YouTubeSource {
            override suspend fun resolve(videoId: String): ResolvedVideo = error("No video expected")
        }, queue, ReviewerV4Player(), CoroutineScope(Dispatchers.Unconfined),
        ioDispatcher = Dispatchers.Unconfined, autoResumeOnStartup = false,
        liveApproval = runtime::isApproved,
    ).also { it.start() }

    private fun drain(futures: List<Future<*>>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (futures.any { !it.isDone } && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Workers did not complete after release", futures.all { it.isDone })
    }
}

private class ReviewerV4CatalogStore(private var value: IptvCatalog) : IptvCatalogStore {
    override fun read() = value
    override fun write(catalog: IptvCatalog) { value = catalog }
}

private class ReviewerV4Player : PlaybackPlayer, LivePlaybackPlayer {
    override fun setListener(listener: PlaybackPlayer.Listener) = Unit
    override fun prepare(generation: Long, video: ResolvedVideo, positionMs: Long, playWhenReady: Boolean) = Unit
    override fun prepareLive(generation: Long, spec: LiveStreamSpec, playWhenReady: Boolean) = Unit
    override fun play() = Unit
    override fun pause() = Unit
    override fun stop() = Unit
    override fun currentPositionMs() = 0L
    override fun release() = Unit
}

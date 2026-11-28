package dev.siyovush.parentcast.tv.iptv

import android.os.Handler
import android.os.Looper
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import dev.siyovush.parentcast.tv.playback.LivePlaybackPlayer
import dev.siyovush.parentcast.tv.playback.OnlineRecovery
import dev.siyovush.parentcast.tv.playback.PlaybackCoordinator
import dev.siyovush.parentcast.tv.playback.PlaybackErrorKind
import dev.siyovush.parentcast.tv.playback.PlaybackFailure
import dev.siyovush.parentcast.tv.playback.PlaybackPlayer
import dev.siyovush.parentcast.tv.playback.classifyPlaybackError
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class Stage5ReviewRegressionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val a = LiveStreamSpec("a@SD", "one", "https://cdn.example/a.m3u8")
    private val b = LiveStreamSpec("a@SD", "two", "https://cdn.example/b.m3u8")
    private val temporaryFailure = PlaybackFailure(
        PlaybackErrorKind.NETWORK, onlineRecovery = OnlineRecovery.NETWORK,
    )

    @Test fun revokeOfCurrentDuringFallbackSelectionMustStillStopTheSession() = runTest {
        val f = fixture()
        val selecting = CountDownLatch(1)
        val denied = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        f.runtime.onCatalogChanged = {
            if (!f.runtime.isApproved(a)) denied.countDown()
            f.handler.post { f.coordinator.onLiveApprovalChanged() }
        }
        f.coordinator.setLiveBackupSource { key ->
            selecting.countDown()
            check(denied.await(3, TimeUnit.SECONDS))
            f.runtime.approvedBackups(key)
        }
        val revoke = worker.submit<Pair<Int, String>> {
            check(selecting.await(5, TimeUnit.SECONDS))
            f.api.revoke(request(a))
        }
        try {
            repeatRetries(f)
            f.coordinator.onError(f.coordinator.currentSnapshot().generation, temporaryFailure)
            drain(revoke)
            assertEquals(200, revoke.get().first)
            assertFalse(f.runtime.isApproved(a))
            assertTrue(f.runtime.isApproved(b))
            assertNull("Revoking the current A must cancel its automatic transition to B",
                f.coordinator.currentSnapshot().live)
            assertTrue("No separate play authorized a session after the revoke", f.player.calls.none { it == b })
        } finally {
            selecting.countDown()
            denied.countDown()
            drain(revoke)
            worker.shutdown()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
            f.coordinator.close()
        }
    }

    @Test fun permanentlyMissingPrimaryMustUseAnExplicitApprovedBackupWithoutRetryingPrimary() = runTest {
        val f = fixture()
        try {
            val http = HttpDataSource.InvalidResponseCodeException(
                404, null, null, emptyMap(),
                DataSpec.Builder().setUri(a.url).build(), byteArrayOf(),
            )
            val failure = classifyPlaybackError(
                PlaybackException("HTTP 404", http, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS),
                online = false, live = true,
            )
            assertEquals(OnlineRecovery.NONE, failure.onlineRecovery)
            f.coordinator.onError(f.coordinator.currentSnapshot().generation, failure)
            advanceUntilIdle()
            assertEquals("A dead primary must not prevent use of an explicitly assigned backup",
                b, f.coordinator.currentSnapshot().live?.spec)
            assertEquals(listOf(a, b), f.player.calls)
        } finally {
            f.coordinator.close()
        }
    }

    @Test fun oversizedXmlTitleMustBeRejectedBeforeTheWholeTokenIsRead() {
        val xml = "<tv><channel id=\"a@SD\"/><programme channel=\"a@SD\" " +
            "start=\"20261109110000 +0000\" stop=\"20261109130000 +0000\"><title>" +
            "x".repeat(1024 * 1024) + "</title></programme></tv>"
        assertEarlyTokenLimit(xml)
    }

    @Test fun oversizedXmlAttributeMustBeRejectedBeforeTheWholeTokenIsRead() {
        assertEarlyTokenLimit("<tv><channel id=\"" + "x".repeat(1024 * 1024) + "\"/></tv>")
    }

    private fun assertEarlyTokenLimit(xml: String) {
        val source = ReviewerS5CountingInput(xml.toByteArray())
        var rejected = false
        try {
            IptvEpgFetcher().parseCompressed(source, setOf(a.channelKey),
                Instant.parse("2026-11-09T12:00:00Z").toEpochMilli())
        } catch (_: IptvEpgException) {
            rejected = true
        }
        assertTrue("Token limits must act before XmlPullParser materializes a 1 MiB value; read=${source.count}",
            source.count <= 64 * 1024)
        assertTrue("Oversized XML tokens must fail with a bounded error", rejected)
    }

    private fun TestScope.fixture(): ReviewerS5Fixture {
        val catalogStore = object : IptvCatalogStore {
            private var value = IptvCatalog(listOf(IptvChannel(
                id = "a", feedId = "SD", name = "A", language = "eng", origin = ChannelOrigin.IPTV_ORG,
                streams = listOf(IptvStream("one", a.url, approved = true), IptvStream("two", b.url, approved = true)),
            )))
            override fun read() = value
            override fun write(catalog: IptvCatalog) { value = catalog }
        }
        val runtime = IptvRuntime(temporary.newFile(), catalogStore)
        assertEquals(IptvWriteResult.APPLIED, runtime.setBackup(b, 1))
        val queue = object : QueueStore {
            private var value = QueueState.Empty
            override fun read() = value
            override fun write(state: QueueState) { value = state }
        }
        val player = ReviewerS5Player()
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
        return ReviewerS5Fixture(runtime, coordinator, api, handler, player)
    }

    private fun TestScope.repeatRetries(f: ReviewerS5Fixture) {
        listOf(1_000L, 2_000L, 4_000L).forEach { wait ->
            f.coordinator.onError(f.coordinator.currentSnapshot().generation, temporaryFailure)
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
        assertTrue("Worker did not complete after releasing the controlled ordering", future.isDone)
    }
}

private data class ReviewerS5Fixture(
    val runtime: IptvRuntime, val coordinator: PlaybackCoordinator, val api: IptvApi,
    val handler: Handler, val player: ReviewerS5Player,
)

private class ReviewerS5CountingInput(bytes: ByteArray) : FilterInputStream(ByteArrayInputStream(bytes)) {
    var count = 0
        private set
    override fun read(): Int = super.read().also { if (it >= 0) count++ }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        super.read(buffer, offset, length).also { if (it > 0) count += it }
}

private class ReviewerS5Player : PlaybackPlayer, LivePlaybackPlayer {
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

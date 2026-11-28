package dev.siyovush.parentcast.tv.playback

import dev.siyovush.parentcast.tv.iptv.LiveStreamSpec
import dev.siyovush.parentcast.tv.queue.BatchAddResult
import dev.siyovush.parentcast.tv.queue.ChildScreen
import dev.siyovush.parentcast.tv.queue.PlaybackIntent
import dev.siyovush.parentcast.tv.queue.ProgrammeCommand
import dev.siyovush.parentcast.tv.queue.QueueGroup
import dev.siyovush.parentcast.tv.queue.QueueGroupSource
import dev.siyovush.parentcast.tv.queue.QueueItem
import dev.siyovush.parentcast.tv.queue.QueueState
import dev.siyovush.parentcast.tv.queue.QueueStore
import dev.siyovush.parentcast.tv.youtube.ResolvedVideo
import dev.siyovush.parentcast.tv.youtube.StreamSpec
import dev.siyovush.parentcast.tv.youtube.YouTubeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveReturnGroupRegressionTest {
    private val spec = LiveStreamSpec("channel@SD", "approved", "https://cdn.example/live.m3u8")

    @Test
    fun deletedOriginalGroupLeavesStopWithoutEnteringGlobalQueue() = runTest {
        assertInvalidOriginalGroupStops(groupSurvives = false)
    }

    @Test
    fun originalGroupWithoutSavedVideoLeavesStopWithoutEnteringGlobalQueue() = runTest {
        assertInvalidOriginalGroupStops(groupSurvives = true)
    }

    @Test
    fun originallyUngroupedReturnKeepsLegalPlaybackAndQueueAdvance() = runTest {
        val fixture = fixture(grouped = false)
        fixture.coordinator.stopLive()
        advanceUntilIdle()

        assertEquals(PlaybackIntent.PLAY, fixture.store.state.intent)
        assertEquals(listOf("video000001", "video000001"), fixture.player.videoCalls)
        assertEquals(42_000, fixture.store.state.positionMs)

        fixture.coordinator.onEnded(fixture.coordinator.currentSnapshot().generation)
        advanceUntilIdle()
        assertEquals("video000002", fixture.player.videoCalls.last())
        fixture.coordinator.close()
    }

    @Test
    fun validOriginalGroupReturnResumesAndAdvancesOnlyInsideGroup() = runTest {
        val fixture = fixture(grouped = true)
        fixture.coordinator.stopLive()
        advanceUntilIdle()

        assertEquals(PlaybackIntent.PLAY, fixture.store.state.intent)
        assertEquals(fixture.groupId, fixture.store.state.activeGroupId)
        assertEquals(listOf("video000001", "video000001"), fixture.player.videoCalls)
        assertEquals(42_000, fixture.store.state.positionMs)

        fixture.coordinator.onEnded(fixture.coordinator.currentSnapshot().generation)
        advanceUntilIdle()
        assertEquals("video000003", fixture.player.videoCalls.last())
        assertFalse("video000002" in fixture.player.videoCalls)
        fixture.coordinator.close()
    }

    private suspend fun TestScope.assertInvalidOriginalGroupStops(groupSurvives: Boolean) {
        val fixture = fixture(grouped = true, groupSurvives = groupSurvives)
        val coordinator = fixture.coordinator
        val version = coordinator.currentSnapshot().queueState.version
        assertEquals(
            BatchAddResult.APPLIED,
            coordinator.programmeCommand(
                ProgrammeCommand.Membership(listOf("video000001"), fixture.groupId, null, "REMOVE"),
                version, "remove-return-membership", "return-membership-fingerprint",
            ),
        )
        val actualProgramme = coordinator.currentSnapshot().queueState
        assertFalse(actualProgramme.groups.any {
            it.id == fixture.groupId && "video000001" in it.videoIds
        })

        coordinator.stopLive()
        advanceUntilIdle()
        coordinator.onEnded(coordinator.currentSnapshot().generation)
        advanceUntilIdle()

        assertFalse("An unrelated queue video must never autoplay", "video000002" in fixture.player.videoCalls)
        assertEquals(listOf("video000001"), fixture.player.videoCalls)
        assertEquals(PlaybackIntent.STOP, coordinator.currentSnapshot().queueState.intent)
        assertNull(coordinator.currentSnapshot().live)
        assertEquals(42_000, fixture.store.state.positionMs)
        assertEquals(actualProgramme.items, fixture.store.state.items)
        assertEquals(actualProgramme.groups, fixture.store.state.groups)
        assertEquals(actualProgramme.batchReceipts, fixture.store.state.batchReceipts)
        coordinator.close()
    }

    private fun TestScope.fixture(grouped: Boolean, groupSurvives: Boolean = true): ReturnGroupFixture {
        val groupId = "g_" + "a".repeat(32)
        val originalMembers = if (groupSurvives) {
            listOf("video000001", "video000003")
        } else {
            listOf("video000001")
        }
        val groups = if (grouped) {
            listOf(QueueGroup(groupId, "Selected programme", originalMembers, QueueGroupSource.CUSTOM))
        } else {
            emptyList()
        }
        val initial = QueueState.Empty
            .add(QueueItem("q1", "video000001"))
            .add(QueueItem("q2", "video000002"))
            .add(QueueItem("q3", "video000003"))
            .copy(
                groups = groups,
                activeGroupId = groupId.takeIf { grouped },
                childScreen = if (grouped) ChildScreen(true, listOf(groupId)) else ChildScreen(),
            )
            .play()
        val store = ReturnGroupStore(initial)
        val player = ReturnGroupPlayer()
        val source = object : YouTubeSource {
            override suspend fun resolve(videoId: String) = ResolvedVideo(
                videoId, videoId, 300,
                StreamSpec("https://media.invalid/$videoId.mp4", "video/mp4", emptyMap()),
                null, "fixture",
            )
        }
        val coordinator = PlaybackCoordinator(
            source, store, player, this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            liveApproval = { it == spec },
        )
        coordinator.start()
        advanceUntilIdle()
        player.position = 42_000
        check(coordinator.playLive(spec))
        return ReturnGroupFixture(coordinator, store, player, groupId)
    }
}

private data class ReturnGroupFixture(
    val coordinator: PlaybackCoordinator,
    val store: ReturnGroupStore,
    val player: ReturnGroupPlayer,
    val groupId: String,
)

private class ReturnGroupStore(var state: QueueState) : QueueStore {
    override fun read(): QueueState = state
    override fun write(state: QueueState) { this.state = state }
}

private class ReturnGroupPlayer : PlaybackPlayer, LivePlaybackPlayer {
    val videoCalls = mutableListOf<String>()
    var position = 0L
    override fun setListener(listener: PlaybackPlayer.Listener) = Unit
    override fun prepare(generation: Long, video: ResolvedVideo, positionMs: Long, playWhenReady: Boolean) {
        videoCalls += video.videoId
        position = positionMs
    }
    override fun prepareLive(generation: Long, spec: LiveStreamSpec, playWhenReady: Boolean) { position = 0 }
    override fun play() = Unit
    override fun pause() = Unit
    override fun stop() { position = 0 }
    override fun currentPositionMs(): Long = position
    override fun release() = Unit
}

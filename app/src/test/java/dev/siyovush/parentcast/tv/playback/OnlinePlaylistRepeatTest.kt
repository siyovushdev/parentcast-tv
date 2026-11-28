package dev.siyovush.parentcast.tv.playback

import dev.siyovush.parentcast.tv.queue.*
import dev.siyovush.parentcast.tv.youtube.ResolvedVideo
import dev.siyovush.parentcast.tv.youtube.StreamSpec
import dev.siyovush.parentcast.tv.youtube.YouTubeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OnlinePlaylistRepeatTest {
    private val first = QueueItem("first", "video000001")
    private val second = QueueItem("second", "vk:-123_456")
    private val outside = QueueItem("outside", "video000003")
    private val group = QueueGroup.fixed("source", "Родительский список", listOf(second.videoId, first.videoId), QueueGroupSource.COLLECTION)
    private val stored = QueueState(items = listOf(first, outside, second), currentIndex = 0, groups = listOf(group))

    @Test fun onlineGroupResolvesOnlyTheCurrentItemAndRepeatsInSavedOrder() = runTest {
        val requests = mutableListOf<String>()
        val prepared = mutableListOf<Pair<String, Long>>()
        val online = object : YouTubeSource {
            override suspend fun resolve(videoId: String): ResolvedVideo {
                requests += videoId
                return ResolvedVideo(videoId, videoId, 100, StreamSpec("parentcast-online://video", "video/mp4", emptyMap()), null, "")
            }
        }
        val store = object : QueueStore {
            var snapshot = stored
            override fun read() = snapshot
            override fun write(state: QueueState) { snapshot = state }
        }
        val player = object : PlaybackPlayer {
            override fun setListener(listener: PlaybackPlayer.Listener) = Unit
            override fun prepare(generation: Long, video: ResolvedVideo, positionMs: Long, playWhenReady: Boolean) {
                assertTrue(playWhenReady)
                prepared += video.videoId to positionMs
            }
            override fun play() = Unit
            override fun pause() = Unit
            override fun stop() = Unit
            override fun currentPositionMs() = 1_000L
            override fun release() = Unit
        }
        val offline = object : YouTubeSource {
            override suspend fun resolve(videoId: String): ResolvedVideo = error("Online playlist reached the ordinary source")
        }
        val coordinator = PlaybackCoordinator(offline, store, player, this, StandardTestDispatcher(testScheduler), onlinePlaylistSource = online)
        coordinator.start()
        assertEquals(BatchAddResult.APPLIED, coordinator.selectQueued(second.queueItemId, 0, 0, true, "start", "start", group.id, onlinePlaylist = true))
        assertEquals(BatchAddResult.REPLAY, coordinator.selectQueued(second.queueItemId, 0, 0, true, "start", "start", group.id, onlinePlaylist = true))
        runCurrent()
        assertEquals(listOf(second.videoId), requests)
        fun finish() { coordinator.onEnded(coordinator.currentSnapshot().generation); runCurrent() }
        fun setRepeat(mode: RepeatMode) {
            assertEquals(BatchAddResult.APPLIED, coordinator.programmeCommand(ProgrammeCommand.Repeat(mode), store.snapshot.version, mode.name, mode.name))
        }
        setRepeat(RepeatMode.PLAYLIST)
        finish()
        finish()
        assertEquals(listOf(second.videoId, first.videoId, second.videoId), requests)
        setRepeat(RepeatMode.ONE)
        finish()
        assertEquals(second.videoId to 0L, prepared.last())
        coordinator.next()
        runCurrent()
        assertEquals(first.videoId, requests.last())
        assertEquals(5, requests.size)
        assertEquals(BatchAddResult.APPLIED, coordinator.programmeCommand(ProgrammeCommand.StopAfter(true), store.snapshot.version, "stop", "stop"))
        finish()
        assertEquals(PlaybackIntent.STOP, store.snapshot.intent)
        assertEquals(5, requests.size)
        assertEquals(stored.items, store.snapshot.items)
        assertEquals(stored.groups, store.snapshot.groups)
        coordinator.close()
    }

    @Test fun oldSnapshotsDefaultToOffAndTheTemporaryNextVideoReturnsToTheOnlineLoop() {
        val restored = QueueSnapshotCodec.decode(JSONObject(QueueSnapshotCodec.encode(stored)).apply {
            remove("onlineGroupId")
            remove("repeatMode")
        }.toString())
        assertFalse(restored.onlinePlaylistActive)
        assertEquals(RepeatMode.OFF, restored.repeatMode)

        val last = stored.copy(activeGroupId = group.id, onlineGroupId = group.id, intent = PlaybackIntent.PLAY,
            repeatMode = RepeatMode.PLAYLIST, playNext = NextVideo(outside.videoId))
        val queued = last.afterCompletion()
        assertEquals(outside, queued.currentItem)
        assertFalse(queued.onlinePlaylistActive)
        val next = QueueSnapshotCodec.decode(QueueSnapshotCodec.encode(queued)).afterCompletion()
        assertEquals(second, next.currentItem)
        assertTrue(next.onlinePlaylistActive)
    }
}

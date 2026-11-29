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

        val selected = coordinator.currentSnapshot().queueState
        assertEquals(BatchAddResult.APPLIED, coordinator.selectQueued(first.queueItemId, selected.version, 0, true, "again", "again", group.id, onlinePlaylist = true))
        runCurrent()
        val generation = coordinator.currentSnapshot().generation
        val queueEntry = OnlineQueueEntry(videoId = outside.videoId)
        assertEquals(BatchAddResult.APPLIED, coordinator.programmeCommand(ProgrammeCommand.EnqueueOnline(queueEntry), store.snapshot.version, "enqueue-online", "enqueue-online"))
        assertEquals(generation, coordinator.currentSnapshot().generation)
        assertEquals(first.videoId, requests.last())
        finish()
        assertTrue(coordinator.currentSnapshot().queueState.onlineSingleActive)
        assertEquals(outside.videoId to 0L, prepared.last())
        assertTrue(store.snapshot.onlineQueue.isEmpty())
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

    @Test fun queuedOnlineVideosAndPlaylistsAdvanceInOrderWithStopAndRepeat() {
        val clip = OnlineQueueEntry(videoId = outside.videoId)
        val playlist = OnlineQueueEntry(groupId = group.id)
        val last = QueueItem("last", "video000004")
        val lastClip = OnlineQueueEntry(videoId = last.videoId)
        val watching = stored.copy(items = stored.items + last, activeGroupId = group.id, onlineGroupId = group.id,
            intent = PlaybackIntent.PLAY, repeatMode = RepeatMode.ONE, positionMs = 5000)
        val queued = watching.enqueueOnline(clip).enqueueOnline(playlist).enqueueOnline(lastClip)
        assertEquals(listOf(clip, playlist, lastClip), queued.onlineQueue)
        assertEquals(queued, queued.enqueueOnline(playlist))
        assertEquals(watching, queued.copy(onlineQueue = emptyList()))
        assertEquals(queued, QueueSnapshotCodec.decode(QueueSnapshotCodec.encode(queued)))
        assertEquals(listOf(playlist, lastClip), queued.applyProgramme(ProgrammeCommand.RemoveOnline(clip)).onlineQueue)

        val stopped = queued.copy(stopAfterCurrent = true).afterCompletion()
        assertTrue(stopped.finished)
        assertEquals(PlaybackIntent.STOP, stopped.intent)
        assertEquals(queued.onlineQueue, stopped.onlineQueue)
        assertEquals(queued.afterCompletion(), stopped.copy(stopAfterCurrent = false).play())

        val single = queued.afterCompletion()
        assertEquals(outside, single.currentItem)
        assertTrue(single.onlineSingleActive)
        val groupFirst = single.afterCompletion()
        assertEquals(second, groupFirst.currentItem)
        assertTrue(groupFirst.onlinePlaylistActive)
        val groupLast = groupFirst.afterCompletion()
        assertEquals(first, groupLast.currentItem)
        val finalVideo = groupLast.afterCompletion()
        assertEquals(last, finalVideo.currentItem)
        assertEquals(lastClip, finalVideo.activeOnlineEntry)
        assertTrue(finalVideo.onlineQueue.isEmpty())
        assertEquals(finalVideo, finalVideo.afterCompletion())
        assertTrue(finalVideo.copy(repeatMode = RepeatMode.OFF).afterCompletion().finished)
    }

    @Test fun finiteRepeatCountsOnlyAdditionalStartsAndSurvivesRestore() {
        val initial = stored.copy(intent = PlaybackIntent.PLAY)
            .applyProgramme(ProgrammeCommand.Repeat(RepeatMode.ONE, limit = 2))
        val repeatedOnce = initial.afterCompletion()
        assertEquals(first, repeatedOnce.currentItem)
        assertEquals(1, repeatedOnce.repeatsCompleted)
        val restored = QueueSnapshotCodec.decode(QueueSnapshotCodec.encode(repeatedOnce))
        val repeatedTwice = restored.afterCompletion()
        assertEquals(first, repeatedTwice.currentItem)
        assertEquals(2, repeatedTwice.repeatsCompleted)
        assertEquals(outside, repeatedTwice.afterCompletion().currentItem)

        val startGroup = stored.copy(currentIndex = 2, activeGroupId = group.id, intent = PlaybackIntent.PLAY)
            .applyProgramme(ProgrammeCommand.Repeat(RepeatMode.PLAYLIST, limit = 1))
        val atEnd = startGroup.afterCompletion()
        assertEquals(first, atEnd.currentItem)
        assertEquals(0, atEnd.repeatsCompleted)
        val loop = atEnd.afterCompletion()
        assertEquals(second, loop.currentItem)
        assertEquals(1, loop.repeatsCompleted)
        assertTrue(loop.afterCompletion().afterCompletion().finished)
    }

    @Test fun immediateOnlineVideoPreservesPlaylistAndTheRemainingOnlineQueue() {
        val later = QueueItem("later", "video000005")
        val current = stored.copy(items = stored.items + later, currentIndex = stored.items.indexOf(second),
            activeGroupId = group.id, onlineGroupId = group.id, intent = PlaybackIntent.PLAY,
            activeOnlineEntry = OnlineQueueEntry(groupId = group.id))
            .enqueueOnline(OnlineQueueEntry(videoId = later.videoId))
            .enqueueOnline(OnlineQueueEntry(videoId = outside.videoId))
        val scheduled = current.applyProgramme(ProgrammeCommand.PlayNext(outside.videoId, online = true))
        assertEquals(listOf(OnlineQueueEntry(videoId = later.videoId)), scheduled.onlineQueue)
        assertEquals(second, scheduled.currentItem)
        val inserted = QueueSnapshotCodec.decode(QueueSnapshotCodec.encode(scheduled)).afterCompletion()
        assertEquals(outside, inserted.currentItem)
        assertTrue(inserted.onlineSingleActive)
        val resumed = QueueSnapshotCodec.decode(QueueSnapshotCodec.encode(inserted)).afterCompletion()
        assertEquals(first, resumed.currentItem)
        assertTrue(resumed.onlinePlaylistActive)
        assertEquals(later, resumed.afterCompletion().currentItem)
        val stopped = scheduled.copy(stopAfterCurrent = true).afterCompletion()
        assertEquals(PlaybackIntent.STOP, stopped.intent)
        assertEquals(scheduled.playNext, stopped.playNext)
    }
}

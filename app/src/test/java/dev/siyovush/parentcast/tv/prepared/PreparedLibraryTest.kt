package dev.siyovush.parentcast.tv.prepared

import dev.siyovush.parentcast.tv.queue.OnlineQueueEntry
import dev.siyovush.parentcast.tv.queue.QueueItem
import dev.siyovush.parentcast.tv.queue.QueueState
import dev.siyovush.parentcast.tv.youtube.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

class PreparedLibraryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val first = "video000001"
    private val second = "video000002"
    private fun video(id: String) = ResolvedVideo(id, "<script>Title</script>", 20,
        StreamSpec("https://example.invalid/not-used", "video/mp4", emptyMap()), null, "synthetic")
    private fun store() = PreparedStore(temporary.newFolder())
    private fun downloader() = TrackDownloader { _, target, allowance, progress ->
        check(allowance >= 3) { "NO_SPACE" }; target.writeBytes(byteArrayOf(1, 2, 3)); progress(3, 3)
        LocalTrack(target.name, 3, sha256(target))
    }
    @Test fun vkNeverFallsBackToNetworkPlaybackAndReadyWorksWithPreparationDisabled() = runBlocking {
        val id="vk:-227392256_456239129";val storage=store()
        val source=object: YouTubeSource { override suspend fun resolve(videoId: String)=video(videoId) }
        val library=PreparedLibrary(storage,source,downloader(),this,{ _,_,_-> })
        val forbidden=object: YouTubeSource { override suspend fun resolve(videoId: String): ResolvedVideo=error("Must never stream VK") }
        val wrapper=PreparedYouTubeSource(library,forbidden)
        assertThrows(YouTubeSourceException::class.java) { runBlocking { wrapper.resolve(id) } }
        library.configure(true,listOf(id));library.runWorker();library.configure(false,listOf(id))
        assertTrue(wrapper.resolve(id).video.url.startsWith("file:"))
        assertEquals(listOf(id),storage.mediaIds().toList())
    }

    @Test fun completeResponseOnlyAndLimitsAndCancellation() {
        val f = File(temporary.root, "test.part")
        assertEquals(3, copyCompleteTrack(ByteArrayInputStream(byteArrayOf(1, 2, 3)), f, 3, 3, { FREE_RESERVE + 20 }))
        for ((data, total, limit) in listOf(Triple(byteArrayOf(1), 3L, 3L), Triple(byteArrayOf(1,2,3), 2L, 3L), Triple(byteArrayOf(1), -1L, 3L), Triple(byteArrayOf(1,2,3), 3L, 2L))) {
            f.delete()
            assertThrows(IllegalStateException::class.java) { copyCompleteTrack(ByteArrayInputStream(data), f, total, limit, { FREE_RESERVE + 20 }) }
            assertFalse(f.exists())
        }
        assertThrows(IllegalStateException::class.java) { copyCompleteTrack(ByteArrayInputStream(byteArrayOf(1)), f, 1, 3, { FREE_RESERVE }) }
        assertThrows(CancellationException::class.java) { copyCompleteTrack(ByteArrayInputStream(byteArrayOf(1)), f, 1, 3, { FREE_RESERVE + 20 }, { throw CancellationException() }) }
        assertFalse(f.exists())
    }
    @Test fun orderedWholeFilesAndDuplicateIdsReuseOneDownload() = runBlocking {
        val order = mutableListOf<String>(); val storage = store()
        val library = PreparedLibrary(storage, object : YouTubeSource { override suspend fun resolve(videoId: String) = video(videoId).also { order += videoId } }, downloader(), this, { _, _, _ -> })
        library.configure(true, listOf(first, second, first))
        library.runWorker()
        assertEquals(listOf(first, second), order)
        assertEquals(3, library.snapshot().plan.count { library.snapshot().entries[it]?.status == PreparationStatus.READY })
        val local = library.localOrWait(first)!!
        assertTrue(local.video.url.startsWith("file:")); assertEquals("<script>Title</script>", local.title)
        assertEquals(library.snapshot().plan, storage.read().plan)
        val recovered = PreparedLibrary(storage, object : YouTubeSource { override suspend fun resolve(videoId: String): ResolvedVideo = error("No network allowed") }, downloader(), this, { _, _, _ -> })
        assertTrue(recovered.localOrWait(first)!!.video.url.startsWith("file:"))
        storage.track(first).writeText("damaged")
        assertThrows(YouTubeSourceException::class.java) { runBlocking { recovered.localOrWait(first) } }
        assertEquals("FILE_DAMAGED", recovered.snapshot().entries[first]!!.error)
    }
    @Test fun partialResponseNeverReadyAndRetryDoesNotDuplicateQueue() = runBlocking {
        var attempts = 0; val storage = store()
        val library = PreparedLibrary(storage, object : YouTubeSource { override suspend fun resolve(videoId: String) = video(videoId) },
            TrackDownloader { spec, target, allowance, progress ->
                if (++attempts == 1) { File(target.path + ".part").writeText("incomplete"); error("DOWNLOAD_FAILED") }
                downloader().download(spec, target, allowance, progress)
            }, this, { _, _, _ -> })
        library.configure(true, listOf(first)); library.runWorker()
        assertEquals(PreparationStatus.ERROR, library.snapshot().entries[first]!!.status)
        assertFalse(File(storage.track(first).path + ".part").exists())
        library.retry(); library.runWorker()
        assertEquals(PreparationStatus.READY, library.snapshot().entries[first]!!.status)
        assertEquals(listOf(first), library.snapshot().plan)
    }
    @Test fun noSpaceStopsPreparationAndDoesNotEvictFutureOrCurrentFiles() = runBlocking {
        val storage = store()
        val library = PreparedLibrary(storage, object : YouTubeSource { override suspend fun resolve(videoId: String) = video(videoId) }, downloader(), this, { _, _, _ -> }, limit = 3)
        library.configure(true, listOf(first, second)); library.runWorker()
        assertTrue(library.snapshot().paused)
        assertTrue(storage.verify(library.snapshot().entries[first]!!))
        assertEquals("NO_SPACE", library.snapshot().entries[second]!!.error)
        assertFalse(library.hasPending())
    }
    @Test fun preparingSelectedPlaylistRetriesNoSpaceAfterExplicitDeletionAndKeepsItsOrder() = runBlocking {
        val storage=store();val order=mutableListOf<String>()
        val library=PreparedLibrary(storage,object:YouTubeSource {override suspend fun resolve(videoId:String)=video(videoId).also {order+=videoId}},downloader(),this,{_,_,_->},limit=3)
        library.configure(true,listOf(first,second),"playlist");library.runWorker()
        assertEquals("NO_SPACE",library.snapshot().entries.getValue(second).error)
        // Free space only on an explicit parent command, then restart with the failed episode first.
        library.deleteMedia(first);yield()
        library.configure(true,listOf(second,first),"playlist")
        assertEquals(PreparationStatus.WAITING,library.snapshot().entries.getValue(second).status)
        assertEquals("",library.snapshot().entries.getValue(second).error)
        library.runWorker()
        assertEquals(listOf(first,second,second,first),order)
        assertTrue(storage.verify(library.snapshot().entries.getValue(second)))
        assertEquals("NO_SPACE",library.snapshot().entries.getValue(first).error)
        assertEquals(listOf(second,first),library.snapshot().plan)
        assertTrue(library.snapshot().paused)
    }
    @Test fun prepareRetriesOnlySelectedFailuresAndPreservesReadyFilesAndRetainedPartial() = runBlocking {
        val storage=store();val third="video000003";val fourth="video000004"
        val ready=downloader().download(video(first).video,storage.track(first),3){_,_->}
        File(storage.track(second).path+".part").writeText("partial")
        storage.write(PreparationState(enabled=true,paused=true,entries=mapOf(
            first to PreparedEntry(first,PreparationStatus.READY,tracks=listOf(ready)),
            second to PreparedEntry(second,PreparationStatus.ERROR,error="NO_SPACE",bytes=7),
            third to PreparedEntry(third,PreparationStatus.RETRY_WAIT,error="NETWORK_RETRY",attempts=3,retryAtMs=99999),
            fourth to PreparedEntry(fourth,PreparationStatus.ERROR,error="UNAVAILABLE"))))
        val library=PreparedLibrary(storage,object:YouTubeSource {override suspend fun resolve(videoId:String):ResolvedVideo=error("No implicit worker")},downloader(),this,{_,_,_->})
        library.configure(true,listOf(first,second,third),"playlist")
        assertFalse(library.snapshot().paused)
        assertTrue(storage.verify(library.snapshot().entries.getValue(first)))
        assertEquals("partial",File(storage.track(second).path+".part").readText())
        for(id in listOf(second,third)) {
            val e=library.snapshot().entries.getValue(id)
            assertEquals(PreparationStatus.WAITING,e.status);assertEquals("",e.error)
            assertEquals(0,e.attempts);assertEquals(0L,e.retryAtMs)
        }
        assertEquals("UNAVAILABLE",library.snapshot().entries.getValue(fourth).error)
        assertEquals(listOf(first,second,third),storage.read().plan)
    }
    @Test fun pausePreservesPartialAndWaiterCannotPublishLateReady() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val storage = store()
        val library = PreparedLibrary(storage, object : YouTubeSource { override suspend fun resolve(videoId: String) = video(videoId) },
            TrackDownloader { _, target, _, _ -> File(target.path + ".part").writeText("partial"); entered.complete(Unit); awaitCancellation() }, this, { _, _, _ -> })
        library.configure(true, listOf(first))
        val job = launch { library.runWorker() }; entered.await()
        val streaming = object : YouTubeSource { override suspend fun resolve(videoId: String): ResolvedVideo = error("Never fall back to streaming") }
        val waiting = launch { PreparedYouTubeSource(library, streaming).resolve(first) }
        yield(); assertTrue(waiting.isActive)
        waiting.cancelAndJoin() // The same cancellable boundary used by coordinator STOP/NEXT.
        library.pause(); job.join()
        assertEquals(PreparationStatus.WAITING, library.snapshot().entries[first]!!.status)
        assertFalse(storage.track(first).exists())
        assertTrue(File(storage.track(first).path + ".part").exists())
        assertEquals(7,library.snapshot().entries[first]!!.bytes)
    }
    @Test fun cancelledSocketIOExceptionRemainsWaitingRatherThanDownloadError() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val storage = store()
        val library = PreparedLibrary(storage, object : YouTubeSource { override suspend fun resolve(videoId: String) = video(videoId) },
            TrackDownloader { _, _, _, _ ->
                entered.complete(Unit)
                try { awaitCancellation() } catch (_: CancellationException) { throw java.io.IOException("Socket closed") }
            }, this, { _, _, _ -> })
        library.configure(true, listOf(first))
        val job = launch { library.runWorker() }; entered.await(); library.pause(); job.join()
        assertEquals(PreparationStatus.WAITING, library.snapshot().entries[first]!!.status)
        assertEquals("", library.snapshot().entries[first]!!.error)
    }

    @Test fun playingPlaylistKeepsItsNextVideosAheadOfAnotherPreparationTarget() = runBlocking {
        val storage=store();val source=object:YouTubeSource {override suspend fun resolve(videoId:String)=video(videoId)}
        val library=PreparedLibrary(storage,source,downloader(),this,{_,_,_->})
        val group=dev.siyovush.parentcast.tv.queue.QueueGroup.fixed("playing","Смотрим",listOf(first,second),dev.siyovush.parentcast.tv.queue.QueueGroupSource.YOUTUBE_PLAYLIST)
        val other=dev.siyovush.parentcast.tv.queue.QueueGroup.fixed("other","Потом",listOf("video000003"),dev.siyovush.parentcast.tv.queue.QueueGroupSource.YOUTUBE_PLAYLIST)
        val q=dev.siyovush.parentcast.tv.queue.QueueState(items=listOf(first,second,"video000003").map {dev.siyovush.parentcast.tv.queue.QueueItem(it,it)},currentIndex=0,
            intent=dev.siyovush.parentcast.tv.queue.PlaybackIntent.PLAY,groups=listOf(group,other),activeGroupId=group.id)
        library.configure(true,other.videoIds,other.id);library.syncQueue(q)
        assertEquals(listOf(first,second,"video000003"),library.snapshot().plan)
        library.syncQueue(q.copy(intent=dev.siyovush.parentcast.tv.queue.PlaybackIntent.PAUSE))
        assertEquals(other.videoIds,library.snapshot().plan)
        library.syncQueue(q.copy(onlineGroupId=group.id))
        assertEquals(other.videoIds,library.snapshot().plan)
    }

    @Test fun choosingEarlierUnpreparedVideoPreemptsLaterTransferWithoutDeletingItsPartial() = runBlocking {
        val entered=CompletableDeferred<Unit>();val storage=store();val order=mutableListOf<String>();var block=true
        val library=PreparedLibrary(storage,object:YouTubeSource {override suspend fun resolve(videoId:String)=video(videoId).also {order+=videoId}},
            TrackDownloader { spec,target,allowance,progress ->
                if(block) {File(target.path+".part").writeText("partial");entered.complete(Unit);awaitCancellation()}
                downloader().download(spec,target,allowance,progress)
            },this,{_,_,_->})
        library.configure(true,listOf(second));val old=launch {library.runWorker()};entered.await()
        library.schedule(listOf(first,second));old.join();assertTrue(File(storage.track(second).path+".part").exists())
        block=false;library.runWorker();assertEquals(listOf(second,first,second),order)
        assertTrue(library.snapshot().entries.values.all {it.status==PreparationStatus.READY})
    }

    @Test fun schedulingAnOnlineVideoDoesNotEnrollItInTheImplicitDownloadPlan() = runBlocking {
        val source = object : YouTubeSource { override suspend fun resolve(videoId: String) = video(videoId) }
        val library = PreparedLibrary(store(), source, downloader(), this, { _, _, _ -> })
        library.configure(true, listOf(first))
        val queue = QueueState(items = listOf(QueueItem(first, first), QueueItem(second, second)), currentIndex = 0)
            .enqueueOnline(OnlineQueueEntry(videoId = second))
        library.syncQueue(queue)
        assertEquals(listOf(first), library.snapshot().plan)
        library.configure(true, listOf(first, second), explicitSelection = true)
        library.syncQueue(queue)
        assertEquals(listOf(first, second), library.snapshot().plan)
    }

    @Test fun removingActiveVideoCancelsItBeforePreparingNext() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val storage = store()
        val library = PreparedLibrary(storage, object : YouTubeSource { override suspend fun resolve(videoId: String) = video(videoId) },
            TrackDownloader { spec, target, allowance, progress ->
                if (target.name.startsWith(first)) { entered.complete(Unit); awaitCancellation() }
                downloader().download(spec, target, allowance, progress)
            }, this, { _, _, _ -> })
        library.configure(true, listOf(first, second))
        val old = launch { library.runWorker() }; entered.await()
        library.schedule(listOf(second)); old.join(); library.runWorker()
        assertEquals(PreparationStatus.WAITING, library.snapshot().entries[first]!!.status)
        assertEquals(PreparationStatus.READY, library.snapshot().entries[second]!!.status)
        assertFalse(storage.track(first).exists())
    }

    @Test fun readyAfterStopDoesNotPrepareOrStartPlayback() = runBlocking {
        val storage = store()
        val library = PreparedLibrary(storage, object : YouTubeSource { override suspend fun resolve(videoId: String) = video(videoId) }, downloader(), this, { _, _, _ -> })
        library.configure(true, listOf(first))
        val networkForbidden = object : YouTubeSource { override suspend fun resolve(videoId: String): ResolvedVideo = error("Streaming must never be called") }
        var preparations = 0
        val player = object : dev.siyovush.parentcast.tv.playback.PlaybackPlayer {
            override fun setListener(listener: dev.siyovush.parentcast.tv.playback.PlaybackPlayer.Listener) = Unit
            override fun prepare(generation: Long, video: ResolvedVideo, positionMs: Long, playWhenReady: Boolean) { preparations++ }
            override fun play() = Unit
            override fun pause() = Unit
            override fun stop() = Unit
            override fun currentPositionMs() = 0L
            override fun release() = Unit
        }
        val queue = dev.siyovush.parentcast.tv.queue.AtomicQueueStore(File(temporary.newFolder(), "queue.json"))
        val coordinator = dev.siyovush.parentcast.tv.playback.PlaybackCoordinator(PreparedYouTubeSource(library, networkForbidden), queue, player, this, Dispatchers.Unconfined)
        coordinator.start(); coordinator.add(first); coordinator.play(); yield()
        assertEquals(0, preparations)
        coordinator.stop(); library.runWorker(); yield()
        assertEquals(0, preparations)
        assertEquals(dev.siyovush.parentcast.tv.playback.PlaybackStatus.STOPPED, coordinator.currentSnapshot().status)
        coordinator.play(); yield()
        assertEquals(1, preparations)
        assertTrue(coordinator.currentSnapshot().localPlayback)
        coordinator.stop()
        assertFalse(coordinator.currentSnapshot().localPlayback)
        coordinator.close()
    }

    @Test fun killedPartialRestartsAndCleanupPreservesPlan() = runBlocking {
        val storage = store()
        storage.track(first).writeText("uncommitted")
        storage.write(PreparationState(true, plan = listOf(first), entries = mapOf(first to PreparedEntry(first, PreparationStatus.DOWNLOADING))))
        val library = PreparedLibrary(storage, object : YouTubeSource { override suspend fun resolve(videoId: String) = video(videoId) }, downloader(), this, { _, _, _ -> })
        assertEquals(PreparationStatus.WAITING, library.snapshot().entries[first]!!.status)
        library.runWorker(); assertEquals(3, storage.track(first).length())
        library.syncQueue(dev.siyovush.parentcast.tv.queue.QueueState(items=listOf(dev.siyovush.parentcast.tv.queue.QueueItem(second,second)),currentIndex=0)); yield(); library.runWorker()
        assertTrue(storage.track(first).exists()); assertTrue(storage.track(second).isFile)
        assertEquals(1, library.cleanup())
        assertFalse(storage.track(first).exists()); assertTrue(storage.track(second).isFile)
    }

    @Test fun fullBudgetNeverAutomaticallyDeletesOtherPlaylistsOrUnqueuedReadyFiles() = runBlocking {
        for(capacity in 6L..7L) {
            val storage=store();val third="video000003"
            val library=PreparedLibrary(storage,object:YouTubeSource {override suspend fun resolve(videoId:String)=video(videoId)},downloader(),this,{_,_,_->},limit=capacity)
            library.configure(true,listOf(first,second));library.runWorker()
            assertEquals(6,storage.usedBytes())
            // Both the other playlist and a file retained after removing a queue item must survive.
            library.configure(true,listOf(third));library.runWorker()
            assertTrue(library.snapshot().paused)
            assertEquals("NO_SPACE",library.snapshot().entries.getValue(third).error)
            assertTrue(storage.verify(library.snapshot().entries.getValue(first)))
            assertTrue(storage.verify(library.snapshot().entries.getValue(second)))
            assertEquals(6,storage.usedBytes())
        }
    }

    @Test fun explicitCleanupProtectsTheWholeQueueRatherThanOnlyTheSelectedDownloadPlan() = runBlocking {
        val storage=store();val third="video000003"
        val library=PreparedLibrary(storage,object:YouTubeSource {override suspend fun resolve(videoId:String)=video(videoId)},downloader(),this,{_,_,_->})
        library.configure(true,listOf(first,second,third));library.runWorker()
        val group=dev.siyovush.parentcast.tv.queue.QueueGroup.fixed("one","Первый",listOf(first),dev.siyovush.parentcast.tv.queue.QueueGroupSource.VK_PLAYLIST)
        val other=dev.siyovush.parentcast.tv.queue.QueueGroup.fixed("two","Второй",listOf(second),dev.siyovush.parentcast.tv.queue.QueueGroupSource.COLLECTION)
        val q=dev.siyovush.parentcast.tv.queue.QueueState(items=listOf(first,second).map {dev.siyovush.parentcast.tv.queue.QueueItem(it,it)},currentIndex=0,groups=listOf(group,other))
        library.configure(true,group.videoIds,group.id);library.syncQueue(q)
        assertEquals(listOf(first),library.snapshot().plan)
        assertEquals(1,library.cleanup())
        assertTrue(storage.verify(library.snapshot().entries.getValue(first)))
        assertTrue(storage.verify(library.snapshot().entries.getValue(second)))
        assertFalse(storage.track(third).exists())
        assertEquals(0,library.cleanup())
    }

    @Test fun cleanupWithoutCurrentQueueSnapshotCannotDeleteFiles() = runBlocking {
        val storage=store()
        val library=PreparedLibrary(storage,object:YouTubeSource {override suspend fun resolve(videoId:String)=video(videoId)},downloader(),this,{_,_,_->})
        library.configure(true,listOf(first));library.runWorker();library.schedule(emptyList())
        try {library.cleanup();fail("Unknown queue must not authorize deletion")} catch(e:IllegalStateException) {assertEquals("BUSY",e.message)}
        assertTrue(storage.verify(library.snapshot().entries.getValue(first)))
    }
    @Test fun onlinePriorityCancelsPreparationWithoutChangingParentSettingsAndCanResume()=runBlocking {
        val storage=store();val entered=CompletableDeferred<Unit>();var downloads=0;var wakes=0
        val library=PreparedLibrary(storage,object:YouTubeSource {override suspend fun resolve(videoId:String)=video(videoId)},
            TrackDownloader {spec,target,allowance,progress->
                if(++downloads==1){entered.complete(Unit);awaitCancellation()}
                else downloader().download(spec,target,allowance,progress)
            },this,{_,_,_->},wakeService={wakes++})
        library.configure(true,listOf(first));val worker=launch(Dispatchers.IO){library.runWorker()}
        withTimeout(3000){entered.await()};library.setOnlinePriority(true);worker.join()
        assertTrue(library.onlinePriority);assertFalse(library.hasPending());assertFalse(storage.read().paused)
        assertTrue(library.snapshot().enabled);assertEquals(PreparationStatus.WAITING,library.snapshot().entries[first]!!.status)
        library.runWorker();assertEquals(1,downloads)
        val before=wakes;library.setOnlinePriority(false);assertTrue(wakes>before);assertTrue(library.hasPending())
        library.runWorker();assertEquals(PreparationStatus.READY,library.snapshot().entries[first]!!.status)
        library.pause();library.setOnlinePriority(true);val paused=storage.read();library.setOnlinePriority(false)
        assertTrue(library.snapshot().paused);assertEquals(paused,storage.read())
    }

}

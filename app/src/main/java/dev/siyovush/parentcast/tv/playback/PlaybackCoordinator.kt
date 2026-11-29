package dev.siyovush.parentcast.tv.playback

import dev.siyovush.parentcast.tv.iptv.LiveStreamSpec
import dev.siyovush.parentcast.tv.queue.*
import dev.siyovush.parentcast.tv.queue.QueueGroup
import dev.siyovush.parentcast.tv.queue.cleanVideoTitle
import dev.siyovush.parentcast.tv.queue.BatchAddResult
import dev.siyovush.parentcast.tv.queue.BatchReceipt
import dev.siyovush.parentcast.tv.queue.PlaybackIntent
import dev.siyovush.parentcast.tv.queue.QueueItem
import dev.siyovush.parentcast.tv.queue.QueueAddition
import dev.siyovush.parentcast.tv.queue.QueueState
import dev.siyovush.parentcast.tv.queue.QueueStore
import dev.siyovush.parentcast.tv.youtube.ResolvedVideo
import dev.siyovush.parentcast.tv.youtube.YouTubeSource
import dev.siyovush.parentcast.tv.youtube.YouTubeSourceException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class PlaybackCoordinator(
    private val source: YouTubeSource,
    private val store: QueueStore,
    private val player: PlaybackPlayer,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val authorizationGate: () -> Boolean = { true },
    private val autoResumeOnStartup: Boolean = true,
    private val localSource: YouTubeSource? = null,
    private val onlinePlayback: (String) -> Boolean = { false },
    private val liveApproval: (LiveStreamSpec) -> Boolean = { false },
    private val onlinePlaylistSource: YouTubeSource? = null,
) : PlaybackPlayer.Listener {
    private var state = QueueState.Empty
    private var committedState = QueueState.Empty
    private var status = PlaybackStatus.IDLE
    private var currentTitle = ""
    private var diagnostics = ""
    private var localPlayback = false
    private var error: PlaybackFailure? = null
    private var storageWarning = false
    private var startupStorageBlocked = false
    private var generation = 0L
    private var extractionJob: Job? = null
    private var preparedItemId: String? = null
    private var refreshAttempted = false
    private var onlineRetry: Job? = null
    private var retryItem: String? = null
    private var retryAnchor = 0L
    private var retryAttempts = 0
    private var containerRetries = 0
    private var listener: ((CoordinatorSnapshot) -> Unit)? = null
    private var started = false
    private var closed = false
    private var updatedAtMs = System.currentTimeMillis()
    private var liveSpec: LiveStreamSpec? = null
    private var liveIntent = PlaybackIntent.STOP
    private var livePrepared = false
    private var liveGeneration = 0L
    private var liveRevocationAtStart = 0L
    private var liveRevocationGeneration: (LiveStreamSpec) -> Long = { 0L }
    private var liveBackups: (String) -> List<LiveStreamSpec> = { emptyList() }
    private val liveAttempted = mutableSetOf<LiveStreamSpec>()
    private val liveTransitionRevocations = mutableMapOf<LiveStreamSpec, Long>()
    private var liveRetry: Job? = null
    private var liveRetryAttempts = 0
    private var liveReturn: LiveReturnContext? = null

    internal fun setLiveRevocationSource(source: (LiveStreamSpec) -> Long) {
        liveRevocationGeneration = source
    }

    internal fun setLiveBackupSource(source: (String) -> List<LiveStreamSpec>) {
        liveBackups = source
    }

    private fun hasNewLiveRevocation(spec: LiveStreamSpec): Boolean =
        liveRevocationGeneration(spec) > liveRevocationAtStart

    private fun stopForRevokedTransition(): Boolean {
        val revoked = liveTransitionRevocations.any { (spec, generation) ->
            !liveApproval(spec) || liveRevocationGeneration(spec) > generation
        }
        if (revoked) stop()
        return revoked
    }

    init {
        state = try {
            store.read()
        } catch (error: Exception) {
            storageWarning = true
            QueueState.Empty
        }
        committedState = state
    }

    fun setListener(listener: (CoordinatorSnapshot) -> Unit) {
        this.listener = listener
        emit()
    }

    fun start() {
        if (started || closed) return
        started = true
        player.setListener(this)
        var startupState = StartupPlaybackPolicy.restore(state, autoResumeOnStartup)
        if (startupState != state) {
            try {
                // Commit the safe intent before any extraction can be scheduled.
                startupState = commitState(startupState)
            } catch (_: Exception) {
                state = startupState
                storageWarning = true
                startupStorageBlocked = true
                status = PlaybackStatus.PAUSED
                emit()
                return
            }
            state = startupState
        }
        if (state.finished) {
            status = PlaybackStatus.ENDED
        } else if (state.currentItem != null) {
            status = PlaybackStatus.STOPPED
        }
        emit()
        if (state.currentItem != null && state.intent != PlaybackIntent.STOP && !state.finished) {
            prepareCurrent()
        }
    }

    fun add(videoId: String) {
        if (closed) return
        var updated = state.add(QueueItem(UUID.randomUUID().toString(), videoId))
        if (updated == state) return
        state = updated
        if (status == PlaybackStatus.IDLE) status = PlaybackStatus.STOPPED
        error = null
        persist()
        emit()
    }

    fun batchReplay(commandKey: String, fingerprint: String): BatchAddResult? {
        val receipt = state.batchReceipts.find { it.key == commandKey && System.currentTimeMillis() - it.createdAtMs <= 86_400_000L }
            ?: return null
        return if (receipt.fingerprint == fingerprint) BatchAddResult.REPLAY else BatchAddResult.KEY_REUSED
    }

    fun additionSummary(commandKey: String): QueueAddition? = state.batchReceipts.find { it.key == commandKey }?.addition

    /** One queue transaction; no player calls and no change of playback intent. */
    fun addBatch(videoIds: List<String>, expectedVersion: Long, commandKey: String, requestFingerprint: String? = null, local: Boolean = false, group: QueueGroup? = null, titles: Map<String,String> = emptyMap(), queueOnline: OnlineQueueEntry? = null, playNextOnline: Boolean = false): BatchAddResult {
        require(videoIds.size in 1..500 && videoIds.all { if(local) Regex("local_[0-9a-f]{32}").matches(it) else dev.siyovush.parentcast.tv.media.OnlineMediaIds.isOnline(it) })
        require(group == null || group.videoIds.containsAll(videoIds.distinct()))
        require(titles.keys.all { it in videoIds } && titles.values.all { it == cleanVideoTitle(it) })
        require(commandKey.length in 8..300)
        require(!playNextOnline || (!local && queueOnline == null && videoIds.size == 1))
        if (closed) return BatchAddResult.STORAGE_ERROR
        val fingerprint = requestFingerprint ?: java.security.MessageDigest.getInstance("SHA-256")
            .digest((expectedVersion.toString() + "|" + videoIds.joinToString(",") + (if (local) "|local" else "") + "|" + group.toString() + "|" + titles.toSortedMap().toString() + (queueOnline?.let {"|$it"} ?: "") + if (playNextOnline) "|playNextOnline" else "").toByteArray())
            .joinToString("") { "%02x".format(it) }
        val now = System.currentTimeMillis()
        val receipts = state.batchReceipts.filter { now - it.createdAtMs <= 86_400_000L }
        receipts.find { it.key == commandKey }?.let {
            return if (it.fingerprint == fingerprint) BatchAddResult.REPLAY else BatchAddResult.KEY_REUSED
        }
        if (state.version != expectedVersion) return BatchAddResult.CONFLICT
        if (playNextOnline && (state.currentItem == null || state.finished)) throw ProgrammeConflict("NO_CURRENT_VIDEO_FOR_NEXT")
        if (playNextOnline && state.currentItem?.videoId == videoIds.single()) throw ProgrammeConflict("CURRENT_VIDEO_IN_USE")
        require(group == null || group.videoIds.all { id -> id in videoIds || state.items.any { it.videoId == id } })
        if (receipts.size >= 1000) return BatchAddResult.RECEIPT_LIMIT
        val seen = state.items.mapTo(mutableSetOf()) { it.videoId }
        val items = videoIds.filter { seen.add(it) }.map { QueueItem(UUID.randomUUID().toString(), it, local, titles[it].orEmpty()) }
        val allItems = (state.items + items).map { item -> titles[item.videoId]?.let { item.copy(title = it) } ?: item }
        val previousGroup=group?.let { incoming -> state.groups.find { it.id==incoming.id } }
        val incomingGroup=group?.let { incoming -> previousGroup?.let { old -> incoming.copy(favorite=old.favorite,coverImageId=old.coverImageId,coverVideoId=old.coverVideoId?.takeIf { it in incoming.videoIds }) } ?: incoming }
        if (queueOnline != null && previousGroup != null && previousGroup.id == state.activeGroupId && previousGroup != incomingGroup) {
            throw ProgrammeConflict("CURRENT_VIDEO_IN_USE")
        }
        val groups = if (incomingGroup == null) state.groups else if(previousGroup!=null) state.groups.map { if(it.id == incomingGroup.id) incomingGroup else it } else state.groups + incomingGroup
        if (groups.size > 100) return BatchAddResult.RECEIPT_LIMIT
        val addition = QueueAddition(items.size, videoIds.size - items.size, group?.id)
        val changed = allItems != state.items || groups != state.groups
        var updated = state.copy(
            items = allItems,
            groups = groups,
            currentIndex = if (state.items.isEmpty() && items.isNotEmpty()) 0 else state.currentIndex,
            version = state.version + if (changed) 1 else 0,
            batchReceipts = receipts + BatchReceipt(commandKey, fingerprint, now, addition),
        )
        if (queueOnline != null) {
            val queued = updated.enqueueOnline(queueOnline)
            updated = queued.copy(version = queued.version + if (!changed && queued.onlineQueue != updated.onlineQueue) 1 else 0)
        }
        if (playNextOnline) {
            val scheduled = updated.applyProgramme(ProgrammeCommand.PlayNext(videoIds.single(), online = true))
            updated = scheduled.copy(version = scheduled.version + if (!changed && scheduled != updated) 1 else 0)
        }
        try {
            updated = commitState(updated)
        } catch (_: Exception) {
            storageWarning = true
            emit()
            return BatchAddResult.STORAGE_ERROR
        }
        state = updated
        if (status == PlaybackStatus.IDLE) status = PlaybackStatus.STOPPED
        emit()
        return BatchAddResult.APPLIED
    }

    /** Authenticated programme commands share the queue's atomic receipt and version transaction. */
    fun programmeCommand(command: ProgrammeCommand, expectedVersion: Long, key: String, fingerprint: String): BatchAddResult {
        if(closed)return BatchAddResult.STORAGE_ERROR
        batchReplay(key,fingerprint)?.let { return it }
        if(state.version!=expectedVersion)return BatchAddResult.CONFLICT
        val now=System.currentTimeMillis()
        val receipts=state.batchReceipts.filter { now-it.createdAtMs<=86_400_000L }
        if(receipts.size>=1000)return BatchAddResult.RECEIPT_LIMIT
        val previousCurrent=state.currentItem?.queueItemId
        val updated=state.applyProgramme(command).copy(version=state.version+1,batchReceipts=receipts+BatchReceipt(key,fingerprint,now))
        try { state=commitState(updated, programmeLabel(command), command !is ProgrammeCommand.Undo) }
        catch(_:Exception){storageWarning=true;emit();return BatchAddResult.STORAGE_ERROR}
        if(previousCurrent!=state.currentItem?.queueItemId) {
            if(liveSpec!=null)discardLive() else invalidateRequest()
            currentTitle="";diagnostics="";error=null;status=PlaybackStatus.STOPPED
        }
        emit();return BatchAddResult.APPLIED
    }
    private fun programmeLabel(command: ProgrammeCommand): String = when(command) {
        is ProgrammeCommand.ReorderLoose -> "Порядок отдельных видео"
        is ProgrammeCommand.CreateGroup -> "Создание плейлиста"
        is ProgrammeCommand.UpdateGroup -> "Настройки плейлиста"
        is ProgrammeCommand.Membership -> "Состав плейлиста"
        is ProgrammeCommand.RemoveVideos -> "Удаление из программы"
        is ProgrammeCommand.Favorite -> "Избранное"
        else -> "Изменение программы"
    }
    private fun commitState(next: QueueState, label: String = "Изменение программы", undoable: Boolean = true): QueueState {
        val before=committedState.structure()
        val after=next.structure()
        val retained = next.upcomingOnline()
        val normalized = if (retained == next.onlineQueue) next else next.copy(onlineQueue = retained)
        val updated=if(undoable && before!=after)normalized.copy(undo=ProgrammeUndo("u_"+UUID.randomUUID().toString().replace("-",""),label,before,after.fingerprint())) else normalized
        store.write(updated)
        committedState=updated
        return updated
    }

    private fun currentNeedsYouTubeSession(): Boolean = state.currentItem?.let {
        !it.local && !dev.siyovush.parentcast.tv.media.OnlineMediaIds.isVk(it.videoId)
    } ?: true

    fun play() {
        if (closed) return
        if (liveSpec != null) {
            resumeLive()
            return
        }
        if (state.items.isEmpty()) return
        onlineRetry?.cancel();onlineRetry=null;retryItem=null
        state = state.play()
        error = null
        refreshAttempted = false
        persist()
        if (!authorizationGate() && currentNeedsYouTubeSession()) {
            status = PlaybackStatus.WAITING_FOR_SESSION
            emit()
            return
        }
        val current = state.currentItem ?: return
        if (preparedItemId == current.queueItemId) {
            status = PlaybackStatus.BUFFERING
            player.play()
            emit()
        } else {
            prepareCurrent()
        }
    }

    fun playLive(spec: LiveStreamSpec): Boolean {
        val playRevocation = liveRevocationGeneration(spec)
        if (closed || player !is LivePlaybackPlayer || !liveApproval(spec)) return false
        if (liveSpec == spec && hasNewLiveRevocation(spec)) stop()
        if (liveSpec == spec) {
            liveRetry?.cancel();liveRetry=null
            liveAttempted.clear()
            liveAttempted += spec
            liveTransitionRevocations.clear()
            liveRevocationAtStart = playRevocation
            livePrepared = false
            liveIntent = PlaybackIntent.PLAY
            liveRetryAttempts = 0
            currentTitle = spec.channelKey
            diagnostics = ""
            error = null
            prepareLive()
            return true
        }
        if (liveSpec == null) {
            val returnState = captureProgress(state)
            val stopped = commitState(returnState.stop().copy(version = returnState.version + 1))
            liveReturn = LiveReturnContext(
                queueItemId = returnState.currentItem?.queueItemId,
                positionMs = returnState.positionMs,
                intent = returnState.intent,
                finished = returnState.finished,
                activeGroupId = returnState.activeGroupId,
                currentTitle = currentTitle,
                diagnostics = diagnostics,
            )
            state = stopped
        }
        liveSpec = spec
        liveAttempted.clear()
        liveAttempted += spec
        liveTransitionRevocations.clear()
        liveRevocationAtStart = playRevocation
        liveIntent = PlaybackIntent.PLAY
        liveRetryAttempts = 0
        currentTitle = spec.channelKey
        diagnostics = ""
        error = null
        prepareLive()
        return true
    }

    fun stopLive() {
        exitLive(resumeProgramme = true)
    }

    private fun exitLive(resumeProgramme: Boolean) {
        if (closed || liveSpec == null) return
        val context = discardLive()
        state = restoreLiveContext(context, resumeProgramme)
        val restoredContext = context != null && state.currentItem?.queueItemId == context.queueItemId
        currentTitle = if (resumeProgramme && restoredContext) context.currentTitle else ""
        diagnostics = if (resumeProgramme && restoredContext) context.diagnostics else ""
        localPlayback = false
        error = null
        val persisted = try {
            persist()
            true
        } catch (_: Exception) {
            storageWarning = true
            state = state.stop()
            false
        }
        status = when {
            !resumeProgramme || !persisted -> PlaybackStatus.STOPPED
            state.finished -> PlaybackStatus.ENDED
            state.currentItem == null -> PlaybackStatus.IDLE
            else -> PlaybackStatus.STOPPED
        }
        emit()
        if (resumeProgramme && persisted && state.currentItem != null &&
            state.intent != PlaybackIntent.STOP && !state.finished
        ) {
            prepareCurrent()
        }
    }

    private fun discardLive(): LiveReturnContext? {
        val context = liveReturn
        liveRetry?.cancel();liveRetry=null
        livePrepared = false
        liveSpec = null
        liveIntent = PlaybackIntent.STOP
        liveRetryAttempts = 0
        liveAttempted.clear()
        liveTransitionRevocations.clear()
        liveReturn = null
        invalidateRequest()
        return context
    }

    private fun restoreLiveContext(context: LiveReturnContext?, resume: Boolean): QueueState {
        val index = state.items.indexOfFirst { it.queueItemId == context?.queueItemId }
        if (context == null || index < 0) return state.copy(intent = PlaybackIntent.STOP)
        val item = state.items[index]
        val groupId = context.activeGroupId?.takeIf { id ->
            state.groups.any { it.id == id && item.videoId in it.videoIds }
        }
        if (context.activeGroupId != null && groupId == null) {
            return state.copy(
                currentIndex = index,
                positionMs = context.positionMs,
                intent = PlaybackIntent.STOP,
                finished = context.finished,
                activeGroupId = null,
            )
        }
        return state.copy(
            currentIndex = index,
            positionMs = context.positionMs,
            intent = if (resume) context.intent else PlaybackIntent.STOP,
            finished = context.finished,
            activeGroupId = groupId,
        )
    }

    fun onLiveRevoked(spec: LiveStreamSpec, generation: Long) {
        val current = liveSpec ?: return
        val originGeneration = liveTransitionRevocations[spec]
        if (originGeneration != null && generation > originGeneration) {
            stop()
            return
        }
        if (current == spec && generation > liveRevocationAtStart) stop()
    }

    fun onLiveApprovalChanged() {
        val current = liveSpec ?: return
        if (stopForRevokedTransition()) return
        if (!liveApproval(current) || hasNewLiveRevocation(current)) stop()
    }

    private fun resumeLive() {
        val spec = liveSpec ?: return
        if (stopForRevokedTransition()) return
        if (!liveApproval(spec) || hasNewLiveRevocation(spec)) {
            stop()
            return
        }
        liveRetry?.cancel();liveRetry=null
        liveIntent = PlaybackIntent.PLAY
        liveRetryAttempts = 0
        error = null
        if (livePrepared) {
            status = PlaybackStatus.BUFFERING
            player.play()
            emit()
        } else {
            prepareLive()
        }
    }

    private fun pauseLive() {
        liveRetry?.cancel();liveRetry=null
        liveIntent = PlaybackIntent.PAUSE
        if (livePrepared) player.pause()
        status = PlaybackStatus.PAUSED
        error = null
        emit()
    }

    private fun prepareLive() {
        val spec = liveSpec ?: return
        if (stopForRevokedTransition()) return
        if (!liveApproval(spec) || hasNewLiveRevocation(spec)) {
            stop()
            return
        }
        val livePlayer = player as? LivePlaybackPlayer
        if (livePlayer == null) {
            status = PlaybackStatus.ERROR
            error = PlaybackFailure(PlaybackErrorKind.UNSUPPORTED)
            emit()
            return
        }
        liveRetry?.cancel();liveRetry=null
        livePrepared = false
        invalidateRequest()
        liveGeneration = generation
        try {
            livePrepared = true
            livePlayer.prepareLive(liveGeneration, spec, liveIntent == PlaybackIntent.PLAY)
            status = if (liveIntent == PlaybackIntent.PLAY) PlaybackStatus.BUFFERING else PlaybackStatus.PAUSED
            error = null
        } catch (_: Exception) {
            livePrepared = false
            status = PlaybackStatus.ERROR
            error = PlaybackFailure(PlaybackErrorKind.PLAYBACK)
        }
        emit()
    }

    private fun scheduleLiveFallback(failure: PlaybackFailure): Boolean {
        val current = liveSpec ?: return false
        if (closed || failure.stopRequested || failure.kind != PlaybackErrorKind.NETWORK ||
            failure.diagnostic == "LIVE_URL_POLICY" || liveIntent != PlaybackIntent.PLAY
        ) return false
        val originGeneration = liveRevocationAtStart
        val candidates = liveBackups(current.channelKey)
        if (stopForRevokedTransition()) return true
        if (!liveApproval(current) || liveRevocationGeneration(current) != originGeneration) {
            stop()
            return true
        }
        val next = candidates.firstOrNull {
            it !in liveAttempted && liveApproval(it)
        } ?: return false
        liveAttempted += next
        liveRetry?.cancel();liveRetry=null
        liveRetryAttempts = 0
        livePrepared = false
        liveTransitionRevocations[current] = originGeneration
        liveSpec = next
        liveRevocationAtStart = liveRevocationGeneration(next)
        liveIntent = PlaybackIntent.PLAY
        currentTitle = next.channelKey
        diagnostics = "Переключаемся на одобренный резерв: ${next.streamId}."
        error = null
        prepareLive()
        return true
    }

    private fun scheduleLiveRetry(failure: PlaybackFailure): Boolean {
        val spec = liveSpec ?: return false
        if (closed || failure.stopRequested || failure.onlineRecovery != OnlineRecovery.NETWORK ||
            liveIntent != PlaybackIntent.PLAY || liveRetryAttempts >= 3
        ) return false
        liveRetryAttempts++
        val wait = (1_000L shl (liveRetryAttempts - 1).coerceAtMost(5)).coerceAtMost(30_000L)
        liveRetry?.cancel()
        livePrepared = false
        invalidateRequest()
        val request = generation
        status = PlaybackStatus.BUFFERING
        error = null
        diagnostics = "Восстанавливаем прямой эфир. Попытка $liveRetryAttempts через ${wait / 1000} с."
        emit()
        liveRetry = scope.launch {
            delay(wait)
            if (!closed && generation == request && liveSpec == spec && liveIntent == PlaybackIntent.PLAY) {
                liveRetry = null
                if (liveApproval(spec) && !hasNewLiveRevocation(spec)) prepareLive() else stop()
            }
        }
        return true
    }

    fun onSessionChanged() {
        if (closed || startupStorageBlocked || liveSpec != null) return
        if (!authorizationGate() && currentNeedsYouTubeSession()) {
            if (state.intent != PlaybackIntent.STOP && !state.finished) {
                status = PlaybackStatus.WAITING_FOR_SESSION
                emit()
            }
            return
        }
        if (state.intent == PlaybackIntent.STOP || state.finished) return
        if (preparedItemId == null) prepareCurrent()
    }

    fun pauseResume() {
        if (closed) return
        if (liveSpec != null) {
            if (liveIntent == PlaybackIntent.PLAY) pauseLive() else resumeLive()
            return
        }
        if (state.currentItem == null) return
        if (state.intent != PlaybackIntent.PLAY) {
            play()
            return
        }
        onlineRetry?.cancel();onlineRetry=null
        savePosition()
        state = state.togglePause()
        player.pause()
        status = PlaybackStatus.PAUSED
        persist()
        emit()
    }

    fun next() {
        if (closed || liveSpec != null || state.items.isEmpty()) return
        state = captureProgress(state).next()
        currentTitle = ""
        diagnostics = ""
        error = null
        refreshAttempted = false
        persist()
        if (state.currentItem != null && !state.finished && state.intent != PlaybackIntent.STOP) {
            prepareCurrent()
        } else {
            invalidateRequest()
            status = if (state.finished) PlaybackStatus.ENDED else PlaybackStatus.STOPPED
            emit()
        }
    }

    fun stop() {
        if (closed) return
        if (liveSpec != null) {
            exitLive(resumeProgramme = false)
            return
        }
        savePosition()
        state = state.stop()
        currentTitle = ""
        diagnostics = ""
        error = null
        refreshAttempted = false
        invalidateRequest()
        status = PlaybackStatus.STOPPED
        persist()
        emit()
    }

    fun clearAll(expectedVersion: Long): Boolean {
        if (closed || state.version != expectedVersion) return false
        if (liveSpec != null) discardLive()
        var cleared = QueueState.Empty.copy(version = state.version + 1, batchReceipts = state.batchReceipts, progress=state.progress, favorites=state.favorites, childScreen=ChildScreen(state.childScreen.enabled))
        cleared = commitState(cleared)
        state = cleared
        invalidateRequest()
        currentTitle = ""; diagnostics = ""; error = null
        status = PlaybackStatus.STOPPED
        emit()
        return true
    }

    fun deletePending(queueItemId: String) {
        if (closed) return
        var updated = state.deletePending(queueItemId)
        if (updated == state) return
        state = updated
        persist()
        emit()
    }

    fun playNow(videoId: String) {
        if (closed) return
        if (liveSpec != null) discardLive()
        state = captureProgress(state).playNow(QueueItem(UUID.randomUUID().toString(), videoId))
        currentTitle = ""
        diagnostics = ""
        error = null
        refreshAttempted = false
        persist()
        if (!authorizationGate() && currentNeedsYouTubeSession()) {
            status = PlaybackStatus.WAITING_FOR_SESSION
            emit()
            return
        }
        prepareCurrent()
    }

    /** Explicit parent selection, without inserting another copy into the programme. */
    fun selectQueued(id: String, expectedVersion: Long, positionMs: Long, play: Boolean, key: String,
        fingerprint: String, groupId: String? = null, onlinePlaylist: Boolean = false): BatchAddResult {
        if(closed) return BatchAddResult.STORAGE_ERROR
        batchReplay(key,fingerprint)?.let { return it }
        if(state.version!=expectedVersion) return BatchAddResult.CONFLICT
        val index=state.items.indexOfFirst { it.queueItemId==id }
        require(index>=0 && positionMs in 0..604_800_000L)
        require(groupId == null || state.groups.any { it.id == groupId && state.items[index].videoId in it.videoIds })
        require(!onlinePlaylist || (play && groupId != null && onlinePlaylistSource != null))
        val now=System.currentTimeMillis();val receipts=state.batchReceipts.filter { now-it.createdAtMs<=86_400_000 }
        if(receipts.size>=1000)return BatchAddResult.RECEIPT_LIMIT
        var updated=captureProgress(state).copy(currentIndex=index,activeGroupId=groupId,positionMs=positionMs,intent=if(play)PlaybackIntent.PLAY else PlaybackIntent.STOP,
            onlineGroupId=groupId.takeIf { onlinePlaylist },activeOnlineEntry=null,repeatsCompleted=0,
            finished=false,playNext=null,version=state.version+1,batchReceipts=receipts+BatchReceipt(key,fingerprint,now))
        try {updated = commitState(updated)} catch (_:Exception){return BatchAddResult.STORAGE_ERROR}
        if(liveSpec!=null)discardLive()
        state=updated;invalidateRequest();currentTitle="";diagnostics="";error=null;refreshAttempted=false;status=PlaybackStatus.STOPPED;emit()
        if(play)prepareCurrent()
        return BatchAddResult.APPLIED
    }

    /** Group ordering is metadata: the playing item, position and generation stay intact. */
    fun reorderGroups(ids: List<String>, groupId: String?, expectedVersion: Long, key: String, fingerprint: String): BatchAddResult {
        if (closed) return BatchAddResult.STORAGE_ERROR
        batchReplay(key, fingerprint)?.let { return it }
        if (state.version != expectedVersion) return BatchAddResult.CONFLICT
        require(ids.distinct().size == ids.size)
        val groups = if (groupId == null) {
            require(ids.size == state.groups.size && ids.toSet() == state.groups.map { it.id }.toSet())
            val byId = state.groups.associateBy { it.id }; ids.map { byId.getValue(it) }
        } else {
            val group = state.groups.find { it.id == groupId } ?: throw IllegalArgumentException()
            require(ids.size == group.videoIds.size && ids.toSet() == group.videoIds.toSet())
            state.groups.map { if (it.id == groupId) it.copy(videoIds = ids) else it }
        }
        val now = System.currentTimeMillis(); val receipts = state.batchReceipts.filter { now-it.createdAtMs <= 86_400_000 }
        if (receipts.size >= 1000) return BatchAddResult.RECEIPT_LIMIT
        var updated = state.copy(groups = groups, version = state.version + if(groups == state.groups) 0 else 1,
            batchReceipts = receipts + BatchReceipt(key,fingerprint,now))
        try { updated = commitState(updated) } catch (_: Exception) { return BatchAddResult.STORAGE_ERROR }
        state = updated; emit(); return BatchAddResult.APPLIED
    }

    /** Remove this fixed list; shared videos, downloaded files and saved collections remain. */
    fun removeGroup(groupId: String, expectedVersion: Long, key: String, fingerprint: String): BatchAddResult {
        if(closed)return BatchAddResult.STORAGE_ERROR
        batchReplay(key,fingerprint)?.let { return it }
        if(state.version!=expectedVersion)return BatchAddResult.CONFLICT
        val group=state.groups.find { it.id==groupId } ?: throw IllegalArgumentException()
        val groups=state.groups.filterNot { it.id==groupId }
        val shared=groups.flatMap { it.videoIds }.toSet()
        val removed=group.videoIds.toSet()-shared
        val items=state.items.filterNot { it.videoId in removed }
        val current=state.currentItem
        val currentRemains=items.any { it.queueItemId==current?.queueItemId }
        val stop=state.activeGroupId==groupId || !currentRemains
        val index=if(items.isEmpty()) -1 else if(currentRemains) items.indexOfFirst { it.queueItemId==current?.queueItemId } else state.currentIndex.coerceAtMost(items.lastIndex)
        val now=System.currentTimeMillis();val receipts=state.batchReceipts.filter {now-it.createdAtMs<=86_400_000}
        if(receipts.size>=1000)return BatchAddResult.RECEIPT_LIMIT
        var updated=state.copy(items=items,groups=groups,currentIndex=index,activeGroupId=if(stop)null else state.activeGroupId,
            onlineGroupId=state.onlineGroupId?.takeUnless { it==groupId },
            positionMs=if(currentRemains)state.positionMs else 0,intent=if(stop)PlaybackIntent.STOP else state.intent,
            finished=if(items.isEmpty() || stop)false else state.finished,
            childScreen=state.childScreen.copy(groupIds=state.childScreen.groupIds.filter { it!=groupId }),playNext=state.playNext?.takeIf { next -> items.any { it.videoId==next.videoId } },version=state.version+1,batchReceipts=receipts+BatchReceipt(key,fingerprint,now))
        try {updated = commitState(updated)} catch (_:Exception){return BatchAddResult.STORAGE_ERROR}
        state=updated
        if(stop){
            if(liveSpec!=null)discardLive() else invalidateRequest()
            currentTitle="";diagnostics="";error=null;status=PlaybackStatus.STOPPED
        }
        emit();return BatchAddResult.APPLIED
    }

    /** Reorder only the pending suffix; receipt and queue commit share the same atomic file. */
    fun reorderPending(ids: List<String>, expectedVersion: Long, key: String, fingerprint: String): BatchAddResult {
        if (closed) return BatchAddResult.STORAGE_ERROR
        batchReplay(key,fingerprint)?.let { return it }
        if (expectedVersion != state.version) return BatchAddResult.CONFLICT
        val pending = state.pendingItems
        require(ids.size == pending.size && ids.distinct().size == ids.size && ids.toSet() == pending.map { it.queueItemId }.toSet())
        val now = System.currentTimeMillis()
        val receipts = state.batchReceipts.filter { now - it.createdAtMs <= 86_400_000 }
        if(receipts.size >= 1000) return BatchAddResult.RECEIPT_LIMIT
        val byId = pending.associateBy { it.queueItemId }
        var updated = state.copy(items = state.items.take(state.currentIndex + 1) + ids.map { byId.getValue(it) }, version = state.version + 1,
            batchReceipts = receipts + BatchReceipt(key,fingerprint,now))
        try { updated = commitState(updated) } catch (_: Exception) { return BatchAddResult.STORAGE_ERROR }
        state = updated
        emit()
        return BatchAddResult.APPLIED
    }

    fun movePending(queueItemId: String, moveUp: Boolean) {
        if (closed) return
        var updated = state.movePending(queueItemId, moveUp)
        if (updated == state) return
        state = updated
        persist()
        emit()
    }

    fun clearPending() {
        if (closed) return
        var updated = state.clearPending()
        if (updated == state) return
        state = updated
        persist()
        emit()
    }

    /** Seek only the exact current player request. Preserve PLAY/PAUSE and persist before player I/O. */
    fun seekCurrent(itemId: String, expectedVersion: Long, expectedGeneration: Long, positionMs: Long): SeekResult {
        if(closed || state.currentItem?.queueItemId!=itemId || state.version!=expectedVersion || generation!=expectedGeneration)return SeekResult.CONFLICT
        val duration=player.durationMs()
        if(startupStorageBlocked || state.finished || state.intent==PlaybackIntent.STOP || preparedItemId!=itemId || !player.isSeekable() || duration==null)return SeekResult.UNAVAILABLE
        require(positionMs in 0..duration)
        var previous=state.withPosition(player.currentPositionMs())
        val target=positionMs.coerceAtMost((duration-1).coerceAtLeast(0))
        var updated=previous.withPosition(target).copy(version=state.version+1)
        try {updated = commitState(updated)} catch(_:Exception){storageWarning=true;emit();return SeekResult.STORAGE_ERROR}
        val previousStatus=status
        state=updated
        // An in-buffer seek may keep playing without a new onPlaying event. Real player
        // callbacks own BUFFERING/PLAYING, including callbacks synchronous with seekTo.
        status=if(state.intent==PlaybackIntent.PLAY && previousStatus==PlaybackStatus.PLAYING) PlaybackStatus.PLAYING
            else if(state.intent==PlaybackIntent.PLAY) PlaybackStatus.BUFFERING else PlaybackStatus.PAUSED
        try {player.seekTo(target)} catch(_:Exception){
            state=previous;status=previousStatus
            return try {previous = commitState(previous);emit();SeekResult.FAILED} catch(_:Exception){storageWarning=true;emit();SeekResult.STORAGE_ERROR}
        }
        emit();return SeekResult.APPLIED
    }

    fun savePosition() {
        val current = state.currentItem ?: return
        if (preparedItemId != current.queueItemId || state.finished) return
        state = captureProgress(state)
        state = commitState(state)
    }

    private fun captureProgress(original: QueueState, completed: Boolean = false): QueueState {
        val item=original.currentItem ?: return original
        if(preparedItemId!=item.queueItemId)return original
        val previous=original.progress[item.videoId] ?: VideoProgress()
        val duration=player.durationMs()?.coerceAtLeast(0) ?: previous.durationMs
        val position=if(completed && duration>0)duration else player.currentPositionMs().coerceAtLeast(0)
        val watched=if(completed)VideoWatchStatus.WATCHED else if(position>0)VideoWatchStatus.IN_PROGRESS else previous.status
        val progress=previous.copy(positionMs=position,durationMs=duration,status=watched,
            lastPlayedAtMs=if(completed || original.intent==PlaybackIntent.PLAY || position!=previous.positionMs)System.currentTimeMillis() else previous.lastPlayedAtMs)
        val history=original.progress.toMutableMap()
        if(item.videoId !in history && history.size>=10_000) {
            val oldest=history.filter { it.value.bookmarks.isEmpty() && it.key !in original.favorites }.minByOrNull { it.value.lastPlayedAtMs }?.key
            if(oldest!=null)history.remove(oldest) else return original.withPosition(position)
        }
        history[item.videoId]=progress
        return original.withPosition(position).copy(progress=history)
    }

    fun close() {
        if (closed) return
        closed = true
        generation++
        extractionJob?.cancel()
        onlineRetry?.cancel();onlineRetry=null
        liveRetry?.cancel();liveRetry=null
        livePrepared = false
    }

    override fun onEnded(generation: Long) {
        if (liveSpec != null) {
            if (!isCurrentLiveRequest(generation)) return
            livePrepared = false
            liveIntent = PlaybackIntent.STOP
            diagnostics = ""
            status = PlaybackStatus.ENDED
            error = null
            emit()
            return
        }
        if (!isCurrentPlayerRequest(generation)) return
        val stopping = state.stopAfterCurrent
        state = captureProgress(state, completed = true).afterCompletion()
        if(stopping)state=state.copy(intent=PlaybackIntent.STOP,stopAfterCurrent=false)
        currentTitle = ""
        diagnostics = ""
        error = null
        refreshAttempted = false
        retryItem = null
        persist()
        if (state.intent == PlaybackIntent.PLAY && !state.finished) {
            prepareCurrent()
        } else {
            invalidateRequest()
            status = PlaybackStatus.ENDED
            emit()
        }
    }

    override fun onError(generation: Long, failure: PlaybackFailure) {
        if (liveSpec != null) {
            handleLiveError(generation, failure)
            return
        }
        if (!isCurrentPlayerRequest(generation)) return
        savePosition()
        if(failure.stopRequested) {
            state=state.stop();invalidateRequest();persist();status=PlaybackStatus.ERROR;error=failure;emit();return
        }
        if (scheduleOnlineRetry(failure))return
        if (failure.canRefresh && !refreshAttempted && state.intent != PlaybackIntent.STOP) {
            refreshAttempted = true
            prepareCurrent(preserveRefreshAttempt = true)
            return
        }
        preparedItemId = null
        status = PlaybackStatus.ERROR
        error = failure
        emit()
    }

    private fun handleLiveError(generation: Long, failure: PlaybackFailure) {
        val spec = liveSpec ?: return
        if (!isCurrentLiveRequest(generation)) return
        livePrepared = false
        if (stopForRevokedTransition()) return
        if (!liveApproval(spec) || hasNewLiveRevocation(spec)) {
            stop()
            return
        }
        if (scheduleLiveRetry(failure)) return
        if (scheduleLiveFallback(failure)) return
        diagnostics = if (liveAttempted.size > 1) {
            "Разрешённые резервы не помогли. Автоматическое переключение остановлено."
        } else {
            "Автоматическое восстановление остановлено после ограниченного числа попыток."
        }
        status = PlaybackStatus.ERROR
        error = failure
        emit()
    }

    private fun scheduleOnlineRetry(failure:PlaybackFailure,sourceFailure:Boolean=false):Boolean {
        val item=state.currentItem ?: return false
        val mode=if(sourceFailure && failure.kind==PlaybackErrorKind.NETWORK)OnlineRecovery.NETWORK else failure.onlineRecovery
        if(failure.stopRequested || mode==OnlineRecovery.NONE || item.local || !isOnlinePlayback(item) ||
            state.intent!=PlaybackIntent.PLAY || state.finished || closed)return false
        if(retryItem!=item.queueItemId || state.positionMs>=retryAnchor+20_000) {
            retryItem=item.queueItemId;retryAnchor=state.positionMs;retryAttempts=0;containerRetries=0
        }
        if(mode==OnlineRecovery.CONTAINER && containerRetries>=2)return false
        if(mode==OnlineRecovery.CONTAINER)containerRetries++
        retryAttempts=(retryAttempts+1).coerceAtMost(1_000_000)
        val wait=(1_000L shl (retryAttempts-1).coerceAtMost(5)).coerceAtMost(30_000L)
        invalidateRequest()
        val request=generation
        status=PlaybackStatus.BUFFERING;error=null
        diagnostics="Восстанавливаем онлайн-просмотр с сохранённого места. Попытка $retryAttempts через ${wait/1000} с."
        emit()
        onlineRetry=scope.launch {
            delay(wait)
            if(!closed && generation==request && state.currentItem?.queueItemId==item.queueItemId &&
                state.intent==PlaybackIntent.PLAY && !state.finished && isOnlinePlayback(item)) {
                onlineRetry=null
                prepareCurrent(preserveRefreshAttempt=true)
            }
        }
        return true
    }

    override fun onFirstFrame(generation: Long) {
        if (liveSpec != null) {
            if (!isCurrentLiveRequest(generation)) return
            if (stopForRevokedTransition()) return
            liveTransitionRevocations.clear()
            liveRetryAttempts = 0
            diagnostics = ""
            status = if (liveIntent == PlaybackIntent.PLAY) PlaybackStatus.PLAYING else PlaybackStatus.PAUSED
            error = null
            emit()
            return
        }
        if (!isCurrentPlayerRequest(generation)) return
        status = if (state.intent == PlaybackIntent.PLAY) {
            PlaybackStatus.PLAYING
        } else {
            PlaybackStatus.PAUSED
        }
        error = null
        emit()
    }

    override fun onPlaying(generation: Long) {
        if (liveSpec != null) {
            if (!isCurrentLiveRequest(generation) || liveIntent != PlaybackIntent.PLAY) return
            liveRetryAttempts = 0
            status = PlaybackStatus.PLAYING
            error = null
            emit()
            return
        }
        if (!isCurrentPlayerRequest(generation) || state.intent != PlaybackIntent.PLAY) return
        status = PlaybackStatus.PLAYING
        error = null
        emit()
    }

    override fun onBuffering(generation: Long) {
        if (liveSpec != null) {
            if (!isCurrentLiveRequest(generation) || liveIntent != PlaybackIntent.PLAY) return
            status = PlaybackStatus.BUFFERING
            emit()
            return
        }
        if (!isCurrentPlayerRequest(generation) || state.intent != PlaybackIntent.PLAY) return
        status = PlaybackStatus.BUFFERING
        emit()
    }

    override fun onDiagnostics(generation: Long, diagnostics: String) {
        if (liveSpec != null) {
            if (!isCurrentLiveRequest(generation)) return
            this.diagnostics = diagnostics
            emit()
            return
        }
        if (!isCurrentPlayerRequest(generation)) return
        this.diagnostics = diagnostics
        emit()
    }

    internal fun handleResolved(
        generation: Long,
        queueItemId: String,
        resolved: ResolvedVideo,
    ) {
        if (!isCurrentExtraction(generation, queueItemId)) return
        try {
            preparedItemId = queueItemId
            currentTitle = resolved.title
            localPlayback = resolved.video.url.startsWith("file:")
            diagnostics = resolved.selectionDescription
            player.prepare(
                generation = generation,
                video = resolved,
                positionMs = state.positionMs,
                playWhenReady = state.intent == PlaybackIntent.PLAY,
            )
            status = if (state.intent == PlaybackIntent.PLAY) {
                PlaybackStatus.BUFFERING
            } else {
                PlaybackStatus.PAUSED
            }
            error = null
        } catch (error: Exception) {
            preparedItemId = null
            status = PlaybackStatus.ERROR
            this.error = PlaybackFailure(PlaybackErrorKind.PLAYBACK)
        }
        emit()
    }

    internal fun handleSourceError(
        generation: Long,
        queueItemId: String,
        cause: Throwable,
    ) {
        if (!isCurrentExtraction(generation, queueItemId)) return
        preparedItemId = null
        val failure = if (cause is YouTubeSourceException) {
            cause.failure
        } else {
            PlaybackFailure(PlaybackErrorKind.EXTRACTOR)
        }
        if(scheduleOnlineRetry(failure,sourceFailure=true))return
        if (failure.stopRequested) {
            state = state.stop()
            refreshAttempted = false
            persist()
        }
        status = PlaybackStatus.ERROR
        error = failure
        emit()
    }

    private fun isOnlinePlayback(item: QueueItem): Boolean =
        !item.local && (state.onlinePlaybackRequested || onlinePlayback(item.videoId))

    private fun prepareCurrent(preserveRefreshAttempt: Boolean = false) {
        if (liveSpec != null) return
        val current = state.currentItem ?: return
        val selectedSource = when {
            current.local -> localSource
            state.onlinePlaybackRequested -> onlinePlaylistSource
            else -> source
        }
        if (!authorizationGate() && currentNeedsYouTubeSession()) {
            status = PlaybackStatus.WAITING_FOR_SESSION
            emit()
            return
        }
        if (!preserveRefreshAttempt) refreshAttempted = false
        invalidateRequest()
        val requestGeneration = generation
        status = PlaybackStatus.LOADING
        error = null
        emit()
        extractionJob = scope.launch {
            try {
                val resolved = withContext(ioDispatcher) {
                    checkNotNull(selectedSource) {
                        if (current.local) "LOCAL_SOURCE_UNAVAILABLE" else "ONLINE_PLAYLIST_SOURCE_UNAVAILABLE"
                    }.resolve(current.videoId)
                }
                handleResolved(requestGeneration, current.queueItemId, resolved)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                handleSourceError(requestGeneration, current.queueItemId, error)
            }
        }
    }

    private fun invalidateRequest() {
        onlineRetry?.cancel();onlineRetry=null
        localPlayback = false
        generation++
        extractionJob?.cancel()
        extractionJob = null
        preparedItemId = null
        player.stop()
    }

    private fun isCurrentExtraction(generation: Long, queueItemId: String): Boolean =
        !closed && liveSpec == null && this.generation == generation && state.currentItem?.queueItemId == queueItemId

    private fun isCurrentPlayerRequest(generation: Long): Boolean {
        val current = state.currentItem ?: return false
        return !closed && liveSpec == null && this.generation == generation && preparedItemId == current.queueItemId
    }

    private fun isCurrentLiveRequest(generation: Long): Boolean =
        !closed && liveSpec != null && livePrepared && this.generation == generation && liveGeneration == generation

    private fun persist() {
        state = state.copy(version = state.version + 1)
        state = commitState(state)
        startupStorageBlocked = false
    }

    private fun emit() {
        updatedAtMs = System.currentTimeMillis()
        listener?.invoke(currentSnapshot())
    }

    fun currentSnapshot(): CoordinatorSnapshot = CoordinatorSnapshot(
        queueState = if(liveSpec == null && preparedItemId==state.currentItem?.queueItemId && preparedItemId!=null && !state.finished && player.durationMs()!=null && player.isSeekable()) state.withPosition(player.currentPositionMs()) else state,
        status = status,
        localPlayback = localPlayback,
        currentTitle = currentTitle,
        diagnostics = diagnostics,
        error = error,
        generation = generation,
        storageWarning = storageWarning,
        updatedAtMs = updatedAtMs,
        durationMs = if(liveSpec == null && preparedItemId!=null && preparedItemId==state.currentItem?.queueItemId)player.durationMs() else null,
        bufferedPositionMs = if(liveSpec == null && preparedItemId!=null && preparedItemId==state.currentItem?.queueItemId)player.bufferedPositionMs() else null,
        seekable = liveSpec == null && preparedItemId!=null && preparedItemId==state.currentItem?.queueItemId && !state.finished && state.intent!=PlaybackIntent.STOP && player.isSeekable(),
        live = liveSpec?.let { LiveSnapshot(it, liveIntent) },
    )
}

private data class LiveReturnContext(
    val queueItemId: String?,
    val positionMs: Long,
    val intent: PlaybackIntent,
    val finished: Boolean,
    val activeGroupId: String?,
    val currentTitle: String,
    val diagnostics: String,
)

package dev.siyovush.parentcast.tv.queue

data class QueueItem(
    val queueItemId: String,
    val videoId: String,
    val local: Boolean = false,
    val title: String = "",
) {
    init {
        require(title.length <= 500 && title.none(Character::isISOControl))
        require(queueItemId.isNotBlank())
        require(if (local) Regex("local_[0-9a-f]{32}").matches(videoId) else dev.siyovush.parentcast.tv.media.OnlineMediaIds.isOnline(videoId))
    }

}

enum class PlaybackIntent {
    PLAY,
    PAUSE,
    STOP,
}

enum class RepeatMode { OFF, ONE, PLAYLIST }

data class QueueAddition(val added: Int, val skipped: Int, val groupId: String? = null)
data class BatchReceipt(val key: String, val fingerprint: String, val createdAtMs: Long, val addition: QueueAddition? = null)

enum class BatchAddResult { APPLIED, REPLAY, CONFLICT, KEY_REUSED, STORAGE_ERROR, RECEIPT_LIMIT }

data class QueueState(
    val items: List<QueueItem> = emptyList(),
    val currentIndex: Int = -1,
    val positionMs: Long = 0,
    val intent: PlaybackIntent = PlaybackIntent.STOP,
    val finished: Boolean = false,
    val version: Long = 0,
    val batchReceipts: List<BatchReceipt> = emptyList(),
    val groups: List<QueueGroup> = emptyList(),
    val activeGroupId: String? = null,
    val progress: Map<String, VideoProgress> = emptyMap(),
    val favorites: Set<String> = emptySet(),
    val playNext: NextVideo? = null,
    val stopAfterCurrent: Boolean = false,
    val childScreen: ChildScreen = ChildScreen(),
    val undo: ProgrammeUndo? = null,
    val onlineGroupId: String? = null,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val repeatLimit: Int? = null,
    val repeatsCompleted: Int = 0,
    val onlineQueue: List<OnlineQueueEntry> = emptyList(),
    val activeOnlineEntry: OnlineQueueEntry? = null,
) {
    init {
        require(items.map(QueueItem::queueItemId).distinct().size == items.size)
        if (items.isEmpty()) {
            require(currentIndex == -1)
            require(positionMs == 0L)
            require(!finished)
        } else {
            require(currentIndex in items.indices)
        }
        require(positionMs >= 0L)
        require(groups.size <= 100 && groups.map { it.id }.distinct().size == groups.size)
        val ids = items.map { it.videoId }.toSet()
        require(groups.all { ids.containsAll(it.videoIds) })
        require(activeGroupId == null || groups.any { it.id == activeGroupId && currentItem?.videoId in it.videoIds })
        require(progress.size <= 10_000 && progress.keys.all(::validProgrammeVideoId))
        require(favorites.size <= 10_000 && favorites.all(::validProgrammeVideoId))
        require(playNext == null || playNext.videoId in ids)
        require(onlineQueue.size <= 100 && onlineQueue.distinct().size == onlineQueue.size)
        require(repeatLimit == null || (repeatMode != RepeatMode.OFF && repeatLimit in 1..100))
        require(repeatsCompleted in 0..(repeatLimit ?: 0))
        require(childScreen.groupIds.all { id -> groups.any { it.id == id } })
    }

    val currentItem: QueueItem?
        get() = items.getOrNull(currentIndex)

    val pendingItems: List<QueueItem>
        get() = if (currentIndex < 0) emptyList() else items.drop(currentIndex + 1)

    val activeGroup: QueueGroup? get() = groups.find { it.id == activeGroupId }
    val onlinePlaylistActive: Boolean get() = activeGroupId != null && activeGroupId == onlineGroupId
    val onlineSingleActive: Boolean get() = activeOnlineEntry?.videoId?.let { it == currentItem?.videoId } == true ||
        playNext?.let { it.inFlight && it.online && it.videoId == currentItem?.videoId } == true
    val onlinePlaybackRequested: Boolean get() = onlinePlaylistActive || onlineSingleActive

    fun onlineEntryVideo(entry: OnlineQueueEntry): QueueItem? {
        val single = entry.videoId
        if (single != null) return items.find { it.videoId == single && !it.local }
        val group = groups.find { it.id == entry.groupId } ?: return null
        if (group.videoIds.none(dev.siyovush.parentcast.tv.media.OnlineMediaIds::isOnline)) return null
        return items.find { it.videoId == group.videoIds.first() }
    }

    fun upcomingOnline(): List<OnlineQueueEntry> = onlineQueue.filter { onlineEntryVideo(it) != null }

    fun enqueueOnline(entry: OnlineQueueEntry): QueueState {
        require(onlineEntryVideo(entry) != null)
        val pending = upcomingOnline()
        if (entry in pending) return this
        if (pending.size >= 100) throw ProgrammeConflict("ONLINE_QUEUE_FULL")
        return copy(onlineQueue = pending + entry)
    }
    fun remainingItems(): List<QueueItem> {
        val group = activeGroup ?: return items.drop(currentIndex.coerceAtLeast(0))
        val ids = group.videoIds.drop(group.videoIds.indexOf(currentItem?.videoId).coerceAtLeast(0))
        val byId = items.associateBy { it.videoId }
        return ids.mapNotNull(byId::get)
    }
    private fun retain(retained: List<QueueItem>): QueueState {
        val ids = retained.map { it.videoId }.toSet()
        val kept = groups.mapNotNull { g -> g.withMembers(g.videoIds.filter { it in ids }) }
        return copy(items = retained, groups = kept, activeGroupId = activeGroupId?.takeIf { id -> kept.any { it.id == id } },
            onlineGroupId = onlineGroupId?.takeIf { id -> kept.any { it.id == id } },
            playNext = playNext?.takeIf { it.videoId in ids }, childScreen = childScreen.copy(groupIds = childScreen.groupIds.filter { id -> kept.any { it.id == id } }))
    }

    fun add(item: QueueItem): QueueState = if (items.any { it.videoId == item.videoId }) this else copy(
        items = items + item,
        currentIndex = if (items.isEmpty()) 0 else currentIndex,
    )

    fun playNow(item: QueueItem): QueueState {
        val existing = items.indexOfFirst { it.videoId == item.videoId }
        if (existing >= 0) return copy(currentIndex = existing, positionMs = 0, activeGroupId = null, onlineGroupId = null, playNext = null, activeOnlineEntry = null,
            intent = PlaybackIntent.PLAY, finished = false, repeatsCompleted = 0)
        if (items.isEmpty()) {
            return copy(items = listOf(item), currentIndex = 0, positionMs = 0, intent = PlaybackIntent.PLAY, finished = false, activeGroupId = null, onlineGroupId = null, playNext = null, activeOnlineEntry = null, repeatsCompleted = 0)
        }
        if (finished) {
            return copy(
                items = items + item, activeGroupId = null, onlineGroupId = null, playNext = null, activeOnlineEntry = null,
                currentIndex = items.size,
                positionMs = 0,
                intent = PlaybackIntent.PLAY,
                finished = false,
                repeatsCompleted = 0,
            )
        }
        return copy(
            items = items.take(currentIndex + 1) + item + items.drop(currentIndex + 1), activeGroupId = null, onlineGroupId = null, playNext = null, activeOnlineEntry = null,
            currentIndex = currentIndex + 1,
            positionMs = 0,
            intent = PlaybackIntent.PLAY,
            finished = false,
            repeatsCompleted = 0,
        )
    }

    fun play(): QueueState {
        if (items.isEmpty()) return this
        if (finished) queuedOnlineSuccessor()?.let { return it.copy(intent = PlaybackIntent.PLAY) }
        if (finished && onlineSingleActive) return copy(positionMs = 0, finished = false, intent = PlaybackIntent.PLAY, repeatsCompleted = 0)
        if (finished && activeGroup != null) return copy(currentIndex = items.indexOfFirst { it.videoId == activeGroup!!.videoIds.first() },
            positionMs = 0, intent = PlaybackIntent.PLAY, finished = false, repeatsCompleted = 0)
        if (finished && currentIndex < items.lastIndex) {
            return copy(
                currentIndex = currentIndex + 1,
                positionMs = 0,
                intent = PlaybackIntent.PLAY,
                finished = false,
                repeatsCompleted = 0,
            )
        }
        return copy(
            positionMs = if (finished) 0 else positionMs,
            intent = PlaybackIntent.PLAY,
            finished = false,
            repeatsCompleted = if (finished) 0 else repeatsCompleted,
        )
    }

    fun togglePause(): QueueState = if (intent == PlaybackIntent.PLAY) {
        copy(intent = PlaybackIntent.PAUSE)
    } else {
        play()
    }

    fun stop(): QueueState = copy(intent = PlaybackIntent.STOP)

    fun afterCompletion(): QueueState {
        if (stopAfterCurrent && (upcomingOnline().isNotEmpty() || playNext?.online == true))
            return copy(positionMs = 0, intent = PlaybackIntent.STOP, finished = true)
        if (stopAfterCurrent || intent != PlaybackIntent.PLAY) return nextIgnoringOnlineQueue(false)
        queuedOnlineSuccessor()?.let { return it }
        val canRepeat = repeatLimit == null || repeatsCompleted < repeatLimit
        // An explicitly queued next video takes precedence over repeating this item.
        if (canRepeat && repeatMode == RepeatMode.ONE && playNext == null)
            return copy(positionMs = 0, finished = false, repeatsCompleted = countRepeat())
        return nextIgnoringOnlineQueue(repeatPlaylist = canRepeat && repeatMode == RepeatMode.PLAYLIST)
    }

    private fun countRepeat(): Int = if (repeatLimit == null) 0 else repeatsCompleted + 1

    fun next(): QueueState = (queuedOnlineSuccessor() ?: nextIgnoringOnlineQueue(false)).copy(repeatsCompleted = 0)

    private fun queuedOnlineSuccessor(): QueueState? {
        if (playNext != null) return null
        val pending = upcomingOnline()
        val target = pending.firstOrNull() ?: return null
        // A scheduled playlist is one queue entry. Play all its remaining clips before advancing.
        if (activeGroupId != null && activeOnlineEntry?.groupId == activeGroupId) {
            val nextInGroup = nextIgnoringOnlineQueue(false)
            if (!nextInGroup.finished) return nextInGroup
        }
        val item = checkNotNull(onlineEntryVideo(target))
        return copy(currentIndex = items.indexOf(item), activeGroupId = target.groupId,
            onlineGroupId = target.groupId, positionMs = 0, finished = false,
            onlineQueue = pending.drop(1), activeOnlineEntry = target, repeatsCompleted = 0)
    }

    private fun nextIgnoringOnlineQueue(repeatPlaylist: Boolean): QueueState {
        if (items.isEmpty()) return this
        playNext?.let { queued ->
            if (!queued.inFlight) {
                val following = copy(playNext = null).nextIgnoringOnlineQueue(repeatPlaylist)
                val ordinary = if (queued.online && !following.finished && following.currentItem?.videoId == queued.videoId)
                    following.nextIgnoringOnlineQueue(repeatPlaylist) else following
                return copy(currentIndex = items.indexOfFirst { it.videoId == queued.videoId }, activeGroupId = null,
                    positionMs = 0, finished = false, repeatsCompleted = ordinary.repeatsCompleted,
                    playNext = queued.copy(inFlight = true, returnVideoId = ordinary.currentItem?.videoId?.takeUnless { ordinary.finished }, returnGroupId = ordinary.activeGroupId))
            }
            val index = items.indexOfFirst { it.videoId == queued.returnVideoId }
            val returnGroupAvailable = queued.returnGroupId == null || groups.any { it.id == queued.returnGroupId && queued.returnVideoId in it.videoIds }
            val resume = copy(playNext = null)
            val returnsToOnlinePlaylist = index >= 0 && returnGroupAvailable && queued.returnGroupId != null && queued.returnGroupId == activeOnlineEntry?.groupId
            if (queued.online && !returnsToOnlinePlaylist) resume.queuedOnlineSuccessor()?.let { return it }
            return if (index < 0 || !returnGroupAvailable) resume.copy(positionMs = 0, intent = PlaybackIntent.STOP, finished = true)
                else resume.copy(currentIndex = index, positionMs = 0, finished = false,
                    activeGroupId = queued.returnGroupId?.takeIf { id -> groups.any { it.id == id && items[index].videoId in it.videoIds } })
        }
        activeGroup?.let { group ->
            val followingId = group.videoIds.getOrNull(group.videoIds.indexOf(currentItem!!.videoId) + 1)
            val nextId = followingId ?: group.videoIds.first().takeIf { repeatPlaylist }
            return if (nextId == null) copy(positionMs = 0, intent = PlaybackIntent.STOP, finished = true)
                else copy(currentIndex = items.indexOfFirst { it.videoId == nextId }, positionMs = 0, finished = false,
                    repeatsCompleted = if (followingId == null) countRepeat() else repeatsCompleted)
        }
        if (onlineSingleActive) return copy(positionMs = 0, intent = PlaybackIntent.STOP, finished = true)
        if (currentIndex < items.lastIndex) {
            return copy(
                currentIndex = currentIndex + 1,
                positionMs = 0,
                finished = false,
            )
        }
        return copy(
            positionMs = 0,
            intent = PlaybackIntent.STOP,
            finished = true,
        )
    }

    fun deletePending(queueItemId: String): QueueState {
        val index = items.indexOfFirst { it.queueItemId == queueItemId }
        if (index <= currentIndex) return this
        return retain(items.filterNot { it.queueItemId == queueItemId })
    }

    fun movePending(queueItemId: String, moveUp: Boolean): QueueState {
        val index = items.indexOfFirst { it.queueItemId == queueItemId }
        val otherIndex = if (moveUp) index - 1 else index + 1
        if (index <= currentIndex || otherIndex <= currentIndex || otherIndex >= items.size) {
            return this
        }
        return copy(
            items = items.toMutableList().apply {
                add(otherIndex, removeAt(index))
            },
        )
    }

    fun clearPending(): QueueState = retain(items.take(currentIndex + 1))

    fun withPosition(positionMs: Long): QueueState = copy(
        positionMs = positionMs.coerceAtLeast(0),
    )

    companion object {
        val Empty = QueueState()
    }
}

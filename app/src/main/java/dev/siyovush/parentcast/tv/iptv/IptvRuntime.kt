package dev.siyovush.parentcast.tv.iptv

import java.io.File

/** A damaged catalog or an explicit revoke fails closed; a failed import does not revoke playback. */
enum class IptvWriteResult { APPLIED, UNCHANGED, NOT_FOUND, STORAGE_ERROR, CONFLICT }

private data class IptvRuntimeState(
    val catalog: IptvCatalog,
    val loadError: String?,
    val pendingRevokes: Set<LiveStreamSpec>,
    val revocationGenerations: Map<LiveStreamSpec, Long> = emptyMap(),
)

private data class RevokeDraft(
    val generation: Long,
    val result: IptvWriteResult? = null,
)

class IptvRuntime(
    private val file: File,
    private val store: IptvCatalogStore = AtomicIptvCatalogStore(file),
) {
    private val stateLock = Any()
    private val storageLock = Any()

    @Volatile
    private var state = IptvRuntimeState(IptvCatalog.Empty, null, emptySet())

    val catalog: IptvCatalog get() = state.catalog
    val loadError: String? get() = state.loadError

    @Volatile
    var onCatalogChanged: () -> Unit = {}

    @Volatile
    var onLiveRevoked: (LiveStreamSpec, Long) -> Unit = { _, _ -> }

    init {
        reload(seedIfMissing = true)
    }

    fun reload(seedIfMissing: Boolean = false) {
        synchronized(storageLock) {
            try {
                if (seedIfMissing && !file.isFile) store.write(IptvSeedCatalog.catalog())
                val loaded = store.read()
                synchronized(stateLock) {
                    val current = state
                    state = current.copy(
                        catalog = loaded.withoutPending(current.pendingRevokes),
                        loadError = null,
                    )
                }
            } catch (error: Exception) {
                synchronized(stateLock) {
                    state = state.copy(
                        catalog = IptvCatalog.Empty,
                        loadError = "Каталог IPTV недоступен (${error.javaClass.simpleName}). " +
                            "Одобрённые каналы отключены; повреждённый файл не перезаписан.",
                    )
                }
            }
        }
        onCatalogChanged()
    }

    fun isApproved(spec: LiveStreamSpec): Boolean {
        val current = state
        return current.loadError == null && spec !in current.pendingRevokes &&
            current.catalog.approvedStream(spec) != null
    }

    fun revocationGeneration(spec: LiveStreamSpec): Long = state.revocationGenerations[spec] ?: 0L

    fun approvedBackups(channelKey: String): List<LiveStreamSpec> {
        val current = state
        if (current.loadError != null) return emptyList()
        return current.catalog.channel(channelKey)?.approvedBackups.orEmpty().mapNotNull { stream ->
            LiveStreamSpec(channelKey, stream.id, stream.url).takeIf(::isApproved)
        }
    }

    fun setBackup(spec: LiveStreamSpec, order: Int?): IptvWriteResult = synchronized(storageLock) {
        require(order == null || order in 1..20)
        val current = state
        if (current.loadError != null) return@synchronized IptvWriteResult.STORAGE_ERROR
        val channel = current.catalog.channel(spec.channelKey)
            ?: return@synchronized IptvWriteResult.NOT_FOUND
        val target = channel.streams.find { it.id == spec.streamId && it.url == spec.url }
            ?: return@synchronized IptvWriteResult.NOT_FOUND
        if (!target.approved || spec in current.pendingRevokes) {
            return@synchronized IptvWriteResult.NOT_FOUND
        }
        val ordered = channel.approvedBackups.filter { it.id != spec.streamId || it.url != spec.url }
            .toMutableList()
        if (order != null) ordered.add((order - 1).coerceAtMost(ordered.size), target)
        val updated = current.catalog.copy(channels = current.catalog.channels.map { currentChannel ->
            if (currentChannel.key != spec.channelKey) {
                currentChannel
            } else {
                currentChannel.copy(streams = currentChannel.streams.map { stream ->
                    if (stream.id == spec.streamId && stream.url == spec.url) {
                        stream.copy(backupOrder = order?.let { ordered.indexOf(target) + 1 })
                    } else if (stream.backupOrder != null) {
                        val position = ordered.indexOfFirst { it.id == stream.id && it.url == stream.url }
                        if (position >= 0) stream.copy(backupOrder = position + 1) else stream
                    } else {
                        stream
                    }
                })
            }
        })
        writeLocked(current, updated, failClosed = false)
    }

    fun approve(spec: LiveStreamSpec): IptvWriteResult = synchronized(storageLock) {
        val current = state
        if (current.loadError != null) return@synchronized IptvWriteResult.STORAGE_ERROR
        if (spec !in current.pendingRevokes && current.catalog.approvedStream(spec) != null) {
            return@synchronized IptvWriteResult.UNCHANGED
        }
        val exists = current.catalog.channel(spec.channelKey)?.streams?.any {
            it.id == spec.streamId && it.url == spec.url
        } == true
        if (!exists) return@synchronized IptvWriteResult.NOT_FOUND
        writeLocked(
            current,
            current.catalog.approveStream(spec.channelKey, spec.streamId, spec.url),
            clearPendingRevoke = spec,
        )
    }

    fun revoke(spec: LiveStreamSpec): IptvWriteResult {
        val draft = synchronized(stateLock) {
            val current = state
            if (current.loadError != null) {
                return@synchronized RevokeDraft(0L, IptvWriteResult.STORAGE_ERROR)
            }
            val exists = current.catalog.channel(spec.channelKey)?.streams?.any {
                it.id == spec.streamId && it.url == spec.url
            } == true
            if (!exists) return@synchronized RevokeDraft(0L, IptvWriteResult.NOT_FOUND)
            val generation = (current.revocationGenerations[spec] ?: 0L) + 1L
            state = current.copy(
                catalog = current.catalog.revokeStream(spec.channelKey, spec.streamId, spec.url),
                pendingRevokes = current.pendingRevokes + spec,
                revocationGenerations = current.revocationGenerations + (spec to generation),
            )
            RevokeDraft(generation)
        }
        draft.result?.let { return it }
        onLiveRevoked(spec, draft.generation)
        onCatalogChanged()
        return synchronized(storageLock) {
            val current = state
            when {
                current.loadError != null -> IptvWriteResult.STORAGE_ERROR
                spec !in current.pendingRevokes ||
                    current.revocationGenerations[spec] != draft.generation -> IptvWriteResult.APPLIED
                else -> writeLocked(
                    current,
                    current.catalog.revokeStream(spec.channelKey, spec.streamId, spec.url),
                    clearPendingRevoke = spec,
                )
            }
        }
    }

    fun setFavorite(channelKey: String, value: Boolean): IptvWriteResult =
        updateChannel(channelKey) { it.copy(favorite = value) }

    fun setNotes(channelKey: String, notes: String): IptvWriteResult =
        updateChannel(channelKey) { it.copy(notes = notes) }

    fun setLanguage(channelKey: String, language: String): IptvWriteResult =
        updateChannel(channelKey) { it.copy(language = language) }

    fun moveChannel(channelKey: String, up: Boolean): IptvWriteResult = synchronized(storageLock) {
        val current = state
        if (current.loadError != null) return@synchronized IptvWriteResult.STORAGE_ERROR
        if (current.catalog.channel(channelKey) == null) return@synchronized IptvWriteResult.NOT_FOUND
        writeLocked(current, current.catalog.moveChannel(channelKey, up))
    }

    fun recordCheck(spec: LiveStreamSpec, check: StreamCheck): IptvWriteResult = synchronized(storageLock) {
        val current = state
        if (current.loadError != null) return@synchronized IptvWriteResult.STORAGE_ERROR
        val channel = current.catalog.channel(spec.channelKey) ?: return@synchronized IptvWriteResult.NOT_FOUND
        if (channel.streams.none { it.id == spec.streamId && it.url == spec.url }) {
            return@synchronized IptvWriteResult.NOT_FOUND
        }
        val updated = current.catalog.copy(channels = current.catalog.channels.map { currentChannel ->
            if (currentChannel.key != spec.channelKey) currentChannel else currentChannel.copy(
                streams = currentChannel.streams.map { stream ->
                    if (stream.id == spec.streamId && stream.url == spec.url) {
                        stream.copy(check = check)
                    } else {
                        stream
                    }
                },
            )
        })
        // A failed availability probe must not revoke or interrupt an already approved playback.
        writeLocked(current, updated, failClosed = false)
    }

    fun mergeImported(updated: IptvCatalog, expected: IptvImportBase? = null): IptvWriteResult =
        synchronized(storageLock) {
            val current = state
            if (updated.channels.isEmpty()) return@synchronized IptvWriteResult.NOT_FOUND
            if (current.loadError != null) return@synchronized IptvWriteResult.STORAGE_ERROR
            if (expected != null && expected.entries.any { (key, channel) ->
                current.catalog.channel(key) != channel
            }) {
                return@synchronized IptvWriteResult.CONFLICT
            }
            writeLocked(current, current.catalog.mergeUpdated(updated.channels), failClosed = false)
        }

    private fun updateChannel(
        channelKey: String,
        transform: (IptvChannel) -> IptvChannel,
    ): IptvWriteResult = synchronized(storageLock) {
        val current = state
        if (current.loadError != null) return@synchronized IptvWriteResult.STORAGE_ERROR
        if (current.catalog.channel(channelKey) == null) return@synchronized IptvWriteResult.NOT_FOUND
        writeLocked(current, current.catalog.copy(channels = current.catalog.channels.map {
            if (it.key == channelKey) transform(it) else it
        }))
    }

    private fun writeLocked(
        base: IptvRuntimeState,
        updated: IptvCatalog,
        failClosed: Boolean = true,
        clearPendingRevoke: LiveStreamSpec? = null,
    ): IptvWriteResult {
        if (base.loadError != null) return IptvWriteResult.STORAGE_ERROR
        if (updated == base.catalog && clearPendingRevoke == null) return IptvWriteResult.UNCHANGED
        return try {
            store.write(updated)
            synchronized(stateLock) {
                val current = state
                val pending = if (clearPendingRevoke != null &&
                    current.revocationGenerations[clearPendingRevoke] ==
                    base.revocationGenerations[clearPendingRevoke]
                ) {
                    current.pendingRevokes - clearPendingRevoke
                } else {
                    current.pendingRevokes
                }
                state = current.copy(
                    catalog = updated.withoutPending(pending),
                    loadError = null,
                    pendingRevokes = pending,
                )
            }
            onCatalogChanged()
            IptvWriteResult.APPLIED
        } catch (error: Exception) {
            if (failClosed) {
                synchronized(stateLock) {
                    state = state.copy(
                        catalog = IptvCatalog.Empty,
                        loadError = "Каталог IPTV не сохранён (${error.javaClass.simpleName}). " +
                            "Одобрённые каналы отключены до успешного повторного чтения.",
                    )
                }
                onCatalogChanged()
            }
            IptvWriteResult.STORAGE_ERROR
        }
    }

    private fun IptvCatalog.withoutPending(pending: Set<LiveStreamSpec>): IptvCatalog {
        var effective = this
        pending.forEach { spec ->
            effective = effective.revokeStream(spec.channelKey, spec.streamId, spec.url)
        }
        return effective
    }
}

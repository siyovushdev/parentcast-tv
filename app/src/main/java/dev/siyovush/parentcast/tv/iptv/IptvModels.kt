package dev.siyovush.parentcast.tv.iptv

enum class ChannelOrigin { IPTV_ORG, OFFICIAL, MANUAL }

enum class Advertising { AD_FREE_CLAIMED, ADS_PRESENT, UNKNOWN }

enum class StreamFormat { HLS }

enum class StreamAvailability { UNCHECKED, AVAILABLE, UNAVAILABLE }

data class StreamCheck(
    val availability: StreamAvailability,
    val checkedAtMs: Long,
    val evidence: String,
) {
    init {
        require(availability != StreamAvailability.UNCHECKED)
        require(checkedAtMs > 0)
        require(evidence.isNotBlank() && evidence.length <= 500 && evidence.none(Character::isISOControl))
    }
}

data class IptvStream(
    val id: String,
    val url: String,
    val format: StreamFormat = StreamFormat.HLS,
    val approved: Boolean = false,
    val check: StreamCheck? = null,
    val nexusCheck: StreamCheck? = null,
    val label: String = "",
    val backupOrder: Int? = null,
) {
    init {
        require(ID_PATTERN.matches(id))
        require(label.length <= 100 && label.none(Character::isISOControl))
        require(backupOrder == null || backupOrder > 0)
        require(backupOrder == null || approved)
        IptvStreamUrl.requireValid(url, format)
    }

    val availability: StreamAvailability get() = check?.availability ?: StreamAvailability.UNCHECKED
}

data class IptvChannel(
    val id: String,
    val feedId: String,
    val name: String,
    val language: String,
    val origin: ChannelOrigin,
    val advertising: Advertising = Advertising.UNKNOWN,
    val description: String = "",
    val sourceUrl: String? = null,
    val logoUrl: String? = null,
    val streams: List<IptvStream> = emptyList(),
    val notes: String = "",
    val favorite: Boolean = false,
) {
    init {
        require(ID_PATTERN.matches(id))
        require(ID_PATTERN.matches(feedId))
        require(name.isNotBlank() && name.length <= 200 && name.none(Character::isISOControl))
        require(LANGUAGE_PATTERN.matches(language))
        require(description.length <= 1000 && description.none(Character::isISOControl))
        require(notes.length <= 2000 && notes.none(Character::isISOControl))
        require(streams.size <= 20)
        require(streams.map { it.id to it.url }.distinct().size == streams.size)
        val backupOrders = streams.mapNotNull { it.backupOrder }
        require(backupOrders.distinct().size == backupOrders.size)
        sourceUrl?.let { require(it.length <= 2048 && it.startsWith("https://")) }
        logoUrl?.let { require(it.length <= 2048 && it.startsWith("https://")) }
    }

    val key: String get() = "$id@$feedId"
    val russianLanguage: Boolean get() = language == "ru" || language == "rus"

    val approvedStreams: List<IptvStream> get() = streams.filter(IptvStream::approved)

    val approvedBackups: List<IptvStream> get() = approvedStreams.filter { it.backupOrder != null }
        .sortedBy { it.backupOrder }

    val childVisible: Boolean get() = approvedStreams.isNotEmpty()

    companion object {
        private val LANGUAGE_PATTERN = Regex("[a-z]{2,3}")
    }
}

private val ID_PATTERN = Regex("[A-Za-z0-9._-]{1,200}")

data class IptvCatalog(
    val channels: List<IptvChannel> = emptyList(),
) {
    init {
        require(channels.size <= 2000)
        require(channels.map(IptvChannel::key).distinct().size == channels.size)
    }

    val televisionOrder: List<IptvChannel> get() = channels.sortedByDescending(IptvChannel::russianLanguage)

    val childVisibleChannels: List<IptvChannel> get() = televisionOrder.filter(IptvChannel::childVisible)

    fun channel(key: String): IptvChannel? = channels.find { it.key == key }

    /**
     * Approves exactly the stream the parent reviewed: both the stream id and its current
     * URL must match. A stale approval (catalog updated to another URL, unknown channel or
     * stream) is rejected and changes nothing. Callers must pass the reviewed URL.
     */
    fun approveStream(key: String, streamId: String, expectedUrl: String): IptvCatalog {
        val target = channel(key)?.streams?.find { it.id == streamId && it.url == expectedUrl }
            ?: return this
        if (target.approved) return this
        return updateChannel(key) { channel ->
            channel.copy(
                streams = channel.streams.map {
                    if (it.id == streamId && it.url == expectedUrl) it.copy(approved = true) else it
                },
            )
        }
    }

    /** Revokes exactly one (id, URL) stream; other URLs sharing the id keep their approval. */
    fun revokeStream(key: String, streamId: String, expectedUrl: String): IptvCatalog =
        updateChannel(key) { channel ->
            channel.copy(
                streams = channel.streams.map {
                    if (it.id == streamId && it.url == expectedUrl) {
                        it.copy(approved = false, backupOrder = null)
                    } else {
                        it
                    }
                },
            )
        }

    fun updateNotes(key: String, notes: String): IptvCatalog =
        updateChannel(key) { it.copy(notes = notes) }

    fun updateLanguage(key: String, language: String): IptvCatalog =
        updateChannel(key) { it.copy(language = language) }

    fun setFavorite(key: String, favorite: Boolean): IptvCatalog =
        updateChannel(key) { it.copy(favorite = favorite) }

    fun moveChannel(key: String, moveUp: Boolean): IptvCatalog {
        val index = channels.indexOfFirst { it.key == key }
        if (index < 0) return this
        val channel = channels[index]
        val positions = if (moveUp) index - 1 downTo 0 else index + 1 until channels.size
        val otherIndex = positions.firstOrNull { channels[it].russianLanguage == channel.russianLanguage }
            ?: return this
        return copy(
            channels = channels.toMutableList().apply {
                this[index] = this[otherIndex]
                this[otherIndex] = channel
            },
        )
    }

    /**
     * Applies a catalog update without inheriting trust: parent choices (language, notes,
     * favorite, order) and approvals survive only while the channel key and the exact stream
     * id + URL stay unchanged. New or relocated streams come back unapproved and unchecked.
     * Approved streams missing from the update are retained after the incoming ones, so a
     * temporary catalog gap cannot destroy a parent-approved source; an update never moves
     * an approval to a different URL. Channels missing from the update are kept as well.
     */
    fun mergeUpdated(updated: List<IptvChannel>): IptvCatalog {
        val updatedByKey = updated.associateBy(IptvChannel::key)
        val merged = channels.map { existing ->
            val incoming = updatedByKey[existing.key] ?: return@map existing
            val mergedStreams = incoming.streams.map { incomingStream ->
                val previous = existing.streams.find {
                    it.id == incomingStream.id && it.url == incomingStream.url
                }
                if (previous == null) {
                    incomingStream.copy(approved = false, check = null, backupOrder = null)
                } else {
                    incomingStream.copy(
                        approved = previous.approved,
                        check = previous.check,
                        nexusCheck = incomingStream.nexusCheck ?: previous.nexusCheck,
                        backupOrder = previous.backupOrder,
                    )
                }
            }
            val retained = existing.streams.filter { previous ->
                previous.approved && incoming.streams.none {
                    it.id == previous.id && it.url == previous.url
                }
            }
            existing.copy(
                name = incoming.name,
                origin = incoming.origin,
                advertising = incoming.advertising,
                description = incoming.description,
                sourceUrl = incoming.sourceUrl,
                logoUrl = incoming.logoUrl,
                streams = mergedStreams + retained,
            )
        }
        val knownKeys = channels.map(IptvChannel::key).toSet()
        val added = updated.filter { it.key !in knownKeys }.map { incoming ->
            incoming.copy(streams = incoming.streams.map {
                it.copy(approved = false, check = null, backupOrder = null)
            })
        }
        return IptvCatalog(merged + added)
    }

    private fun updateChannel(key: String, transform: (IptvChannel) -> IptvChannel): IptvCatalog =
        copy(channels = channels.map { if (it.key == key) transform(it) else it })

    companion object {
        val Empty = IptvCatalog()
    }
}

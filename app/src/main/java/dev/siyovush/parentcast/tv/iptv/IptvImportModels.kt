package dev.siyovush.parentcast.tv.iptv

import java.security.MessageDigest
import java.util.UUID

enum class IptvImportKind { IPTV_ORG, MANUAL_URL, M3U }
enum class IptvChangeType { ADDED, UPDATED, REMOVED }

data class IptvCatalogQuery(
    val search: String = "",
    val limit: Int = 200,
    val kidsOnly: Boolean = false,
) {
    init {
        require(search.length <= 200 && !search.any(Character::isISOControl))
        require(limit in 1..(if (kidsOnly) 500 else 200))
    }

    fun matches(channel: IptvChannel): Boolean {
        if (search.isBlank()) return true
        val query = search.trim().lowercase()
        return listOf(channel.name, channel.language, channel.description, channel.notes, channel.key)
            .any { it.lowercase().contains(query) }
    }
}

data class IptvImportIssue(
    val code: String,
    val detail: String,
    val channelKey: String? = null,
) {
    init {
        require(code.length in 2..80 && code.all { it.isUpperCase() || it == '_' })
        require(detail.length in 1..500 && detail.none(Character::isISOControl))
    }
}

data class IptvCatalogChange(
    val type: IptvChangeType,
    val channelKey: String,
    val name: String,
    val details: List<String> = emptyList(),
)

data class IptvImportBatch(
    val catalog: IptvCatalog,
    val issues: List<IptvImportIssue> = emptyList(),
    val complete: Boolean = false,
)

data class IptvImportBase(
    val entries: Map<String, IptvChannel?>,
)

data class StoredImportPreview(
    val id: String,
    val kind: IptvImportKind,
    val catalog: IptvCatalog,
    val base: IptvImportBase,
    val changes: List<IptvCatalogChange>,
    val issues: List<IptvImportIssue>,
    val fingerprint: String,
    val expiresAtMs: Long,
)

class IptvImportException(val code: String, val safeDetail: String? = null) : IllegalStateException(code)

class IptvImportPreviewStore(
    private val ttlMs: Long = 600_000,
    private val maxPreviews: Int = 4,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val previews = mutableMapOf<String, StoredImportPreview>()

    @Synchronized
    fun hasAvailableSlot(): Boolean {
        purgeExpired()
        return previews.size < maxPreviews
    }

    @Synchronized
    fun put(
        kind: IptvImportKind,
        current: IptvCatalog,
        batch: IptvImportBatch,
    ): StoredImportPreview {
        purgeExpired()
        if (batch.catalog.channels.isEmpty()) throw IptvImportException("EMPTY_IMPORT")
        if (previews.size >= maxPreviews) throw IptvImportException("PREVIEW_LIMIT")
        val changes = importChanges(current, batch.catalog, batch.complete)
        val keys = batch.catalog.channels.map(IptvChannel::key).toSet()
        val base = IptvImportBase(keys.associateWith(current::channel))
        val fingerprint = fingerprint(kind, batch.catalog, changes, batch.issues)
        val preview = StoredImportPreview(
            id = UUID.randomUUID().toString(),
            kind = kind,
            catalog = batch.catalog,
            base = base,
            changes = changes,
            issues = batch.issues,
            fingerprint = fingerprint,
            expiresAtMs = clock() + ttlMs,
        )
        previews[preview.id] = preview
        return preview
    }

    @Synchronized
    fun get(id: String, fingerprint: String): StoredImportPreview {
        purgeExpired()
        val preview = previews[id] ?: throw IptvImportException("PREVIEW_EXPIRED")
        if (preview.fingerprint != fingerprint) {
            previews.remove(id)
            throw IptvImportException("PREVIEW_EXPIRED")
        }
        return preview
    }

    @Synchronized
    fun remove(id: String) {
        previews.remove(id)
    }

    @Synchronized
    fun clear(id: String? = null) {
        if (id == null) previews.clear() else previews.remove(id)
    }

    private fun purgeExpired() {
        val now = clock()
        previews.values.removeAll { now >= it.expiresAtMs }
    }
}

private fun fingerprint(
    kind: IptvImportKind,
    incoming: IptvCatalog,
    changes: List<IptvCatalogChange>,
    issues: List<IptvImportIssue>,
): String {
    val changesText = changes.joinToString("|") { "${it.type}:${it.channelKey}:${it.details.joinToString(",")}" }
    val issuesText = issues.joinToString("|") { "${it.code}:${it.channelKey}:${it.detail}" }
    val input = "${kind.name}|${IptvCatalogCodec.encode(incoming)}|$changesText|$issuesText"
    return MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        .joinToString("") { "%02x".format(it) }
}

private fun importChanges(
    current: IptvCatalog,
    incoming: IptvCatalog,
    complete: Boolean,
): List<IptvCatalogChange> {
    val changes = mutableListOf<IptvCatalogChange>()
    incoming.channels.forEach { added ->
        val previous = current.channel(added.key)
        if (previous == null) {
            changes += IptvCatalogChange(IptvChangeType.ADDED, added.key, added.name)
            return@forEach
        }
        val previousStreams = previous.streams.map { it.id to it.url }.toSet()
        val addedStreams = added.streams.map { it.id to it.url }.toSet()
        val details = mutableListOf<String>()
        val newStreams = addedStreams - previousStreams
        val removedStreams = previousStreams - addedStreams
        if (newStreams.isNotEmpty()) details += "потоков добавлено: ${newStreams.size}"
        if (removedStreams.isNotEmpty()) {
            val approvedRemoved = previous.streams.filter { (it.id to it.url) in removedStreams && it.approved }
            if (approvedRemoved.isNotEmpty()) {
                details += "одобренные потоки сохранены"
            } else {
                details += "потоков исчезло: ${removedStreams.size}"
            }
        }
        if (previous.copy(streams = emptyList()) != added.copy(streams = emptyList())) {
            details += "изменились метаданные"
        }
        if (details.isNotEmpty()) {
            changes += IptvCatalogChange(IptvChangeType.UPDATED, added.key, added.name, details)
        }
    }
    if (complete) {
        current.channels.forEach { previous ->
            if (previous.approvedStreams.isEmpty() && incoming.channel(previous.key) == null) {
                changes += IptvCatalogChange(IptvChangeType.REMOVED, previous.key, previous.name)
            }
        }
    }
    return changes
}

fun IptvCatalog.onlyStreams(specs: Collection<LiveStreamSpec>?): IptvCatalog {
    if (specs == null) return this
    val selected = specs.toSet()
    return IptvCatalog(channels.mapNotNull { channel ->
        val streams = channel.streams.filter { stream ->
            selected.any { it.channelKey == channel.key && it.streamId == stream.id && it.url == stream.url }
        }
        if (streams.isEmpty()) null else channel.copy(streams = streams)
    })
}

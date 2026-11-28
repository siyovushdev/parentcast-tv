package dev.siyovush.parentcast.tv.iptv

import org.json.JSONObject

class NexusMetadataAdapter(
    private val transport: IptvImportTransport,
    private val maxDetailRequests: Int = 8,
) {
    fun enrich(batch: IptvImportBatch, approved: List<LiveStreamSpec>): IptvImportBatch {
        val candidates = approved.mapNotNull { spec ->
            val channel = batch.catalog.channel(spec.channelKey)
                ?.takeIf { it.origin == ChannelOrigin.IPTV_ORG } ?: return@mapNotNull null
            val stream = channel.streams.find { it.id == spec.streamId && it.url == spec.url }
                ?: return@mapNotNull null
            NexusCandidate(channel, stream, spec)
        }.distinctBy { it.spec.channelKey + "|" + it.spec.url }
        if (candidates.isEmpty()) return batch
        val issues = ImportIssues(batch.issues)
        val manifest = try {
            JSONObject(transport.getText(MANIFEST_URL, MAX_MANIFEST_BYTES)).also {
                if (it.optString("name") != "IPTV Nexus") throw IptvImportException("NEXUS_MANIFEST_INVALID")
            }
        } catch (_: Exception) {
            issues.add("NEXUS_UNAVAILABLE", null, "Дополнительные данные Nexus недоступны; основной каталог сохранён")
            return batch.copy(issues = issues.items)
        }
        val detailTemplate = try {
            manifest.getJSONObject("endpoints").getString("channel_detail")
        } catch (_: Exception) {
            issues.add("NEXUS_UNAVAILABLE", null, "Схема Nexus не поддерживается; основной каталог сохранён")
            return batch.copy(issues = issues.items)
        }
        val replacements = mutableMapOf<String, IptvStream>()
        candidates.take(maxDetailRequests).forEach { candidate ->
            val spec = candidate.spec
            try {
                val channelId = candidate.channel.id
                val detail = JSONObject(transport.getText(
                    detailTemplate.replace("{id}", channelId),
                    MAX_DETAIL_BYTES,
                ))
                val health = detail.optJSONArray("streams")?.let { streams ->
                    (0 until streams.length()).mapNotNull { index ->
                        val stream = streams.optJSONObject(index)
                        if (stream?.optString("url") == spec.url &&
                            stream.optString("feed") == candidate.channel.feedId &&
                            stream.optString("channel").ifBlank { channelId } == channelId
                        ) stream.optJSONObject("health") else null
                    }.firstOrNull()
                }
                if (health == null) {
                    issues.add("NEXUS_NO_MATCH", spec.channelKey, "Nexus не подтверждает точный channel+feed+URL; поток не заменён")
                    return@forEach
                }
                val status = health.optString("status", "unknown")
                val check = StreamCheck(
                    availability = if (status == "online") StreamAvailability.AVAILABLE else StreamAvailability.UNAVAILABLE,
                    checkedAtMs = System.currentTimeMillis(),
                    evidence = "Nexus CI: $status; score=${health.optDouble("score", 0.0)}; " +
                        "uptime=${health.optDouble("uptime", 0.0)}%; checked_at=${health.optString("checked_at")}. " +
                        "Домашняя доступность и воспроизведение не подтверждены.",
                )
                replacements[spec.channelKey + "|" + spec.streamId + "|" + spec.url] =
                    candidate.stream.copy(nexusCheck = check)
            } catch (_: Exception) {
                issues.add("NEXUS_UNAVAILABLE", spec.channelKey, "Nexus не ответил или вернул неверные данные; основной кандидат сохранён")
            }
        }
        if (candidates.size > maxDetailRequests) {
            issues.add("NEXUS_LIMIT", null, "Nexus обогащены только первые $maxDetailRequests совпавших одобренных потоков")
        }
        val channels = batch.catalog.channels.map { channel ->
            channel.copy(streams = channel.streams.map { stream ->
                replacements[channel.key + "|" + stream.id + "|" + stream.url] ?: stream
            })
        }
        return batch.copy(catalog = IptvCatalog(channels), issues = issues.items)
    }

    private data class NexusCandidate(
        val channel: IptvChannel,
        val stream: IptvStream,
        val spec: LiveStreamSpec,
    )

    companion object {
        const val MANIFEST_URL = "https://dearbulut.github.io/iptv/api/v1/index.json"
        private const val MAX_MANIFEST_BYTES = 256 * 1024
        private const val MAX_DETAIL_BYTES = 2 * 1024 * 1024
    }
}

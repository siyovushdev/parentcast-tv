package dev.siyovush.parentcast.tv.web

import dev.siyovush.parentcast.tv.iptv.IptvRuntime
import dev.siyovush.parentcast.tv.iptv.IptvWriteResult
import dev.siyovush.parentcast.tv.iptv.LiveCheckOutcome
import dev.siyovush.parentcast.tv.iptv.LiveConnectivityChecker
import dev.siyovush.parentcast.tv.iptv.LiveStreamSpec
import dev.siyovush.parentcast.tv.iptv.StreamAvailability
import dev.siyovush.parentcast.tv.iptv.StreamCheck
import dev.siyovush.parentcast.tv.playback.CoordinatorSnapshot
import dev.siyovush.parentcast.tv.playback.PlaybackCoordinator
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal class IptvApi(
    private val runtime: IptvRuntime,
    private val coordinator: PlaybackCoordinator,
    private val dispatcher: CallDispatcher,
    private val checker: (LiveStreamSpec) -> LiveCheckOutcome = { spec ->
        LiveConnectivityChecker().check(spec)
    },
    private val epg: dev.siyovush.parentcast.tv.iptv.IptvEpgManager? = null,
) {
    private val checkInFlight = AtomicBoolean(false)

    init {
        coordinator.setLiveRevocationSource(runtime::revocationGeneration)
        coordinator.setLiveBackupSource(runtime::approvedBackups)
        runtime.onLiveRevoked = { spec, generation ->
            dispatcher.post { coordinator.onLiveRevoked(spec, generation) }
        }
    }

    fun catalog(): Pair<Int, String> = 200 to catalogBody()

    fun reloadCatalog(): Pair<Int, String> {
        runtime.reload()
        return 200 to catalogBody()
    }

    fun epgRefresh(): Pair<Int, String> {
        val manager = epg ?: return 404 to error("NOT_FOUND")
        manager.refresh(runtime.catalog.childVisibleChannels.map { it.key }.toSet())
        return 200 to catalogBody()
    }

    fun approve(json: JSONObject): Pair<Int, String> = withSpec(json) { spec ->
        mutationResult(runtime.approve(spec))
    }

    fun approveSelected(json: JSONObject): Pair<Int, String> {
        val specs = try {
            val entries = json.getJSONArray("streams")
            require(entries.length() in 1..100)
            List(entries.length()) { index ->
                val entry = entries.getJSONObject(index)
                LiveStreamSpec(entry.get("channelKey") as String, entry.get("streamId") as String, entry.get("url") as String)
            }.toSet().also { require(it.size == entries.length()) }
        } catch (_: Exception) {
            return badRequest()
        }
        return mutationResult(runtime.approveAll(specs)) {
            JSONObject().put("approved", specs.count(runtime::isApproved)).toString()
        }
    }

    fun revoke(json: JSONObject): Pair<Int, String> = withSpec(json) { spec ->
        mutationResult(runtime.revoke(spec))
    }

    fun backup(json: JSONObject): Pair<Int, String> = withSpec(json) { spec ->
        val raw = json.opt("order") as? Number ?: return@withSpec badRequest()
        val order = raw.toInt()
        if (order !in 0..20 || raw.toDouble() != order.toDouble()) return@withSpec badRequest()
        mutationResult(runtime.setBackup(spec, order.takeIf { it > 0 }))
    }

    fun favorite(json: JSONObject): Pair<Int, String> {
        val key = json.optString("channelKey")
        val value = json.opt("value") as? Boolean ?: return badRequest()
        return mutationResult(runtime.setFavorite(key, value))
    }

    fun notes(json: JSONObject): Pair<Int, String> = try {
        mutationResult(runtime.setNotes(json.optString("channelKey"), json.optString("notes")))
    } catch (_: Exception) {
        badRequest()
    }

    fun language(json: JSONObject): Pair<Int, String> = try {
        mutationResult(runtime.setLanguage(json.optString("channelKey"), json.optString("language")))
    } catch (_: Exception) {
        badRequest()
    }

    fun move(json: JSONObject): Pair<Int, String> {
        val direction = json.optString("direction")
        if (direction !in setOf("UP", "DOWN")) return badRequest()
        return mutationResult(runtime.moveChannel(json.optString("channelKey"), direction == "UP"))
    }

    fun play(json: JSONObject): Pair<Int, String> = withSpec(json) { spec ->
        if (dispatcher.call { coordinator.playLive(spec) }) {
            200 to catalogBody()
        } else {
            409 to error("LIVE_START_REJECTED")
        }
    }

    fun returnToVideo(): Pair<Int, String> {
        dispatcher.call { coordinator.stopLive() }
        return 200 to catalogBody()
    }

    fun check(json: JSONObject): Pair<Int, String> = withSpec(json) { spec ->
        if (!checkInFlight.compareAndSet(false, true)) {
            return@withSpec 409 to error("CHECK_IN_PROGRESS")
        }
        try {
            val outcome = try {
                checker(spec)
            } catch (_: Exception) {
                LiveCheckOutcome(
                    StreamAvailability.UNAVAILABLE,
                    "Проверка не выполнилась. Плеер и программа не изменены.",
                )
            }
            val result = runtime.recordCheck(
                spec,
                StreamCheck(outcome.availability, System.currentTimeMillis(), outcome.evidence),
            )
            mutationResult(result)
        } finally {
            checkInFlight.set(false)
        }
    }

    private inline fun withSpec(json: JSONObject, action: (LiveStreamSpec) -> Pair<Int, String>): Pair<Int, String> {
        val spec = try {
            LiveStreamSpec(json.getString("channelKey"), json.getString("streamId"), json.getString("url"))
        } catch (_: Exception) {
            return badRequest()
        }
        return try {
            action(spec)
        } catch (_: Exception) {
            503 to error("COMMAND_STORAGE_ERROR")
        }
    }

    private fun mutationResult(result: IptvWriteResult, successBody: () -> String = ::catalogBody): Pair<Int, String> = when (result) {
        IptvWriteResult.APPLIED, IptvWriteResult.UNCHANGED -> 200 to successBody()
        IptvWriteResult.NOT_FOUND -> 404 to error("STREAM_OR_CHANNEL_NOT_FOUND")
        IptvWriteResult.STORAGE_ERROR -> 503 to error("CATALOG_STORAGE_ERROR")
        IptvWriteResult.CONFLICT -> 409 to error("CATALOG_CONFLICT")
    }

    private fun catalogBody(): String = dispatcher.call {
        val channels = JSONArray()
        runtime.catalog.televisionOrder.forEach { channel ->
            channels.put(iptvChannelJson(channel, epg?.channelJson(channel.key)))
        }
        JSONObject()
            .put("channels", channels)
            .put("live", liveStateJson(coordinator.currentSnapshot()))
            .put("loadError", runtime.loadError ?: JSONObject.NULL)
            .put("epgRefresh", epg?.statusJson() ?: JSONObject.NULL)
            .toString()
    }

    private fun badRequest(): Pair<Int, String> = 400 to error("BAD_REQUEST")
    private fun error(code: String): String = JSONObject().put("error", code).toString()
}

internal fun iptvChannelJson(
    channel: dev.siyovush.parentcast.tv.iptv.IptvChannel,
    epg: JSONObject? = null,
): JSONObject = JSONObject()
    .put("epg", epg ?: JSONObject.NULL)
    .put("key", channel.key)
    .put("id", channel.id)
    .put("feedId", channel.feedId)
    .put("name", channel.name)
    .put("language", channel.language)
    .put("origin", channel.origin.name)
    .put("advertising", channel.advertising.name)
    .put("description", channel.description)
    .put("sourceUrl", channel.sourceUrl ?: JSONObject.NULL)
    .put("logoUrl", channel.logoUrl ?: JSONObject.NULL)
    .put("notes", channel.notes)
    .put("favorite", channel.favorite)
    .put("streams", JSONArray().apply {
        channel.streams.forEach { stream ->
            put(JSONObject()
                .put("id", stream.id)
                .put("url", stream.url)
                .put("format", stream.format.name)
                .put("label", stream.label)
                .put("approved", stream.approved)
                .put("backupOrder", stream.backupOrder ?: JSONObject.NULL)
                .put("availability", stream.availability.name)
                .put("check", stream.check?.let { check ->
                    JSONObject()
                        .put("availability", check.availability.name)
                        .put("checkedAtMs", check.checkedAtMs)
                        .put("evidence", check.evidence)
                } ?: JSONObject.NULL)
                .put("nexusCheck", stream.nexusCheck?.let { check ->
                    JSONObject()
                        .put("availability", check.availability.name)
                        .put("checkedAtMs", check.checkedAtMs)
                        .put("evidence", check.evidence)
                } ?: JSONObject.NULL))
        }
    })

internal fun liveStateJson(snapshot: CoordinatorSnapshot): Any {
    val live = snapshot.live ?: return JSONObject.NULL
    return JSONObject()
        .put("channelKey", live.spec.channelKey)
        .put("streamId", live.spec.streamId)
        .put("url", live.spec.url)
        .put("intent", live.intent.name)
        .put("status", snapshot.status.name)
        .put("diagnostics", snapshot.diagnostics)
        .put("error", snapshot.error?.let { error ->
            JSONObject().put("kind", error.kind.name).put("diagnostic", error.diagnostic)
        } ?: JSONObject.NULL)
}

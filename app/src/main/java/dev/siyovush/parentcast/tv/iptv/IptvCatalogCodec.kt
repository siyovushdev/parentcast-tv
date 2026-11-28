package dev.siyovush.parentcast.tv.iptv

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

object IptvCatalogCodec {
    private const val VERSION = 2

    fun encode(catalog: IptvCatalog): String = JSONObject()
        .put("version", VERSION)
        .put("channels", JSONArray().apply { catalog.channels.forEach { put(channel(it)) } })
        .toString()

    fun decode(serialized: String): IptvCatalog {
        val root = JSONObject(serialized)
        if (root.getInt("version") !in 1..VERSION) {
            throw JSONException("Unsupported IPTV catalog snapshot version")
        }
        val serializedChannels = root.getJSONArray("channels")
        return IptvCatalog(
            List(serializedChannels.length()) { readChannel(serializedChannels.getJSONObject(it)) },
        )
    }

    private fun channel(channel: IptvChannel): JSONObject = JSONObject()
        .put("id", channel.id)
        .put("feedId", channel.feedId)
        .put("name", channel.name)
        .put("language", channel.language)
        .put("origin", channel.origin.name)
        .put("advertising", channel.advertising.name)
        .put("description", channel.description)
        .put("sourceUrl", channel.sourceUrl ?: JSONObject.NULL)
        .put("logoUrl", channel.logoUrl ?: JSONObject.NULL)
        .put("streams", JSONArray().apply { channel.streams.forEach { put(stream(it)) } })
        .put("notes", channel.notes)
        .put("favorite", channel.favorite)

    private fun stream(stream: IptvStream): JSONObject = JSONObject()
        .put("id", stream.id)
        .put("url", stream.url)
        .put("format", stream.format.name)
        .put("approved", stream.approved)
        .put("label", stream.label)
        .put("backupOrder", stream.backupOrder ?: JSONObject.NULL)
        .put("check", stream.check?.let { check(it) } ?: JSONObject.NULL)
        .put("nexusCheck", stream.nexusCheck?.let { check(it) } ?: JSONObject.NULL)

    private fun check(check: StreamCheck): JSONObject = JSONObject()
        .put("availability", check.availability.name)
        .put("checkedAtMs", check.checkedAtMs)
        .put("evidence", check.evidence)

    private fun readChannel(serialized: JSONObject): IptvChannel = IptvChannel(
        id = serialized.getString("id"),
        feedId = serialized.optString("feedId", "main"),
        name = serialized.getString("name"),
        language = serialized.optString("language", "und"),
        origin = readEnum(serialized, "origin", ChannelOrigin.MANUAL),
        advertising = readEnum(serialized, "advertising", Advertising.UNKNOWN),
        description = serialized.optString("description", ""),
        sourceUrl = serialized.optString("sourceUrl").takeUnless { it.isBlank() || it == "null" },
        logoUrl = serialized.optString("logoUrl").takeUnless { it.isBlank() || it == "null" },
        streams = readStreams(serialized),
        notes = serialized.optString("notes", ""),
        favorite = serialized.optBoolean("favorite", false),
    )

    private fun readStreams(serialized: JSONObject): List<IptvStream> {
        if (!serialized.has("streams") || serialized.isNull("streams")) return emptyList()
        val streams = serialized.optJSONArray("streams")
            ?: throw JSONException("IPTV channel streams must be a JSON array")
        return List(streams.length()) { readStream(streams.getJSONObject(it)) }
    }

    private fun readStream(serialized: JSONObject): IptvStream = IptvStream(
        id = serialized.getString("id"),
        url = serialized.getString("url"),
        format = readEnum(serialized, "format", StreamFormat.HLS),
        approved = serialized.optBoolean("approved", false),
        check = serialized.optJSONObject("check")?.let { readCheck(it) },
        nexusCheck = serialized.optJSONObject("nexusCheck")?.let { readCheck(it) },
        label = serialized.optString("label", ""),
        backupOrder = if (serialized.has("backupOrder") && !serialized.isNull("backupOrder")) {
            serialized.getInt("backupOrder")
        } else {
            null
        },
    )

    private fun readCheck(serialized: JSONObject): StreamCheck = StreamCheck(
        availability = readEnum(serialized, "availability", StreamAvailability.UNCHECKED),
        checkedAtMs = serialized.getLong("checkedAtMs"),
        evidence = serialized.getString("evidence"),
    )

    private inline fun <reified T : Enum<T>> readEnum(serialized: JSONObject, key: String, default: T): T {
        val raw = serialized.optString(key)
        if (raw.isBlank() || raw == "null") return default
        return enumValueOf<T>(raw)
    }
}

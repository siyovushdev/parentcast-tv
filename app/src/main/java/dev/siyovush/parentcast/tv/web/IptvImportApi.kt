package dev.siyovush.parentcast.tv.web

import dev.siyovush.parentcast.tv.iptv.IptvCatalogQuery
import dev.siyovush.parentcast.tv.iptv.IptvImportBatch
import dev.siyovush.parentcast.tv.iptv.IptvImportException
import dev.siyovush.parentcast.tv.iptv.IptvImportKind
import dev.siyovush.parentcast.tv.iptv.IptvImportPreviewStore
import dev.siyovush.parentcast.tv.iptv.IptvRuntime
import dev.siyovush.parentcast.tv.iptv.IptvWriteResult
import dev.siyovush.parentcast.tv.iptv.LiveStreamSpec
import dev.siyovush.parentcast.tv.iptv.StoredImportPreview
import dev.siyovush.parentcast.tv.iptv.onlyStreams
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal class IptvImportApi(
    private val runtime: IptvRuntime,
    private val dispatcher: CallDispatcher,
    private val orgSource: (IptvCatalogQuery, List<LiveStreamSpec>) -> IptvImportBatch,
    private val manualSource: (String, String, String) -> IptvImportBatch,
    private val m3uSource: (String?, String?, IptvCatalogQuery) -> IptvImportBatch,
    private val previews: IptvImportPreviewStore = IptvImportPreviewStore(),
) {
    private val importInFlight = AtomicBoolean(false)

    fun orgPreview(json: JSONObject): Pair<Int, String> = previewCall {
        val kidsOnly = if (json.has("kidsOnly")) json.get("kidsOnly") as? Boolean
            ?: throw IllegalArgumentException("kidsOnly") else false
        val query = IptvCatalogQuery(json.optString("query"), json.optInt("limit", if (kidsOnly) 500 else 200), kidsOnly)
        val approved = dispatcher.call {
            runtime.catalog.channels.flatMap { channel ->
                channel.approvedStreams.map { LiveStreamSpec(channel.key, it.id, it.url) }
            }
        }
        val batch = orgSource(query, approved)
        val current = dispatcher.call { runtime.catalog }
        val additions = if (kidsOnly) {
            val channels = batch.catalog.channels.filter { current.channel(it.key) == null }
            if (channels.isEmpty() && batch.catalog.channels.isNotEmpty()) throw IptvImportException("NO_NEW_CHANNELS")
            batch.copy(catalog = batch.catalog.copy(channels = channels))
        } else batch
        previews.put(IptvImportKind.IPTV_ORG, current, additions)
    }

    fun manualPreview(json: JSONObject): Pair<Int, String> = previewCall {
        val batch = manualSource(
            json.optString("name").trim().ifBlank { "Ручной канал" },
            json.optString("language", "und"),
            json.optString("url"),
        )
        val current = dispatcher.call { runtime.catalog }
        previews.put(IptvImportKind.MANUAL_URL, current, batch)
    }

    fun m3uPreview(json: JSONObject): Pair<Int, String> = previewCall {
        val text = json.optString("text").takeIf { it.isNotBlank() }
        val url = json.optString("url").takeIf { it.isNotBlank() }
        if (text != null && url != null) throw IptvImportException("MULTIPLE_SOURCES")
        if (text == null && url == null) throw IptvImportException("EMPTY_IMPORT")
        url?.let { dev.siyovush.parentcast.tv.iptv.LiveHttpGuard.requireSecureUrl(it.toHttpUrl()) }
        val query = IptvCatalogQuery(json.optString("query"), json.optInt("limit", 200))
        val batch = m3uSource(text, url, query)
        val current = dispatcher.call { runtime.catalog }
        previews.put(IptvImportKind.M3U, current, batch)
    }

    fun apply(json: JSONObject): Pair<Int, String> = try {
        val preview = previews.get(json.getString("previewId"), json.getString("fingerprint"))
        val selected = if (json.has("selected")) readSelection(json.getJSONArray("selected")) else null
        if (preview.kind == IptvImportKind.M3U && selected == null) {
            throw IptvImportException("SELECTION_REQUIRED")
        }
        val catalog = preview.catalog.onlyStreams(selected)
        if (catalog.channels.isEmpty()) throw IptvImportException("SELECTION_REQUIRED")
        when (runtime.mergeImported(catalog, preview.base)) {
            IptvWriteResult.APPLIED, IptvWriteResult.UNCHANGED -> {
                previews.remove(preview.id)
                200 to JSONObject().put("applied", true).put("previewId", preview.id).toString()
            }
            IptvWriteResult.NOT_FOUND -> 404 to error("STREAM_OR_CHANNEL_NOT_FOUND")
            IptvWriteResult.STORAGE_ERROR -> 503 to error("CATALOG_STORAGE_ERROR")
            IptvWriteResult.CONFLICT -> 409 to error("PREVIEW_OUTDATED")
        }
    } catch (error: IptvImportException) {
        400 to error(error.code)
    } catch (_: Exception) {
        badRequest()
    }

    fun cancel(json: JSONObject): Pair<Int, String> {
        previews.clear(json.optString("previewId").takeIf { it.isNotBlank() })
        return 200 to JSONObject().put("cancelled", true).toString()
    }

    fun replay(receipt: JSONObject): Pair<Int, String> = try {
        val preview = previews.get(receipt.getString("previewId"), receipt.getString("fingerprint"))
        200 to previewJson(preview)
    } catch (_: Exception) {
        409 to error("PREVIEW_EXPIRED")
    }

    private fun previewCall(action: () -> StoredImportPreview): Pair<Int, String> {
        if (!importInFlight.compareAndSet(false, true)) return 409 to error("IMPORT_IN_PROGRESS")
        return try {
            if (!previews.hasAvailableSlot()) return 409 to error("PREVIEW_LIMIT")
            val preview = action()
            200 to previewJson(preview)
        } catch (error: IptvImportException) {
            if (error.code == "PREVIEW_LIMIT") 409 to error(error.code) else 400 to error(error.code)
        } catch (_: Exception) {
            badRequest()
        } finally {
            importInFlight.set(false)
        }
    }

    private fun previewJson(preview: StoredImportPreview): String = JSONObject()
        .put("previewId", preview.id)
        .put("kind", preview.kind.name)
        .put("fingerprint", preview.fingerprint)
        .put("expiresAtMs", preview.expiresAtMs)
        .put("channels", JSONArray().apply {
            preview.catalog.channels.forEach { put(iptvChannelJson(it)) }
        })
        .put("changes", JSONArray().apply {
            preview.changes.forEach { change ->
                put(JSONObject()
                    .put("type", change.type.name)
                    .put("channelKey", change.channelKey)
                    .put("name", change.name)
                    .put("details", JSONArray(change.details)))
            }
        })
        .put("issues", JSONArray().apply {
            preview.issues.forEach { issue ->
                put(JSONObject()
                    .put("code", issue.code)
                    .put("channelKey", issue.channelKey ?: JSONObject.NULL)
                    .put("detail", issue.detail))
            }
        })
        .toString()

    private fun readSelection(array: JSONArray): List<LiveStreamSpec> = try {
        if (array.length() > 4_000) throw IptvImportException("SELECTION_INVALID")
        List(array.length()) { index ->
            val item = array.getJSONObject(index)
            LiveStreamSpec(item.getString("channelKey"), item.getString("streamId"), item.getString("url"))
        }
    } catch (error: IptvImportException) {
        throw error
    } catch (_: Exception) {
        throw IptvImportException("SELECTION_INVALID")
    }

    private fun badRequest(): Pair<Int, String> = 400 to error("BAD_REQUEST")
    private fun error(code: String): String = JSONObject().put("error", code).toString()
}

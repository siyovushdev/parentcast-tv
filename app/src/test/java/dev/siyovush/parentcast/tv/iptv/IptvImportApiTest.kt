package dev.siyovush.parentcast.tv.iptv

import dev.siyovush.parentcast.tv.web.CallDispatcher
import dev.siyovush.parentcast.tv.web.IptvImportApi
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class IptvImportApiTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()
    private val approvedSpec = LiveStreamSpec("channelA@SD", "old", "https://cdn.example/old.m3u8")
    private val manualUrl = "https://cdn.example/manual.m3u8"

    @Test
    fun manualPreviewApplyAddsUnapprovedCandidateAndPreservesParentData() {
        val f = fixture()
        val preview = f.api.manualPreview(JSONObject()
            .put("name", "Manual")
            .put("language", "eng")
            .put("url", manualUrl))

        assertEquals(200, preview.first)
        val body = JSONObject(preview.second)
        val apply = f.api.apply(JSONObject()
            .put("previewId", body.getString("previewId"))
            .put("fingerprint", body.getString("fingerprint")))

        assertEquals(200, apply.first)
        f.runtime.reload()
        val manual = f.runtime.catalog.channels.single { it.name == "Manual" }
        assertFalse(manual.streams.single().approved)
        val previous = f.runtime.catalog.channel(approvedSpec.channelKey)!!
        assertTrue(previous.streams.single { it.url == approvedSpec.url }.approved)
        assertEquals("ara", previous.language)
        assertEquals("parent notes", previous.notes)
        assertTrue(previous.favorite)
    }

    @Test
    fun m3uRequiresExplicitSelectionAndRejectsReusedPreview() {
        val f = fixture()
        val preview = f.api.m3uPreview(JSONObject().put("text", """
            #EXTM3U
            #EXTINF:-1 tvg-id="ChannelA",Alpha
            https://cdn.example/a.m3u8
            #EXTINF:-1 tvg-id="ChannelB",Beta
            https://cdn.example/b.m3u8
        """.trimIndent()))
        assertEquals(200, preview.first)
        val body = JSONObject(preview.second)
        assertEquals(400, f.api.apply(JSONObject()
            .put("previewId", body.getString("previewId"))
            .put("fingerprint", body.getString("fingerprint"))).first)
        val channel = body.getJSONArray("channels").getJSONObject(1)
        val unselectedKey = body.getJSONArray("channels").getJSONObject(0).getString("key")
        val stream = channel.getJSONArray("streams").getJSONObject(0)
        val selected = JSONObject()
            .put("channelKey", channel.getString("key"))
            .put("streamId", stream.getString("id"))
            .put("url", stream.getString("url"))
        val apply = f.api.apply(JSONObject()
            .put("previewId", body.getString("previewId"))
            .put("fingerprint", body.getString("fingerprint"))
            .put("selected", org.json.JSONArray().put(selected)))

        assertEquals(200, apply.first)
        assertTrue(f.runtime.catalog.channel(channel.getString("key")) != null)
        assertTrue(f.runtime.catalog.channel(unselectedKey) == null)
        assertFalse(f.runtime.catalog.channel(channel.getString("key"))!!.streams.single { it.url == stream.getString("url") }.approved)
        assertEquals(400, f.api.apply(JSONObject()
            .put("previewId", body.getString("previewId"))
            .put("fingerprint", body.getString("fingerprint"))).first)
    }

    @Test
    fun initiallyAbsentM3uKeyCannotBeRolledBackByOlderPreview() {
        val f = fixture()
        fun preview(name: String, url: String) = JSONObject(f.api.m3uPreview(JSONObject().put("text", """
            #EXTM3U
            #EXTINF:-1 tvg-id="same",$name
            $url
        """.trimIndent())).second)
        fun apply(preview: JSONObject): Pair<Int, String> {
            val channel = preview.getJSONArray("channels").getJSONObject(0)
            val stream = channel.getJSONArray("streams").getJSONObject(0)
            val selection = JSONObject().put("channelKey", channel.getString("key"))
                .put("streamId", stream.getString("id")).put("url", stream.getString("url"))
            return f.api.apply(JSONObject().put("previewId", preview.getString("previewId"))
                .put("fingerprint", preview.getString("fingerprint"))
                .put("selected", org.json.JSONArray().put(selection)))
        }
        val older = preview("Old", "https://cdn.example/old.m3u8")
        val newer = preview("New", "https://cdn.example/new.m3u8")
        assertEquals(200, apply(newer).first)
        assertEquals(409, apply(older).first)
        val current = f.runtime.catalog.channel("same@main")!!
        assertEquals("New", current.name)
        assertEquals("https://cdn.example/new.m3u8", current.streams.single().url)
        assertFalse(current.streams.single().approved)
    }

    @Test
    fun staleFingerprintAndExpiredPreviewAreRejected() {
        val f = fixture()
        val preview = f.api.manualPreview(JSONObject().put("name", "Manual").put("url", manualUrl))
        val body = JSONObject(preview.second)
        val response = f.api.apply(JSONObject()
            .put("previewId", body.getString("previewId"))
            .put("fingerprint", "wrong"))

        assertEquals(400, response.first)
        assertTrue(response.second.contains("PREVIEW_EXPIRED"))
    }

    @Test
    fun previewStoreExpiresAfterTtl() {
        var now = 1_000L
        val store = IptvImportPreviewStore(ttlMs = 10, clock = { now })
        val preview = store.put(
            IptvImportKind.MANUAL_URL,
            IptvCatalog.Empty,
            IptvImportBatch(IptvCatalog(listOf(channel("manual", false)))),
        )
        now += 11
        val error = org.junit.Assert.assertThrows(IptvImportException::class.java) {
            store.get(preview.id, preview.fingerprint)
        }
        assertEquals("PREVIEW_EXPIRED", error.code)
    }

    @Test
    fun failedImportPreservesKnownCatalogAndCanBeRetried() {
        val initial = IptvCatalog(listOf(channel("channelA", true)))
        val store = ImportFailStore(initial)
        val runtime = IptvRuntime(temporaryFolder.newFile("iptv.json"), store)
        val api = api(runtime)
        val preview = api.manualPreview(JSONObject().put("name", "Manual").put("url", manualUrl))
        val body = JSONObject(preview.second)
        val apply = JSONObject()
            .put("previewId", body.getString("previewId"))
            .put("fingerprint", body.getString("fingerprint"))
        store.failWrites = true

        assertEquals(503, api.apply(apply).first)
        assertEquals(initial, store.read())
        assertEquals(initial, runtime.catalog)
        assertTrue(runtime.isApproved(approvedSpec))
        store.failWrites = false
        assertEquals(200, api.apply(apply).first)
        assertTrue(store.read().approvedStream(approvedSpec) != null)
        assertTrue(store.read().channels.any { it.name == "Manual" })
    }

    private fun fixture(): ImportFixture {
        val file = temporaryFolder.newFile("iptv.json")
        AtomicIptvCatalogStore(file).write(IptvCatalog(listOf(channel("channelA", true))))
        val runtime = IptvRuntime(file)
        return ImportFixture(runtime, api(runtime))
    }

    private fun api(runtime: IptvRuntime): IptvImportApi {
        val dispatcher = object : CallDispatcher {
            override fun <T> call(block: () -> T): T = block()
        }
        val m3u = M3uCatalogAdapter(IptvImportTransport(OkHttpClient()))
        return IptvImportApi(
            runtime,
            dispatcher,
            orgSource = { _, _ -> IptvImportBatch(IptvCatalog(listOf(channel("external", false)))) },
            manualSource = { name, language, url -> m3u.manual(name, language, url) },
            m3uSource = { text, _, query -> m3u.parse(requireNotNull(text), query) },
        )
    }

    private fun channel(id: String, approved: Boolean): IptvChannel {
        val stream = IptvStream("old", approvedSpec.url, approved = approved)
        return IptvChannel(
            id = id, feedId = "SD", name = id, language = if (approved) "ara" else "eng",
            origin = ChannelOrigin.OFFICIAL,
            notes = if (approved) "parent notes" else "",
            favorite = approved,
            streams = listOf(stream),
        )
    }
}

private data class ImportFixture(val runtime: IptvRuntime, val api: IptvImportApi)

private class ImportFailStore(var catalog: IptvCatalog) : IptvCatalogStore {
    var failWrites = false
    override fun read(): IptvCatalog = catalog
    override fun write(catalog: IptvCatalog) {
        if (failWrites) throw IOException("synthetic import write failure")
        this.catalog = catalog
    }
}

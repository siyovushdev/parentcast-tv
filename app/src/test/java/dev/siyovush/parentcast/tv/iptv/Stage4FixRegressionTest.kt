package dev.siyovush.parentcast.tv.iptv

import dev.siyovush.parentcast.tv.web.CallDispatcher
import dev.siyovush.parentcast.tv.web.IptvImportApi
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream

class Stage4FixRegressionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val oldUrl = "https://cdn.example/old.m3u8"
    private val newUrl = "https://cdn.example/new.m3u8"
    private val dispatcher = object : CallDispatcher {
        override fun <T> call(block: () -> T): T = block()
    }

    @Test fun approvedManualCoexistsWithOrgPreviewWithoutNexusLookup() {
        val manual = channel("manual", "Manual", oldUrl, approved = true, origin = ChannelOrigin.MANUAL)
        val runtime = IptvRuntime(temporary.newFile(), MemoryStore(IptvCatalog(listOf(manual))))
        val requested = mutableListOf<String>()
        val transport = transport { url ->
            requested += url
            when (url) {
                IptvOrgCatalogAdapter.CHANNELS_URL -> 200 to """[{"id":"a","name":"A","closed":null}]"""
                IptvOrgCatalogAdapter.FEEDS_URL -> 200 to """[{"channel":"a","id":"SD","languages":["eng"]}]"""
                IptvOrgCatalogAdapter.STREAMS_URL -> 200 to """[{"channel":"a","feed":"SD","url":"$newUrl"}]"""
                IptvOrgCatalogAdapter.LOGOS_URL -> 200 to "[]"
                else -> error("Manual channel must not query Nexus: $url")
            }
        }
        val org = IptvOrgCatalogAdapter(transport, NexusMetadataAdapter(transport))
        val m3u = M3uCatalogAdapter(transport)
        val api = IptvImportApi(runtime, dispatcher, org::fetch, m3u::manual,
            { text, _, query -> m3u.parse(requireNotNull(text), query) })
        val response = api.orgPreview(JSONObject().put("query", "A"))
        assertEquals(200, response.first)
        assertEquals(listOf("a@SD"), JSONObject(response.second).getJSONArray("channels").let {
            List(it.length()) { index -> it.getJSONObject(index).getString("key") }
        })
        assertEquals(4, requested.size)
    }

    @Test fun nexusFailureKeepsEligibleOrgBatchAndReturnsBoundedIssue() {
        val batch = IptvImportBatch(IptvCatalog(listOf(channel("a", "A", oldUrl))))
        val adapter = NexusMetadataAdapter(transport { url ->
            if (url.endsWith("index.json")) 200 to manifest else 404 to "{}"
        })
        val result = adapter.enrich(batch, listOf(LiveStreamSpec("a@SD", "one", oldUrl)))
        assertEquals(batch.catalog, result.catalog)
        assertTrue(result.issues.any { it.code == "NEXUS_UNAVAILABLE" })
        assertEquals(batch.catalog.channels.single().streams.single().approved, false)
    }

    @Test fun nexusEvidenceSurvivesPreviewApplyCodecAndLocalCheck() {
        val local = StreamCheck(StreamAvailability.AVAILABLE, 10, "local check")
        val existing = channel("a", "A", oldUrl, approved = true).let {
            it.copy(streams = listOf(it.streams.single().copy(check = local)))
        }
        val spec = LiveStreamSpec(existing.key, "one", oldUrl)
        val nexus = NexusMetadataAdapter(transport { url ->
            if (url.endsWith("index.json")) 200 to manifest
            else 200 to """{"id":"a","streams":[{"channel":"a","feed":"SD","url":"$oldUrl","health":{"status":"online","score":95,"uptime":98,"checked_at":"2026-11-08T09:00:00Z"}}]}"""
        })
        val batch = nexus.enrich(IptvImportBatch(IptvCatalog(listOf(existing))), listOf(spec))
        assertNotNull(batch.catalog.channels.single().streams.single().nexusCheck)
        val store = MemoryStore(IptvCatalog(listOf(existing)))
        val runtime = IptvRuntime(temporary.newFile(), store)
        val api = api(runtime, orgBatch = batch)
        val preview = JSONObject(api.orgPreview(JSONObject()).second)
        val previewStream = preview.getJSONArray("channels").getJSONObject(0).getJSONArray("streams").getJSONObject(0)
        assertEquals("local check", previewStream.getJSONObject("check").getString("evidence"))
        assertFalse(previewStream.isNull("nexusCheck"))
        assertEquals(200, api.apply(selection(preview)).first)
        runtime.reload()
        val stream = runtime.catalog.channels.single().streams.single()
        assertEquals(local, stream.check)
        assertTrue(stream.nexusCheck?.evidence?.contains("Nexus CI") == true)
        assertEquals(stream, IptvCatalogCodec.decode(IptvCatalogCodec.encode(runtime.catalog)).channels.single().streams.single())
        assertFalse(stream.approved.not())
    }

    @Test fun unrelatedManualApplyDoesNotRollBackNewerSourceUpdate() {
        val initial = channel("a", "Old name", oldUrl)
        val runtime = IptvRuntime(temporary.newFile(), MemoryStore(IptvCatalog(listOf(initial))))
        val api = api(runtime)
        val preview = JSONObject(api.manualPreview(JSONObject().put("url", newUrl)).second)
        runtime.mergeImported(IptvCatalog(listOf(channel("a", "New name", newUrl))))
        assertEquals(200, api.apply(selection(preview)).first)
        assertEquals("New name", runtime.catalog.channel("a@SD")!!.name)
        assertEquals(newUrl, runtime.catalog.channel("a@SD")!!.streams.single().url)
        assertTrue(preview.getJSONArray("channels").toString().contains("manual_b"))
        assertFalse(preview.toString().contains("Old name"))
    }

    @Test fun touchedChannelConflictRequiresNewPreview() {
        val initial = channel("a", "Old name", oldUrl)
        val runtime = IptvRuntime(temporary.newFile(), MemoryStore(IptvCatalog(listOf(initial))))
        val api = api(runtime, manualBatch = IptvImportBatch(IptvCatalog(listOf(initial.copy(name = "Preview name")))))
        val preview = JSONObject(api.manualPreview(JSONObject()).second)
        runtime.mergeImported(IptvCatalog(listOf(channel("a", "New name", newUrl))))
        val response = api.apply(selection(preview))
        assertEquals(409, response.first)
        assertTrue(response.second.contains("PREVIEW_OUTDATED"))
        assertEquals("New name", runtime.catalog.channels.single().name)
    }

    @Test fun expiredPreviewsArePurgedBeforeCapacityCheckAndFullStoreSkipsFetch() {
        var now = 1000L
        val previews = IptvImportPreviewStore(ttlMs = 10, maxPreviews = 4, clock = { now })
        val batch = IptvImportBatch(IptvCatalog(listOf(channel("a", "A", oldUrl))))
        repeat(4) { previews.put(IptvImportKind.MANUAL_URL, IptvCatalog.Empty, batch) }
        now += 11
        assertNotNull(previews.put(IptvImportKind.MANUAL_URL, IptvCatalog.Empty, batch))

        val full = IptvImportPreviewStore(maxPreviews = 1)
        val runtime = IptvRuntime(temporary.newFile(), MemoryStore(IptvCatalog.Empty))
        var fetches = 0
        val api = IptvImportApi(runtime, dispatcher,
            { _, _ -> fetches++; batch },
            { _, _, _ -> batch },
            { _, _, _ -> batch }, full)
        assertEquals(200, api.manualPreview(JSONObject()).first)
        assertEquals(409, api.orgPreview(JSONObject()).first)
        assertEquals(0, fetches)
        assertEquals(200, api.cancel(JSONObject()).first)
        assertEquals(200, api.orgPreview(JSONObject()).first)
        assertEquals(1, fetches)
    }

    @Test fun invalidM3uNameDoesNotDiscardNextValidEntry() {
        val adapter = M3uCatalogAdapter(IptvImportTransport(OkHttpClient()))
        val text = """
            #EXTM3U
            #EXTINF:-1 tvg-id="bad" tvg-name="${"x".repeat(201)}",Bad
            https://cdn.example/bad.m3u8
            #EXTINF:-1 tvg-id="good",Good
            https://cdn.example/good.m3u8
        """.trimIndent()
        val batch = adapter.parse(text)
        assertEquals(listOf("good@main"), batch.catalog.channels.map { it.key })
        assertTrue(batch.issues.any { it.code == "CHANNEL_REJECTED" })
    }

    @Test fun nullFeedLogoIsFallbackAfterExactFeedOfSameChannel() {
        val adapter = IptvOrgCatalogAdapter(IptvImportTransport(OkHttpClient()))
        fun parse(logos: String) = adapter.parse(
            """[{"id":"a","name":"A","closed":null}]""",
            """[{"channel":"a","id":"SD","languages":["eng"]}]""",
            """[{"channel":"a","feed":"SD","url":"$oldUrl"}]""", logos, IptvCatalogQuery(),
        ).catalog.channels.single().logoUrl
        assertEquals("https://img.example/default.png", parse(
            """[{"channel":"a","feed":null,"in_use":true,"url":"https://img.example/default.png"}]"""))
        assertEquals("https://img.example/exact.png", parse(
            """[{"channel":"a","feed":null,"in_use":true,"url":"https://img.example/default.png"},{"channel":"a","feed":"SD","in_use":true,"url":"https://img.example/exact.png"}]"""))
        assertNull(parse("""[{"channel":"other","feed":null,"in_use":true,"url":"https://img.example/other.png"}]"""))
    }

    @Test fun streamingParserRejectsRecordFieldAndDepthLimitsBeforeHugeAllocation() {
        var records = 0
        val recordError = assertThrows(IptvImportException::class.java) {
            IptvOrgJson.readArray(ByteArrayInputStream("[${"{},".repeat(IptvOrgJson.MAX_RECORDS)}{}]".toByteArray())) { records++ }
        }
        assertEquals("RECORD_LIMIT", recordError.code)
        assertEquals(IptvOrgJson.MAX_RECORDS, records)
        val fieldError = assertThrows(IptvImportException::class.java) {
            IptvOrgJson.readArray(ByteArrayInputStream("[{\"x\":\"${"a".repeat(IptvOrgJson.MAX_VALUE_CHARS + 1)}\"}]".toByteArray())) {}
        }
        assertEquals("FIELD_TOO_LONG", fieldError.code)
        val nested = "[" + "[".repeat(18) + "null" + "]".repeat(18) + "]"
        val depthError = assertThrows(IptvImportException::class.java) {
            IptvOrgJson.readArray(ByteArrayInputStream(nested.toByteArray())) {}
        }
        assertEquals("JSON_DEPTH_LIMIT", depthError.code)
    }

    @Test fun partialPreviewNeverClaimsUnrelatedRemoval() {
        val existing = IptvCatalog(listOf(channel("a", "A", oldUrl)))
        val added = IptvImportBatch(IptvCatalog(listOf(channel("b", "B", newUrl))))
        val preview = IptvImportPreviewStore().put(IptvImportKind.MANUAL_URL, existing, added)
        assertFalse(preview.changes.any { it.type == IptvChangeType.REMOVED })
        assertEquals(setOf("b@SD"), preview.base.entries.keys)
        assertNull(preview.base.entries["b@SD"])
    }

    private fun channel(id: String, name: String, url: String, approved: Boolean = false,
        origin: ChannelOrigin = ChannelOrigin.IPTV_ORG) = IptvChannel(
        id = id, feedId = "SD", name = name, language = "eng", origin = origin,
        streams = listOf(IptvStream("one", url, approved = approved)),
    )

    private fun api(runtime: IptvRuntime, orgBatch: IptvImportBatch? = null,
        manualBatch: IptvImportBatch? = null) = IptvImportApi(
        runtime, dispatcher,
        orgSource = { _, _ -> orgBatch ?: IptvImportBatch(IptvCatalog(listOf(channel("a", "New name", newUrl)))) },
        manualSource = { _, _, _ -> manualBatch ?: IptvImportBatch(IptvCatalog(listOf(channel("manual_b", "B", newUrl, origin = ChannelOrigin.MANUAL)))) },
        m3uSource = { _, _, _ -> IptvImportBatch(IptvCatalog(listOf(channel("b", "B", newUrl)))) },
    )

    private fun selection(preview: JSONObject) = JSONObject()
        .put("previewId", preview.getString("previewId"))
        .put("fingerprint", preview.getString("fingerprint"))

    private fun transport(response: (String) -> Pair<Int, String>) = IptvImportTransport(
        OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val result = response(chain.request().url.toString())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(result.first).message("synthetic").body(result.second.toResponseBody()).build()
        }).build(),
    )

    private val manifest = """{"name":"IPTV Nexus","endpoints":{"channel_detail":"https://nexus.example/{id}.json"}}"""

    private class MemoryStore(var value: IptvCatalog) : IptvCatalogStore {
        override fun read() = value
        override fun write(catalog: IptvCatalog) { value = catalog }
    }
}

package dev.siyovush.parentcast.tv.iptv

import dev.siyovush.parentcast.tv.web.CallDispatcher
import dev.siyovush.parentcast.tv.web.IptvImportApi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class Stage4NetworkIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun fullPublicCatalogPreviewNexusAndManualM3uCoexistence() {
        Assume.assumeTrue(
            "Opt-in public catalog integration; no device or playback",
            System.getenv("PARENTCAST_IPTV_NETWORK_TEST") == "1",
        )
        val started = System.currentTimeMillis()
        val documents = mutableListOf<IptvDocumentStats>()
        val transport = IptvImportTransport()
        val org = IptvOrgCatalogAdapter(transport, documentObserver = documents::add)
        val m3u = M3uCatalogAdapter(transport)
        val query = IptvCatalogQuery("PBS Kids", 10)
        val fetched = try {
            org.fetch(query, emptyList())
        } catch (error: IptvImportException) {
            val failure = JSONObject().put("status", "FAIL").put("elapsedMs", System.currentTimeMillis() - started)
                .put("error", error.code).put("safeDetail", error.safeDetail ?: JSONObject.NULL)
                .put("documents", JSONArray().apply {
                    documents.forEach { document ->
                        put(JSONObject().put("url", document.url).put("bytes", document.bytes)
                            .put("records", document.records).put("error", document.error ?: JSONObject.NULL))
                    }
                })
            val output = requireNotNull(System.getenv("PARENTCAST_IPTV_INTEGRATION_REPORT"))
            File(output).also { it.parentFile?.mkdirs() }.writeText(failure.toString(2) + "\n")
            throw error
        }
        assertTrue(fetched.catalog.channels.isNotEmpty())
        val candidate = fetched.catalog.channels.firstOrNull { it.id.startsWith("PBSKids") }
            ?: fetched.catalog.channels.first()
        val orgSpec = candidate.streams.first().let { LiveStreamSpec(candidate.key, it.id, it.url) }
        val additional = fetched.catalog.channels.firstOrNull { it.id != candidate.id }
            ?: fetched.catalog.channels.firstOrNull { it.key != candidate.key }
        val additionalSpec = additional?.streams?.firstOrNull()?.let {
            LiveStreamSpec(additional.key, it.id, it.url)
        }

        val file = File(temporary.root, "catalog.json")
        val manual = m3u.manual("Manual integration", "eng", "https://cdn.example/manual-integration.m3u8")
        AtomicIptvCatalogStore(file).write(manual.catalog)
        val runtime = IptvRuntime(file)
        val manualChannel = manual.catalog.channels.single()
        val manualSpec = manualChannel.streams.single().let { LiveStreamSpec(manualChannel.key, it.id, it.url) }
        assertEquals(IptvWriteResult.APPLIED, runtime.approve(manualSpec))
        val enriched = NexusMetadataAdapter(transport).enrich(fetched, listOfNotNull(manualSpec, orgSpec, additionalSpec))
        val nexusMatched = enriched.catalog.channels.flatMap { it.streams }.count { it.nexusCheck != null }
        val nexusMissing = enriched.issues.count { it.code == "NEXUS_NO_MATCH" || it.code == "NEXUS_UNAVAILABLE" }
        val dispatcher = object : CallDispatcher {
            override fun <T> call(block: () -> T): T = block()
        }
        val api = IptvImportApi(runtime, dispatcher, { _, _ -> enriched }, m3u::manual,
            { text, _, query -> m3u.parse(requireNotNull(text), query) })
        val previewResponse = api.orgPreview(JSONObject().put("query", query.search).put("limit", query.limit))
        assertEquals(200, previewResponse.first)
        val preview = JSONObject(previewResponse.second)
        assertFalse(preview.getJSONArray("channels").toString().contains(manualChannel.key))
        val selected = JSONObject().put("channelKey", candidate.key).put("streamId", orgSpec.streamId).put("url", orgSpec.url)
        val apply = api.apply(JSONObject().put("previewId", preview.getString("previewId"))
            .put("fingerprint", preview.getString("fingerprint"))
            .put("selected", JSONArray().put(selected)))
        assertEquals(200, apply.first)

        val localM3u = """
            #EXTM3U
            #EXTINF:-1 tvg-id="local_integration",M3U integration
            https://cdn.example/m3u-integration.m3u8
        """.trimIndent()
        val m3uResponse = api.m3uPreview(JSONObject().put("text", localM3u))
        assertEquals(200, m3uResponse.first)
        val m3uPreview = JSONObject(m3uResponse.second)
        val m3uChannel = m3uPreview.getJSONArray("channels").getJSONObject(0)
        val m3uStream = m3uChannel.getJSONArray("streams").getJSONObject(0)
        val m3uSelection = JSONObject().put("channelKey", m3uChannel.getString("key"))
            .put("streamId", m3uStream.getString("id")).put("url", m3uStream.getString("url"))
        assertEquals(200, api.apply(JSONObject().put("previewId", m3uPreview.getString("previewId"))
            .put("fingerprint", m3uPreview.getString("fingerprint"))
            .put("selected", JSONArray().put(m3uSelection))).first)
        runtime.reload()
        assertNotNull(runtime.catalog.channel(candidate.key))
        assertNotNull(runtime.catalog.channel(manualChannel.key))
        assertNotNull(runtime.catalog.channel("local_integration@main"))
        assertTrue(runtime.isApproved(manualSpec))
        assertFalse(runtime.catalog.channel(candidate.key)!!.streams.single { it.id == orgSpec.streamId }.approved)
        assertTrue(runtime.catalog.channel("local_integration@main")!!.streams.single().approved.not())

        val report = JSONObject()
            .put("status", "PASS")
            .put("startedAtMs", started)
            .put("elapsedMs", System.currentTimeMillis() - started)
            .put("query", query.search)
            .put("documents", JSONArray().apply {
                documents.forEach { document ->
                    put(JSONObject().put("url", document.url).put("bytes", document.bytes).put("records", document.records)
                        .put("error", document.error ?: JSONObject.NULL))
                }
            })
            .put("limits", JSONObject().put("bytesPerDocument", IptvOrgCatalogAdapter.MAX_DOCUMENT_BYTES)
                .put("recordsPerDocument", IptvOrgJson.MAX_RECORDS).put("previewChannels", 200)
                .put("streamsPerChannel", 20).put("maxFieldChars", IptvOrgJson.MAX_VALUE_CHARS).put("maxDepth", 16))
            .put("fetchedChannels", fetched.catalog.channels.size)
            .put("selectedChannelKey", candidate.key)
            .put("additionalNexusChannelKey", additional?.key ?: JSONObject.NULL)
            .put("nexusMatchedStreams", nexusMatched)
            .put("nexusMissingStreams", nexusMissing)
            .put("nexusIssues", JSONArray(enriched.issues.filter { it.code.startsWith("NEXUS_") }.map {
                JSONObject().put("code", it.code).put("channelKey", it.channelKey ?: JSONObject.NULL)
            }))
            .put("previewCount", preview.getJSONArray("channels").length())
            .put("catalogKeys", JSONArray(runtime.catalog.channels.map { it.key }))
            .put("manualApprovalPreserved", runtime.isApproved(manualSpec))
            .put("importedCandidatesApproved", false)
            .put("playback", "NOT_RUN")
            .put("device", "NOT_RUN")
        val output = requireNotNull(System.getenv("PARENTCAST_IPTV_INTEGRATION_REPORT")) {
            "Report path is required for the opt-in integration"
        }
        File(output).also { it.parentFile?.mkdirs() }.writeText(report.toString(2) + "\n")
    }
}

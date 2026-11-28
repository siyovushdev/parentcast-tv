package dev.siyovush.parentcast.tv.web

import dev.siyovush.parentcast.tv.iptv.AtomicIptvCatalogStore
import dev.siyovush.parentcast.tv.iptv.approvedStream
import dev.siyovush.parentcast.tv.iptv.ChannelOrigin
import dev.siyovush.parentcast.tv.iptv.IptvCatalog
import dev.siyovush.parentcast.tv.iptv.IptvChannel
import dev.siyovush.parentcast.tv.iptv.IptvImportBatch
import dev.siyovush.parentcast.tv.iptv.IptvCatalogStore
import dev.siyovush.parentcast.tv.iptv.IptvImportTransport
import dev.siyovush.parentcast.tv.iptv.IptvRuntime
import dev.siyovush.parentcast.tv.iptv.M3uCatalogAdapter
import dev.siyovush.parentcast.tv.iptv.IptvStream
import dev.siyovush.parentcast.tv.iptv.LiveCheckOutcome
import dev.siyovush.parentcast.tv.iptv.LiveStreamSpec
import dev.siyovush.parentcast.tv.iptv.StreamAvailability
import dev.siyovush.parentcast.tv.playback.LivePlaybackPlayer
import dev.siyovush.parentcast.tv.playback.PlaybackCoordinator
import dev.siyovush.parentcast.tv.playback.PlaybackPlayer
import dev.siyovush.parentcast.tv.queue.PlaybackIntent
import dev.siyovush.parentcast.tv.queue.AtomicIdempotencyStore
import dev.siyovush.parentcast.tv.queue.AtomicQueueStore
import dev.siyovush.parentcast.tv.queue.QueueItem
import dev.siyovush.parentcast.tv.queue.QueueState
import dev.siyovush.parentcast.tv.youtube.ResolvedVideo
import dev.siyovush.parentcast.tv.youtube.StreamSpec
import dev.siyovush.parentcast.tv.youtube.YouTubeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class IptvControllerSecurityTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()
    private val specA = LiveStreamSpec("channelA@SD", "one", "https://cdn.example/a.m3u8")
    private val specB = LiveStreamSpec("channelB@SD", "two", "https://cdn.example/b.m3u8")

    @Test
    fun catalogAndMutationsRequireValidTokenHostOriginAndClient() {
        val f = Fixture()
        val approve = f.body(specA, "approve-security")
        assertEquals(401, f.controller.handle(f.request("GET", "/api/iptv/catalog", f.auth(null))).code)
        assertEquals(401, f.controller.handle(f.request("POST", "/api/iptv/approve", f.auth(null), approve)).code)
        val token = f.pair()
        assertEquals(421, f.controller.handle(f.request("GET", "/api/iptv/catalog", f.auth(token) + ("host" to "evil.test:8765"))).code)
        assertEquals(403, f.controller.handle(f.request("POST", "/api/iptv/approve", f.auth(token) + ("origin" to "http://evil.test"), approve)).code)
        assertEquals(403, f.controller.handle(f.request("POST", "/api/iptv/approve", f.auth(token) + ("x-parentcast-client" to "wrong"), approve)).code)
        assertFalse(f.runtime.isApproved(specA))
        val catalog = JSONObject(f.controller.handle(f.request("GET", "/api/iptv/catalog", f.auth(token))).body)
        assertTrue(catalog.getJSONArray("channels").getJSONObject(0).getJSONArray("streams").getJSONObject(0).getBoolean("approved").not())
    }

    @Test
    fun selectedStreamsAreApprovedAtomicallyWithoutStartingPlayback() {
        val f = Fixture()
        val token = f.pair()
        val path = "/api/iptv/approve-selected"
        fun payload(key: String, vararg specs: LiveStreamSpec): String = JSONObject()
            .put("idempotencyKey", key)
            .put("streams", JSONArray(specs.map { spec ->
                JSONObject().put("channelKey", spec.channelKey).put("streamId", spec.streamId).put("url", spec.url)
            })).toString()
        fun post(body: String, headers: Map<String, String> = f.auth(token)) =
            f.controller.handle(f.request("POST", path, headers, body))
        val selected = payload("approve-selected", specA, specB)
        val before = f.coordinator.currentSnapshot()
        var changes = 0
        f.runtime.onCatalogChanged = { changes++; f.coordinator.onLiveApprovalChanged() }
        assertEquals(401, post(selected, f.auth(null)).code)
        assertEquals(403, post(selected, f.auth(token) + ("origin" to "http://evil.test")).code)
        assertEquals(400, post(payload("duplicate-selected", specA, specA)).code)
        assertEquals(404, post(payload("stale-selected", specA, specB.copy(url = "https://cdn.example/stale.m3u8"))).code)
        assertTrue(f.store.read().childVisibleChannels.isEmpty())
        assertEquals(0, changes)

        val result = post(selected)
        assertEquals(200, result.code)
        assertEquals(2, JSONObject(result.body).getInt("approved"))
        assertEquals(result.body, post(selected).body)
        assertEquals(1, changes)
        assertEquals(listOf(specA.channelKey, specB.channelKey), f.store.read().childVisibleChannels.map { it.key })
        assertEquals(before.queueState, f.coordinator.currentSnapshot().queueState)
        assertEquals(before.generation, f.coordinator.currentSnapshot().generation)
        assertTrue(f.player.liveCalls.isEmpty())
        f.coordinator.close()
    }

    @Test
    fun exactApprovalPlayRevokeAndIdempotencyAreEnforced() {
        val f = Fixture()
        val token = f.pair()
        val body = f.body(specA, "approve-one")
        val first = f.controller.handle(f.request("POST", "/api/iptv/approve", f.auth(token), body))
        val replay = f.controller.handle(f.request("POST", "/api/iptv/approve", f.auth(token), body))
        assertEquals(200, first.code)
        assertEquals(200, replay.code)
        assertEquals(first.body, replay.body)
        val changed = f.body(specA.copy(url = "https://cdn.example/changed.m3u8"), "approve-one")
        assertEquals(409, f.controller.handle(f.request("POST", "/api/iptv/approve", f.auth(token), changed)).code)
        assertFalse(f.runtime.isApproved(specA.copy(url = "https://cdn.example/changed.m3u8")))

        val play = f.controller.handle(f.request("POST", "/api/iptv/play", f.auth(token), f.body(specA, "play-one")))
        assertEquals(200, play.code)
        assertEquals(specA, f.coordinator.currentSnapshot().live?.spec)
        val state = JSONObject(f.controller.handle(f.request("GET", "/api/state", f.auth(token))).body)
        assertEquals(specA.channelKey, state.getJSONObject("live").getString("channelKey"))

        val revoke = f.controller.handle(f.request("POST", "/api/iptv/revoke", f.auth(token), f.body(specA, "revoke-one")))
        assertEquals(200, revoke.code)
        assertNull(f.coordinator.currentSnapshot().live)
        assertEquals(PlaybackIntent.STOP, f.coordinator.currentSnapshot().queueState.intent)
        assertEquals(404, f.controller.handle(f.request("POST", "/api/iptv/approve", f.auth(token), f.body(specA.copy(url = "https://cdn.example/missing.m3u8"), "approve-missing"))).code)
    }

    @Test
    fun backupRequiresExactApprovalAndEpgRefreshUsesTheSameSecurityGate() {
        val f = Fixture()
        val token = f.pair()
        fun body(order: Number, key: String) = JSONObject(f.body(specA, key)).put("order", order).toString()
        assertEquals(401, f.controller.handle(f.request("POST", "/api/iptv/backup", f.auth(null), body(1, "backup-unauthorized"))).code)
        assertEquals(403, f.controller.handle(f.request("POST", "/api/iptv/backup",
            f.auth(token) + ("origin" to "http://evil.test"), body(1, "backup-origin"))).code)
        assertEquals(401, f.controller.handle(f.request("POST", "/api/iptv/epg-refresh", f.auth(null),
            JSONObject().put("idempotencyKey", "epg-unauthorized").toString())).code)
        assertEquals(200, f.controller.handle(f.request("POST", "/api/iptv/approve", f.auth(token), f.body(specA, "approve-backup"))).code)
        val first = f.controller.handle(f.request("POST", "/api/iptv/backup", f.auth(token), body(1, "backup-approve")))
        val replay = f.controller.handle(f.request("POST", "/api/iptv/backup", f.auth(token), body(1, "backup-approve")))
        assertEquals(200, first.code)
        assertEquals(200, replay.code)
        assertEquals(first.body, replay.body)
        assertEquals(1, JSONObject(first.body).getJSONArray("channels").getJSONObject(0)
            .getJSONArray("streams").getJSONObject(0).getInt("backupOrder"))
        assertEquals(400, f.controller.handle(f.request("POST", "/api/iptv/backup", f.auth(token), body(1.5, "backup-fraction"))).code)
        assertEquals(200, f.controller.handle(f.request("POST", "/api/iptv/revoke", f.auth(token), f.body(specA, "revoke-backup"))).code)
        assertTrue(f.runtime.catalog.channel(specA.channelKey)!!.streams.single { it.id == specA.streamId }.backupOrder == null)
        f.coordinator.close()
    }

    @Test
    fun metadataAndManualOrderPersistAcrossReload() {
        val f = Fixture()
        val token = f.pair()
        fun post(path: String, body: String) = f.controller.handle(f.request("POST", path, f.auth(token), body))
        assertEquals(200, post("/api/iptv/favorite", JSONObject().put("channelKey", specA.channelKey).put("value", true).put("idempotencyKey", "favorite-one").toString()).code)
        assertEquals(200, post("/api/iptv/notes", JSONObject().put("channelKey", specA.channelKey).put("notes", "Семейная заметка").put("idempotencyKey", "notes-one").toString()).code)
        assertEquals(200, post("/api/iptv/language", JSONObject().put("channelKey", specA.channelKey).put("language", "ara").put("idempotencyKey", "language-one").toString()).code)
        assertEquals(200, post("/api/iptv/move", JSONObject().put("channelKey", specB.channelKey).put("direction", "UP").put("idempotencyKey", "move-one").toString()).code)

        f.runtime.reload()
        assertEquals(listOf(specB.channelKey, specA.channelKey), f.runtime.catalog.channels.map { it.key })
        val changed = f.runtime.catalog.channel(specA.channelKey)!!
        assertTrue(changed.favorite)
        assertEquals("Семейная заметка", changed.notes)
        assertEquals("ara", changed.language)
        assertFalse(changed.streams.all { it.approved })
    }

    @Test
    fun connectivityCheckDoesNotChangePlayerQueueOrApproval() {
        val f = Fixture()
        val token = f.pair()
        assertEquals(200, f.controller.handle(f.request("POST", "/api/iptv/approve", f.auth(token), f.body(specA, "approve-check"))).code)
        assertEquals(200, f.controller.handle(f.request("POST", "/api/iptv/play", f.auth(token), f.body(specA, "play-check"))).code)
        val before = f.coordinator.currentSnapshot()
        val liveCalls = f.player.liveCalls.size
        val videoCalls = f.player.videoCalls.size

        val response = f.controller.handle(f.request("POST", "/api/iptv/check", f.auth(token), f.body(specB, "check-only")))

        assertEquals(200, response.code)
        assertEquals(listOf(specB), f.checks)
        assertEquals(before.queueState, f.coordinator.currentSnapshot().queueState)
        assertEquals(before.live?.spec, f.coordinator.currentSnapshot().live?.spec)
        assertEquals(liveCalls, f.player.liveCalls.size)
        assertEquals(videoCalls, f.player.videoCalls.size)
        assertEquals(StreamAvailability.AVAILABLE, f.runtime.catalog.channel(specB.channelKey)?.streams?.single()?.availability)
        assertFalse(f.runtime.isApproved(specB))
    }

    @Test
    fun importEndpointsUseSecurityAndIdempotencyWithoutStartingPlayback() {
        val f = Fixture()
        val body = JSONObject()
            .put("name", "Manual")
            .put("language", "eng")
            .put("url", specB.url)
            .put("idempotencyKey", "manual-import")
            .toString()
        assertEquals(401, f.controller.handle(f.request("POST", "/api/iptv/import/manual-preview", f.auth(null), body)).code)
        val token = f.pair()
        val before = f.coordinator.currentSnapshot().queueState
        val first = f.controller.handle(f.request("POST", "/api/iptv/import/manual-preview", f.auth(token), body))
        val replay = f.controller.handle(f.request("POST", "/api/iptv/import/manual-preview", f.auth(token), body))
        assertEquals(200, first.code)
        assertEquals(first.body, replay.body)
        val preview = JSONObject(first.body)
        val applyBody = JSONObject()
            .put("previewId", preview.getString("previewId"))
            .put("fingerprint", preview.getString("fingerprint"))
            .put("idempotencyKey", "apply-import")
            .toString()
        val applied = f.controller.handle(f.request("POST", "/api/iptv/import/apply", f.auth(token), applyBody))
        val appliedReplay = f.controller.handle(f.request("POST", "/api/iptv/import/apply", f.auth(token), applyBody))
        assertEquals(200, applied.code)
        assertEquals(applied.body, appliedReplay.body)
        assertTrue(f.runtime.catalog.channel("manual@SD") != null)
        assertFalse(f.runtime.catalog.channel("manual@SD")!!.streams.single().approved)
        assertTrue(f.player.liveCalls.isEmpty())
        assertEquals(before, f.coordinator.currentSnapshot().queueState)
        val stale = f.controller.handle(f.request("POST", "/api/iptv/import/apply", f.auth(token),
            applyBody.replace("apply-import", "apply-import-new"))
        )
        assertEquals(400, stale.code)
        assertTrue(stale.body.contains("PREVIEW_EXPIRED"))
    }

    @Test
    fun previewReceiptIsCompactAndCannotReplayCancelledPreview() {
        val f = Fixture()
        val token = f.pair()
        val body = JSONObject().put("url", specB.url).put("idempotencyKey", "compact-preview").toString()
        val request = f.request("POST", "/api/iptv/import/manual-preview", f.auth(token), body)
        val first = f.controller.handle(request)
        val replay = f.controller.handle(request)
        assertEquals(200, first.code)
        assertEquals(first.body, replay.body)
        val receipt = f.idempotencyFile.readText()
        assertTrue(receipt.length < first.body.length)
        assertFalse(receipt.contains("channels"))
        assertTrue(receipt.contains("previewId"))
        val cancel = f.controller.handle(f.request("POST", "/api/iptv/import/cancel-preview", f.auth(token),
            JSONObject().put("idempotencyKey", "cancel-preview").toString()))
        assertEquals(200, cancel.code)
        assertEquals(409, f.controller.handle(request).code)
    }

    @Test
    fun failedImportKeepsLiveAndRealReloadApiRecoversCorruptRead() {
        val f = Fixture()
        val token = f.pair()
        fun post(path: String, body: String) = f.controller.handle(f.request("POST", path, f.auth(token), body))
        assertEquals(200, post("/api/iptv/approve", f.body(specA, "approve-live")).code)
        assertEquals(200, post("/api/iptv/play", f.body(specA, "play-live")).code)
        val before = f.runtime.catalog
        val preview = JSONObject(post("/api/iptv/import/manual-preview",
            JSONObject().put("url", specB.url).put("idempotencyKey", "import-live").toString()).body)
        val apply = JSONObject().put("previewId", preview.getString("previewId"))
            .put("fingerprint", preview.getString("fingerprint")).put("idempotencyKey", "apply-live").toString()
        f.store.failWrites = true
        assertEquals(503, post("/api/iptv/import/apply", apply).code)
        assertEquals(before, f.runtime.catalog)
        assertEquals(before, f.store.read())
        assertTrue(f.runtime.isApproved(specA))
        assertEquals(specA, f.coordinator.currentSnapshot().live?.spec)
        f.store.failWrites = false
        assertEquals(200, post("/api/iptv/import/apply", apply).code)
        assertEquals(specA, f.coordinator.currentSnapshot().live?.spec)

        val saved = f.catalogFile.readBytes()
        f.catalogFile.writeText("{broken")
        val damaged = post("/api/iptv/reload", JSONObject().put("idempotencyKey", "reload-damaged").toString())
        assertEquals(200, damaged.code)
        assertFalse(JSONObject(damaged.body).isNull("loadError"))
        assertNull(f.coordinator.currentSnapshot().live)
        f.catalogFile.writeBytes(saved)
        val recovered = post("/api/iptv/reload", JSONObject().put("idempotencyKey", "reload-recovered").toString())
        assertEquals(200, recovered.code)
        assertTrue(JSONObject(recovered.body).isNull("loadError"))
        assertTrue(f.runtime.isApproved(specA))
        f.coordinator.close()
    }

    @Test
    fun failedRevokeRemainsForbiddenAfterRecoveryUntilExplicitDecision() {
        val f = Fixture()
        val token = f.pair()
        fun post(path: String, body: String) = f.controller.handle(f.request("POST", path, f.auth(token), body))
        assertEquals(200, post("/api/iptv/approve", f.body(specA, "approve-revoke-live")).code)
        assertEquals(200, post("/api/iptv/play", f.body(specA, "play-revoke-live")).code)
        f.store.failWrites = true
        assertEquals(503, post("/api/iptv/revoke", f.body(specA, "revoke-failed-live")).code)
        assertNull(f.coordinator.currentSnapshot().live)
        assertFalse(f.runtime.isApproved(specA))
        assertTrue(f.store.read().approvedStream(specA) != null)
        f.store.failWrites = false
        val recovered = post("/api/iptv/reload", JSONObject().put("idempotencyKey", "reload-pending-revoke").toString())
        assertEquals(200, recovered.code)
        assertFalse(f.runtime.isApproved(specA))
        assertFalse(f.runtime.catalog.channel(specA.channelKey)!!.streams.single { it.id == specA.streamId }.approved)
        assertNull(f.coordinator.currentSnapshot().live)

        assertEquals(200, post("/api/iptv/approve", f.body(specA, "approve-after-revoke")).code)
        assertTrue(f.runtime.isApproved(specA))
        assertNull(f.coordinator.currentSnapshot().live)
        f.store.failWrites = true
        assertEquals(503, post("/api/iptv/revoke", f.body(specA, "revoke-failed-again")).code)
        f.store.failWrites = false
        assertEquals(503, post("/api/iptv/revoke", f.body(specA, "revoke-retry-success")).code)
        assertEquals(200, post("/api/iptv/reload", JSONObject().put("idempotencyKey", "reload-before-revoke-retry").toString()).code)
        assertFalse(f.runtime.isApproved(specA))
        assertEquals(200, post("/api/iptv/revoke", f.body(specA, "revoke-retry-success")).code)
        assertEquals(200, post("/api/iptv/reload", JSONObject().put("idempotencyKey", "reload-confirmed-revoke").toString()).code)
        assertFalse(f.runtime.isApproved(specA))
        assertFalse(f.store.read().approvedStream(specA) != null)
        f.coordinator.close()
    }

    @Test
    fun realHttpAcceptsLargeM3uOnlyOnPreviewRouteAndRejectsUnknownLength() {
        val port = java.net.ServerSocket(0).use { it.localPort }
        val f = Fixture(port, realM3u = true)
        val token = f.pair()
        val server = ParentHttpServer(port, f.controller).apply { start(3_000, true) }
        try {
            val text = buildString {
                append("#EXTM3U\n")
                repeat(600) { index ->
                    append("#EXTINF:-1 tvg-id=\"c$index\",Канал $index\n")
                    append("https://cdn.example/${"a".repeat(90)}/$index.m3u8\n")
                }
            }
            val payload = JSONObject().put("text", text).put("idempotencyKey", "http-large-m3u").toString().toByteArray()
            assertTrue(text.toByteArray().size > 65_536)
            assertTrue(payload.size in 65_537 until M3U_PREVIEW_BODY_LIMIT)
            val preview = f.http("/api/iptv/import/m3u-preview", payload, token)
            assertEquals(200, preview.first)
            assertEquals(200, preview.second.getJSONArray("channels").length())
            val escapedText = buildString {
                append("#EXTM3U\n")
                repeat(900) { index ->
                    append("#EXTINF:-1 tvg-id=\"c$index\",").append("\"".repeat(200)).append('\n')
                    append("https://cdn.example/$index.m3u8\n")
                }
            }
            val escapedPayload = JSONObject().put("text", escapedText)
                .put("idempotencyKey", "http-escaped-m3u").toString().toByteArray()
            assertTrue(escapedText.toByteArray().size <= M3uCatalogAdapter.MAX_M3U_BYTES)
            assertTrue(escapedPayload.size > 320 * 1024)
            assertTrue(escapedPayload.size < M3U_PREVIEW_BODY_LIMIT)
            assertEquals(200, f.http("/api/iptv/import/m3u-preview", escapedPayload, token).first)
            assertEquals(413, f.http("/api/iptv/import/manual-preview", payload, token, key = "other-route").first)
            val oversize = JSONObject().put("text", "x".repeat(M3U_PREVIEW_BODY_LIMIT))
                .put("idempotencyKey", "too-large").toString().toByteArray()
            assertEquals(413, f.http("/api/iptv/import/m3u-preview", oversize, token).first)
            assertEquals(413, f.http("/api/iptv/import/m3u-preview", "0\r\n\r\n".toByteArray(), token,
                length = null, chunked = true).first)
            val rawOversize = JSONObject().put("text", "#EXTM3U\n" + "x".repeat(M3uCatalogAdapter.MAX_M3U_BYTES))
                .put("idempotencyKey", "raw-too-large").toString().toByteArray()
            assertTrue(rawOversize.size < M3U_PREVIEW_BODY_LIMIT)
            assertEquals(400, f.http("/api/iptv/import/m3u-preview", rawOversize, token).first)
        } finally {
            server.stop()
            f.coordinator.close()
        }
    }

    private inner class Fixture(
        private val httpPort: Int = 8765,
        private val realM3u: Boolean = false,
    ) {
        val catalogFile = file("iptv.json")
        val store = ControllerFailStore(AtomicIptvCatalogStore(catalogFile))
        val idempotencyFile = file("idempotency.json")
        val runtime: IptvRuntime
        val coordinator: PlaybackCoordinator
        val player = ControllerLivePlayer()
        val checks = mutableListOf<LiveStreamSpec>()
        val controller: ApiController
        private val pairingManager: PairingManager

        init {
            store.write(IptvCatalog(listOf(channel("channelA", "Channel A", specA), channel("channelB", "Channel B", specB))))
            runtime = IptvRuntime(catalogFile, store)
            val queueFile = file("queue.json")
            AtomicQueueStore(queueFile).write(QueueState.Empty.add(QueueItem("q1", "video000001")).play())
            coordinator = PlaybackCoordinator(
                ControllerSource(), AtomicQueueStore(queueFile), player, CoroutineScope(Dispatchers.Unconfined),
                ioDispatcher = Dispatchers.Unconfined,
                liveApproval = runtime::isApproved,
            )
            runtime.onCatalogChanged = { coordinator.onLiveApprovalChanged() }
            coordinator.start()
            player.position = 42_000
            val tokens = AtomicTokenStore(file("devices.json"))
            val settings = object : PinSettings {
                private val record = PinSecurity.hashPin("739251")
                override fun hasPin(): Boolean = true
                override fun pinRecord(): String = record
                override fun savePinRecord(record: String) = Unit
            }
            pairingManager = PairingManager(settings, tokens) { 1_000 }
            val dispatcher = object : CallDispatcher { override fun <T> call(block: () -> T): T = block() }
            val m3u = M3uCatalogAdapter(IptvImportTransport(okhttp3.OkHttpClient()))
            controller = ApiController(
                pairingManager = pairingManager,
                tokenStore = tokens,
                idempotencyStore = AtomicIdempotencyStore(idempotencyFile),
                coordinator = coordinator,
                dispatcher = dispatcher,
                security = RequestSecurity(setOf("192.168.68.121", "127.0.0.1"), httpPort),
                assetLoader = { "<html></html>" },
                displayReady = { true },
                iptv = IptvApi(runtime, coordinator, dispatcher, checker = { spec ->
                    checks += spec
                    LiveCheckOutcome(StreamAvailability.AVAILABLE, "HTTP 200; synthetic check")
                }),
                iptvImport = IptvImportApi(
                    runtime,
                    dispatcher,
                    orgSource = { _, _ -> IptvImportBatch(IptvCatalog(listOf(channel("org", "Org", specB)))) },
                    manualSource = { _, _, _ -> IptvImportBatch(IptvCatalog(listOf(channel("manual", "Manual", specB)))) },
                    m3uSource = { text, _, query ->
                        if (realM3u) m3u.parse(requireNotNull(text), query)
                        else IptvImportBatch(IptvCatalog(listOf(channel("m3u", "M3U", specB))))
                    },
                ),
            )
        }

        fun pair(): String {
            val response = controller.handle(request("POST", "/api/pair", auth(null), JSONObject().put("pin", "739251").put("label", "Test").toString()))
            assertEquals(200, response.code)
            return JSONObject(response.body).getString("token")
        }

        fun auth(token: String?): Map<String, String> = buildMap {
            put("host", "192.168.68.121:$httpPort")
            put("x-parentcast-client", "m1")
            put("origin", "http://192.168.68.121:$httpPort")
            put("referer", "http://192.168.68.121:$httpPort/")
            token?.let { put("authorization", "Bearer $it") }
        }

        fun body(spec: LiveStreamSpec, key: String): String = JSONObject()
            .put("channelKey", spec.channelKey)
            .put("streamId", spec.streamId)
            .put("url", spec.url)
            .put("idempotencyKey", key)
            .toString()

        fun request(method: String, path: String, headers: Map<String, String>, body: String = "") =
            ApiRequest(method, path, headers, body, "test-client")

        fun http(path: String, body: ByteArray, token: String, length: Int? = body.size,
            chunked: Boolean = false, key: String = "http-large-m3u"): Pair<Int, JSONObject> {
            val raw = java.net.Socket("127.0.0.1", httpPort).use { socket ->
                socket.soTimeout = 5_000
                val requestBody = if (path.endsWith("manual-preview")) JSONObject(body.toString(Charsets.UTF_8))
                    .put("idempotencyKey", key).toString().toByteArray() else body
                val contentLength = if (path.endsWith("manual-preview")) requestBody.size else length
                val headers = "POST $path HTTP/1.1\r\nHost: 127.0.0.1:$httpPort\r\nOrigin: http://127.0.0.1:$httpPort\r\n" +
                    "Authorization: Bearer $token\r\nX-ParentCast-Client: m1\r\nContent-Type: application/json\r\n" +
                    (contentLength?.let { "Content-Length: $it\r\n" } ?: "") +
                    (if (chunked) "Transfer-Encoding: chunked\r\n" else "") + "Connection: close\r\n\r\n"
                socket.getOutputStream().apply { write(headers.toByteArray()); write(requestBody); flush() }
                socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            }
            return raw.substringBefore("\r\n").split(' ')[1].toInt() to JSONObject(raw.substringAfter("\r\n\r\n"))
        }

        private fun file(name: String): File = temporaryFolder.newFile(name)
    }

    private fun channel(id: String, name: String, spec: LiveStreamSpec) = IptvChannel(
        id = id, feedId = "SD", name = name, language = "eng", origin = ChannelOrigin.OFFICIAL,
        streams = listOf(IptvStream(spec.streamId, spec.url)),
    )
}

private class ControllerFailStore(
    private val delegate: IptvCatalogStore,
) : IptvCatalogStore {
    var failWrites = false
    override fun read(): IptvCatalog = delegate.read()
    override fun write(catalog: IptvCatalog) {
        if (failWrites) throw java.io.IOException("synthetic write failure")
        delegate.write(catalog)
    }
}

private class ControllerSource : YouTubeSource {
    override suspend fun resolve(videoId: String) = ResolvedVideo(
        videoId, videoId, 300,
        StreamSpec("https://media.invalid/$videoId.mp4", "video/mp4", emptyMap()), null, "fixture",
    )
}

private class ControllerLivePlayer : PlaybackPlayer, LivePlaybackPlayer {
    val liveCalls = mutableListOf<LiveStreamSpec>()
    val videoCalls = mutableListOf<String>()
    var position = 0L
    override fun setListener(listener: PlaybackPlayer.Listener) = Unit
    override fun prepare(generation: Long, video: ResolvedVideo, positionMs: Long, playWhenReady: Boolean) {
        position = positionMs
        videoCalls += video.videoId
    }
    override fun prepareLive(generation: Long, spec: LiveStreamSpec, playWhenReady: Boolean) {
        position = 0
        liveCalls += spec
    }
    override fun play() = Unit
    override fun pause() = Unit
    override fun stop() { position = 0 }
    override fun currentPositionMs(): Long = position
    override fun release() = Unit
}

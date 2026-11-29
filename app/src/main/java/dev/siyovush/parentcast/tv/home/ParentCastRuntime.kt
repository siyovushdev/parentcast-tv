package dev.siyovush.parentcast.tv.home

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.siyovush.parentcast.tv.kiosk.ModeResult
import dev.siyovush.parentcast.tv.parent.ParentModeSettings
import dev.siyovush.parentcast.tv.playback.*
import dev.siyovush.parentcast.tv.prepared.*
import dev.siyovush.parentcast.tv.queue.*
import dev.siyovush.parentcast.tv.web.*
import dev.siyovush.parentcast.tv.youtube.ytdlp.YtDlpYouTubeSource
import dev.siyovush.parentcast.tv.playlist.*
import dev.siyovush.parentcast.tv.collections.AtomicCollectionStore
import kotlinx.coroutines.*
import java.io.File
import org.json.JSONObject
import org.json.JSONArray
import dev.siyovush.parentcast.tv.streaming.StreamingRuntime
import dev.siyovush.parentcast.tv.streaming.StreamStatus

/** One process owner for player, queue and LAN API. Activity only attaches a view/observer. */
internal class ParentCastRuntime(
    context: Context,
    private val changed: (CoordinatorSnapshot) -> Unit,
    openStockLauncher: () -> ModeResult?,
) {
    private val app = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val network = HomeNetwork(app, PORT)
    val session = PreparedRuntime.session(app)
    val prepared = PreparedRuntime.get(app, session)
    val streaming = StreamingRuntime.get(app, prepared, session)
    val onlinePlayback = dev.siyovush.parentcast.tv.streaming.OnlinePlayback(File(app.noBackupFilesDir,"online-playback.json"),session,streaming::playbackPreview)
    val iptv = dev.siyovush.parentcast.tv.iptv.IptvRuntime(File(app.filesDir, "iptv-catalog.json"))
    private val iptvEpg = dev.siyovush.parentcast.tv.iptv.IptvEpgManager(File(app.noBackupFilesDir, "iptv-epg.json"))
    val player = Media3PlaybackPlayer(app, session, prepared::allowsPlaybackFile,
        streamDataSource = { spec -> onlinePlayback.dataSourceFactory(spec) ?: streaming.dataSourceFactory(spec) },
        liveDataSourceFactory = dev.siyovush.parentcast.tv.iptv.LiveHttpGuard.dataSourceFactory())
    val coordinator = PlaybackCoordinator(onlinePlayback.source(streaming.source(PreparedYouTubeSource(prepared, YtDlpYouTubeSource(app, session)))),
        AtomicQueueStore(File(app.filesDir, "queue-state.json")), player, scope,
        onlinePlayback = onlinePlayback::enabled,
        onlinePlaylistSource = object : dev.siyovush.parentcast.tv.youtube.YouTubeSource {
            override suspend fun resolve(videoId: String) = onlinePlayback.resolvePlaylistVideo(videoId)
        },
        autoResumeOnStartup = ParentModeSettings(app).autoResumeAfterBoot,
        authorizationGate = { prepared.snapshot().enabled || !session.isSupported || session.isEnabled },
        localSource = object : dev.siyovush.parentcast.tv.youtube.YouTubeSource { override suspend fun resolve(videoId: String) = prepared.localOrWait(videoId, own = true) ?: error("LOCAL_FILE_NOT_FOUND") },
        liveApproval = iptv::isApproved)
    val tokens = AtomicTokenStore(File(app.filesDir, "device-tokens.json"))
    val pairing = PairingManager(SharedPinSettings(app), tokens)
    private val durationSource = dev.siyovush.parentcast.tv.media.OnlineVideoSource(YtDlpYouTubeSource(app, session, publicOnly=true),dev.siyovush.parentcast.tv.media.VkVideoSource(app))
    private val durations = MediaDurations(File(app.cacheDir,"video-durations.json"),scope,{id -> durationSource.resolve(id).durationSeconds})
    private fun mediaDuration(id: String): Long? = prepared.mediaDuration(id) ?: durations.getOrRequest(id)
    private val thumbnailSource = AndroidThumbnails(app, prepared::thumbnailFile)
    private val thumbnails = ThumbnailApi(File(app.cacheDir, "web-thumbnails"), scope, thumbnailSource::generate)
    val covers = PlaylistCovers(File(app.noBackupFilesDir,"playlist-covers"),CoverImages::normalize,
        { id, position -> CoverImages.frame(prepared.thumbnailFile(id),position) })
    suspend fun childCover(group: QueueGroup): ByteArray? = withContext(Dispatchers.IO) {
        group.coverImageId?.let(covers::imageFile)?.readBytes()
            ?: (group.coverVideoId ?: group.videoIds.firstOrNull())?.let { thumbnailSource.generate(it) }
    }
    private val previews = PlaylistPreviewManager(PlaylistSource { id ->
        YtDlpPlaylistSource(app).fetch(id).also { result ->
            durations.rememberAll(result.entries.mapNotNull { e -> e.videoId?.let { id -> e.durationSeconds?.let { id to it } } }.toMap())
            result.entries.forEach { entry -> entry.videoId?.let { thumbnailSource.remember(it, entry.thumbnailUrl) } }
        }
    })
    private val observers = mutableSetOf<(CoordinatorSnapshot) -> Unit>()
    private val addresses = LocalAddressProvider()
    private val dispatcher = MainThreadDispatcher(handler)
    private var warmupId: String? = null
    private var warmupJob: Job? = null
    private val online = OnlineVideoApi(coordinator,dispatcher,scope,File(app.noBackupFilesDir,"online-video-commands.json"),
        previewSource = { id -> streaming.preview(id).let { p ->
            JSONObject().put("videoId",p.videoId).put("title",p.title).put("durationSeconds",p.durationSeconds)
                .put("thumbnailUrl",p.thumbnailUrl ?: JSONObject.NULL)
                .put("qualities",JSONArray().apply { p.qualities.forEach { q ->
                    put(JSONObject().put("id",q.id).put("height",q.height).put("sizeBytes",q.sizeBytes ?: JSONObject.NULL))
                } })
        } },
        startSaving = { id,quality,storage,version,watch -> streaming.start(id,quality,storage,version,watch); if(watch)onlinePlayback.forget(id); Unit },
        displayReady = { dispatcher.call { player.hasVisibleView() } },
        startOnline = onlinePlayback::select,
        remember = { id,data ->
            data.optLong("durationSeconds").takeIf { it>0 }?.let { durations.rememberAll(mapOf(id to it)) }
            thumbnailSource.remember(id,data.optString("thumbnailUrl").takeUnless { it=="null" || it.isBlank() })
        })
    val usb = dev.siyovush.parentcast.tv.local.UsbSource(app)
    private val localMedia = dev.siyovush.parentcast.tv.local.LocalVideoApi(prepared,coordinator,dispatcher,File(app.noBackupFilesDir,"local-import-jobs.json"),scope,::devLocalValidate,usb)
    private val controller: ApiController
    private var server: ParentHttpServer? = null
    var serverError: Boolean = false
        private set
    private val pauseWhenHidden = Runnable {
        val snapshot = coordinator.currentSnapshot()
        if (!player.hasVisibleView() && (snapshot.live?.intent ?: snapshot.queueState.intent) == PlaybackIntent.PLAY) coordinator.pauseResume()
    }
    fun attachDisplay(view: androidx.media3.ui.PlayerView) { handler.removeCallbacks(pauseWhenHidden); player.attachView(view) }
    fun detachDisplay(view: androidx.media3.ui.PlayerView, pause: Boolean) {
        player.detachView(view)
        if (pause) handler.postDelayed(pauseWhenHidden, 500)
    }
    private val connectivity = app.getSystemService(android.net.ConnectivityManager::class.java)
    private var lastNetworkWake = 0L
    private val networkCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: android.net.Network, capabilities: android.net.NetworkCapabilities) {
            if(capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                val now=android.os.SystemClock.elapsedRealtime()
                if(now-lastNetworkWake>3_000) { lastNetworkWake=now;prepared.networkAvailable() }
            }
        }
    }
    private val ticker = object : Runnable {
        override fun run() { coordinator.savePosition(); PlaybackRecoveryProbe.poll(app,coordinator,onlinePlayback::enabled); handler.postDelayed(this, 5_000) }
    }
    init {
        iptv.onCatalogChanged = { handler.post { onIptvCatalogChanged() } }
        lateinit var api: ApiController
        val importTransport = dev.siyovush.parentcast.tv.iptv.IptvImportTransport()
        val orgAdapter = dev.siyovush.parentcast.tv.iptv.IptvOrgCatalogAdapter(importTransport,
            dev.siyovush.parentcast.tv.iptv.NexusMetadataAdapter(importTransport))
        val m3uAdapter = dev.siyovush.parentcast.tv.iptv.M3uCatalogAdapter(importTransport)
        val playlists = PlaylistApi(previews, AtomicCollectionStore(File(app.noBackupFilesDir, "saved-collections.json")),
            coordinator, dispatcher, metadataTitle=prepared::mediaTitle, metadataDuration=::mediaDuration, stateBody={ api.stateBody() })
        api = ApiController(pairing, tokens, AtomicIdempotencyStore(File(app.filesDir, "idempotency.json")), coordinator,
            dispatcher, RequestSecurity(emptySet(), PORT) { addresses.panelHosts() + network.aliases() },
            { path -> app.assets.open(path).bufferedReader().use { it.readText() } }, playlists,
            PreparedApi(prepared, coordinator, dispatcher, ::mediaDuration,onlinePlayback::enabled), connectUrls = { network.urls() }, displayReady = { dispatcher.call { player.hasVisibleView() } }, localMedia = localMedia, mediaTitle = prepared::mediaTitle, mediaDuration = ::mediaDuration,
            storage = StorageApi(prepared, coordinator, dispatcher),
            programme = ProgrammeApi(coordinator,dispatcher,covers::exists), covers = covers, online = online,
            streamingState = { snapshot, storage ->
                val queue = snapshot.queueState
                val current = queue.currentItem
                val direct = current != null && !current.local &&
                    (queue.onlinePlaybackRequested || onlinePlayback.enabled(current.videoId))
                JSONObject().put("entries", JSONArray().apply { streaming.states(storage).forEach { put(streamStatus(it)) } })
                    .put("current", when {
                        snapshot.live != null -> JSONObject.NULL
                        direct && current != null -> JSONObject().put("videoId", current.videoId)
                            .put("mode", "ONLINE").put("height", onlinePlayback.height(current.videoId))
                            .put("percent", JSONObject.NULL)
                        else -> current?.let { streaming.state(it.videoId, storage) }?.let(::streamStatus) ?: JSONObject.NULL
                    })
            },
            thumbnail = { id, owner ->
                val allowed = dispatcher.call { coordinator.currentSnapshot().queueState.items.any { it.videoId == id } } ||
                    prepared.localEntries().any { it.id == id } || playlists.containsVideo(owner, id) || online.containsVideo(owner,id)
                thumbnails.read(id, allowed)
            },
            iptv = IptvApi(iptv, coordinator, dispatcher, epg = iptvEpg),
            volume = { percent ->
                if (percent != null) player.volumePercent = percent
                player.volumePercent
            },
            openStockLauncher = openStockLauncher,
            launcherCommandStore = AtomicIdempotencyStore(File(app.noBackupFilesDir, "launcher-commands.json"), maxEntries = 20),
            iptvImport = IptvImportApi(iptv, dispatcher, orgAdapter::fetch, m3uAdapter::manual,
                { text, url, query -> if (text != null) m3uAdapter.parse(text, query) else m3uAdapter.fetch(requireNotNull(url), query) }))
        controller = api
        coordinator.setListener { snapshot ->
            val q = snapshot.queueState
            val liveActive = snapshot.live != null
            val current = q.currentItem
            val direct = current != null && !current.local &&
                (q.onlinePlaybackRequested || onlinePlayback.enabled(current.videoId))
            onlinePlayback.syncPlayback(current?.videoId?.takeIf { !liveActive && q.intent != PlaybackIntent.STOP },
                q.onlinePlaybackRequested && direct && !liveActive)
            prepared.setOnlinePriority(!liveActive && q.intent == PlaybackIntent.PLAY && direct)
            prepared.syncQueue(q)
            streaming.syncPlayback(current?.videoId?.takeIf { !liveActive && !direct && q.intent == PlaybackIntent.PLAY })
            warmNextOnline(snapshot)
            changed(snapshot)
            observers.toList().forEach { it(snapshot) }
        }
        try { server = ParentHttpServer(PORT, controller).apply { start(5_000, true) } }
        catch (_: Exception) { serverError = true }
        connectivity.registerDefaultNetworkCallback(networkCallback)
        coordinator.start(); prepared.resumePending(); handler.postDelayed(ticker, 5_000)
    }
    private fun warmNextOnline(snapshot: CoordinatorSnapshot) {
        val queue = snapshot.queueState
        val next = if (snapshot.live == null && snapshot.status == PlaybackStatus.PLAYING &&
            !queue.stopAfterCurrent && (queue.onlineQueue.isNotEmpty() || queue.activeOnlineEntry != null || queue.playNext?.online == true)) queue.afterCompletion() else null
        val id = next?.currentItem?.takeIf { next.onlinePlaybackRequested && !next.finished &&
            !it.local && it.videoId != queue.currentItem?.videoId }?.videoId
        if (id == warmupId) return
        warmupId = id
        warmupJob?.cancel()
        warmupJob = id?.let { videoId ->
            scope.launch(Dispatchers.IO) {
                try {
                    withTimeoutOrNull(12_000) { streaming.playbackPreview(videoId) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Resolve normally at playback time if warming metadata failed.
                }
            }
        }
    }
    private fun onIptvCatalogChanged() {
        coordinator.onLiveApprovalChanged()
        val snapshot = coordinator.currentSnapshot()
        changed(snapshot)
        observers.toList().forEach { it(snapshot) }
    }
    fun observe(observer: (CoordinatorSnapshot) -> Unit) { observers += observer; observer(coordinator.currentSnapshot()) }
    fun unobserve(observer: (CoordinatorSnapshot) -> Unit) { observers -= observer }
    fun close() {
        iptv.onCatalogChanged = {}
        iptv.onLiveRevoked = { _, _ -> }
        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        handler.removeCallbacksAndMessages(null); server?.stop(); durations.close(); thumbnails.close(); previews.close(); online.close(); onlinePlayback.close(); prepared.setOnlinePriority(false); network.close(); localMedia.close()
        try { coordinator.savePosition() } finally { coordinator.close(); player.release(); scope.cancel(); observers.clear() }
    }
    companion object { const val PORT = 8765 }
}

private fun streamStatus(s:StreamStatus)=JSONObject().put("videoId",s.videoId).put("mode",s.mode).put("quality",s.quality)
    .put("height",s.height).put("downloadedBytes",s.downloadedBytes).put("totalBytes",s.totalBytes ?: JSONObject.NULL)
    .put("percent",s.percent ?: JSONObject.NULL).put("error",s.error.takeIf {it.isNotBlank()} ?: JSONObject.NULL)

private fun devLocalValidate(file: File) = dev.siyovush.parentcast.tv.local.validateLocalMedia(file)

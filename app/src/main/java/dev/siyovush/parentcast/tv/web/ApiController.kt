package dev.siyovush.parentcast.tv.web

import dev.siyovush.parentcast.tv.kiosk.ModeResult
import dev.siyovush.parentcast.tv.playback.CoordinatorSnapshot
import dev.siyovush.parentcast.tv.playback.PlaybackCoordinator
import dev.siyovush.parentcast.tv.queue.IdempotencyStore
import dev.siyovush.parentcast.tv.queue.StoredResponse
import org.json.JSONArray
import org.json.JSONObject
import dev.siyovush.parentcast.tv.prepared.StorageAvailability

internal const val M3U_PREVIEW_BODY_LIMIT = 6 * 256 * 1024 + 64 * 1024
private const val OPEN_LAUNCHER_PATH = "/api/device/open-launcher"

internal fun requestBodyLimit(path: String): Int = when (path) {
    "/api/iptv/import/m3u-preview" -> M3U_PREVIEW_BODY_LIMIT
    "/api/iptv/approve-selected" -> 256 * 1024
    else -> 65_536
}

internal data class ApiRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: String,
    val clientKey: String,
)

internal data class ApiResponse(
    val code: Int,
    val body: String,
    val contentType: String = "application/json; charset=utf-8",
)

internal class ApiController(
    private val pairingManager: PairingManager,
    private val tokenStore: TokenStore,
    private val idempotencyStore: IdempotencyStore,
    private val coordinator: PlaybackCoordinator,
    private val dispatcher: CallDispatcher,
    private val security: RequestSecurity,
    private val assetLoader: (String) -> String,
    private val playlists: PlaylistApi? = null,
    private val prepared: dev.siyovush.parentcast.tv.prepared.PreparedApi? = null,
    private val connectUrls: (() -> List<String>)? = null,
    private val displayReady: (() -> Boolean)? = null,
    private val localMedia: dev.siyovush.parentcast.tv.local.LocalVideoApi? = null,
    private val mediaTitle: (String) -> String = { "" },
    private val thumbnail: ((String, String) -> ApiResponse)? = null,
    private val mediaDuration: (String) -> Long? = { null },
    private val storage: dev.siyovush.parentcast.tv.prepared.StorageApi? = null,
    private val programme: ProgrammeApi? = null,
    private val covers: PlaylistCovers? = null,
    private val online: OnlineVideoApi? = null,
    private val streamingState: ((CoordinatorSnapshot, StorageAvailability?) -> JSONObject)? = null,
    private val iptv: IptvApi? = null,
    private val iptvImport: IptvImportApi? = null,
    private val volume: ((Int?) -> Int)? = null,
    private val openStockLauncher: (() -> ModeResult?)? = null,
    private val launcherCommandStore: IdempotencyStore = idempotencyStore,
) {
    private class CommandLock(var users:Int=0)
    private val commandLocks=mutableMapOf<String,CommandLock>()
    fun handle(request: ApiRequest): ApiResponse {
        if (!security.isHostAllowed(request.headers["host"])) {
            return ApiResponse(421, error("MISDIRECTED_HOST"))
        }
        val bodyLimit = requestBodyLimit(request.path)
        if (request.body.toByteArray(Charsets.UTF_8).size > bodyLimit) return ApiResponse(413, error("BODY_TOO_LARGE"))
        if (request.method == "OPTIONS") return ApiResponse(403, error("FORBIDDEN"))
        return when {
            request.method == "GET" && request.path == "/" -> staticAsset("web/index.html", "text/html; charset=utf-8")
            request.method == "GET" && request.path == "/timeline.js" -> staticAsset("web/timeline.js", "text/javascript; charset=utf-8")
            request.method == "GET" && request.path == "/thumbnails.js" -> staticAsset("web/thumbnails.js", "text/javascript; charset=utf-8")
            request.method == "GET" && request.path == "/app.js" -> staticAsset("web/app.js", "text/javascript; charset=utf-8")
            request.method == "GET" && request.path == "/groups.js" -> staticAsset("web/groups.js", "text/javascript; charset=utf-8")
            request.method == "GET" && request.path == "/sections.js" -> staticAsset("web/sections.js", "text/javascript; charset=utf-8")
            request.method == "GET" && request.path == "/media.js" -> staticAsset("web/media.js", "text/javascript; charset=utf-8")
            request.method == "GET" && request.path == "/experience.js" -> staticAsset("web/experience.js", "text/javascript; charset=utf-8")
            request.method == "GET" && request.path == "/iptv.js" -> staticAsset("web/iptv.js", "text/javascript; charset=utf-8")
            request.method == "GET" && request.path == "/style.css" -> staticAsset("web/style.css", "text/css; charset=utf-8")
            request.method == "GET" && request.path == "/api/health" -> ApiResponse(200, JSONObject().put("ok", true).put("version", 1).toString())
            request.method == "POST" && request.path == "/api/pair" -> pair(request)
            else -> authorizedApi(request)
        }
    }

    /** Authenticate before reading an arbitrary-size media body. Never use the JSON body parser. */
    fun upload(request: ApiRequest, length: Long, input: java.io.InputStream): ApiResponse {
        if(!security.isHostAllowed(request.headers["host"])) return ApiResponse(421,error("MISDIRECTED_HOST"))
        val device=authorizedDevice(request.headers) ?: return ApiResponse(401,error("UNAUTHORIZED"))
        if(request.method!="POST" || !security.isStateChangeAllowed(request.headers)) return ApiResponse(403,error("FORBIDDEN"))
        if(request.path=="/api/covers") {
            if(request.headers.containsKey("transfer-encoding")) return ApiResponse(413,error("BODY_TOO_LARGE"))
            if(request.headers["content-type"]?.substringBefore(';')?.trim()!="application/octet-stream") return ApiResponse(415,error("BAD_MEDIA_INPUT"))
            return covers?.upload(length,input) ?: ApiResponse(404,error("NOT_FOUND"))
        }
        if(length !in 1..(prepared?.uploadLimit ?: dev.siyovush.parentcast.tv.prepared.LIBRARY_LIMIT) || request.headers.containsKey("transfer-encoding")) return ApiResponse(413,error("BODY_TOO_LARGE"))
        if(request.headers["content-type"]?.substringBefore(';')?.trim()!="application/octet-stream") return ApiResponse(415,error("BAD_MEDIA_INPUT"))
        val id=request.path.removePrefix("/api/local/upload/")
        if(!id.matches(Regex("[A-Za-z0-9-]{36}"))) return ApiResponse(400,error("BAD_REQUEST"))
        return localMedia?.upload(id,device.deviceId,length,input) ?: ApiResponse(404,error("NOT_FOUND"))
    }

    private fun pair(request: ApiRequest): ApiResponse {
        if (!security.isStateChangeAllowed(request.headers)) return ApiResponse(403, error("FORBIDDEN"))
        val json = request.json() ?: return ApiResponse(400, error("BAD_REQUEST"))
        val result = pairingManager.completePairing(
            pin = json.optString("pin"),
            label = json.optString("label", "Browser").take(40),
            clientKey = request.clientKey,
        ) ?: return ApiResponse(401, error("PAIRING_FAILED"))
        return ApiResponse(
            200,
            JSONObject()
                .put("deviceId", result.first.deviceId)
                .put("token", result.second)
                .toString(),
        )
    }

    private fun authorizedApi(request: ApiRequest): ApiResponse {
        val device = authorizedDevice(request.headers) ?: return ApiResponse(401, error("UNAUTHORIZED"))
        if (request.method == "GET" && request.path.startsWith("/api/thumbnails/")) return thumbnail?.invoke(request.path.removePrefix("/api/thumbnails/"), device.deviceId) ?: ApiResponse(404, error("NOT_FOUND"))
        if (request.method == "GET" && request.path == "/api/state") return ApiResponse(200, stateBody())
        if (request.method == "GET" && request.path == "/api/iptv/catalog") {
            val result = iptv?.catalog() ?: return ApiResponse(404, error("NOT_FOUND"))
            return ApiResponse(result.first, result.second)
        }
        if (request.method == "GET" && request.path == "/api/programme") return programme?.read() ?: ApiResponse(404,error("NOT_FOUND"))
        if (request.method == "GET" && request.path.startsWith("/api/covers/")) {
            val id=request.path.removePrefix("/api/covers/")
            val allowed=dispatcher.call { coordinator.currentSnapshot().queueState.groups.any { it.coverImageId==id } }
            return covers?.read(id,allowed) ?: ApiResponse(404,error("NOT_FOUND"))
        }
        if (request.method == "GET" && request.path == "/api/prepared") return ApiResponse(200, prepared?.state()?.toString() ?: "{}")
        if (request.method == "GET" && request.path == "/api/storage") return storage?.let { ApiResponse(200, it.state().toString()) } ?: ApiResponse(404, error("NOT_FOUND"))
        if (request.method == "GET" && request.path == "/api/devices") return devices()
        if (request.method == "GET") {
            online?.read(request.path,device.deviceId)?.let { return it }
            localMedia?.read(request.path, device.deviceId)?.let { return it }
            playlists?.read(request.path, device.deviceId)?.let { return it }
        }
        if (request.method != "POST") return ApiResponse(404, error("NOT_FOUND"))
        if (!security.isStateChangeAllowed(request.headers)) return ApiResponse(403, error("FORBIDDEN"))
        return when (request.path) {
            "/api/iptv/import/org-preview" -> mutation(request, device) { json ->
                iptvImport?.orgPreview(json) ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/import/manual-preview" -> mutation(request, device) { json ->
                iptvImport?.manualPreview(json) ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/import/m3u-preview" -> mutation(request, device) { json ->
                iptvImport?.m3uPreview(json) ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/import/apply" -> mutation(request, device) { json ->
                iptvImport?.apply(json) ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/import/cancel-preview" -> mutation(request, device) { json ->
                iptvImport?.cancel(json) ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/reload" -> mutation(request, device) { _ ->
                iptv?.reloadCatalog() ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/epg-refresh" -> mutation(request, device) { _ ->
                iptv?.epgRefresh() ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/approve" -> mutation(request, device) { json ->
                iptv?.approve(json) ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/approve-selected" -> mutation(request, device) { json ->
                iptv?.approveSelected(json) ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/revoke" -> mutation(request, device) { json ->
                iptv?.revoke(json) ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/backup" -> mutation(request, device) { json ->
                iptv?.backup(json) ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/favorite" -> mutation(request, device) { json ->
                iptv?.favorite(json) ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/notes" -> mutation(request, device) { json ->
                iptv?.notes(json) ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/language" -> mutation(request, device) { json ->
                iptv?.language(json) ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/move" -> mutation(request, device) { json ->
                iptv?.move(json) ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/check" -> mutation(request, device) { json ->
                iptv?.check(json) ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/play" -> mutation(request, device) { json ->
                if (displayReady?.invoke() == false) 409 to error("OPEN_PLAYER_ON_TV")
                else iptv?.play(json) ?: (404 to error("NOT_FOUND"))
            }
            "/api/iptv/return-to-video" -> mutation(request, device) {
                if (displayReady?.invoke() == false) 409 to error("OPEN_PLAYER_ON_TV")
                else iptv?.returnToVideo() ?: (404 to error("NOT_FOUND"))
            }
            "/api/programme" -> mutation(request, device) { json ->
                programme?.mutate(json,commandStorageKey(request,device,json),requestFingerprint(json))?.let { it.code to it.body } ?: (404 to error("NOT_FOUND"))
            }
            "/api/covers/frame" -> mutation(request, device) { json ->
                val id=json.optString("videoId");val position=json.opt("positionMs")
                val allowed=dispatcher.call { coordinator.currentSnapshot().queueState.items.any { it.videoId==id } }
                if(!allowed || position !is Number || (position !is Int && position !is Long)) 400 to error("BAD_REQUEST")
                else covers?.frame(id,position.toLong())?.let { it.code to it.body } ?: (404 to error("NOT_FOUND"))
            }
            "/api/storage" -> mutation(request, device) { json ->
                storage?.mutate(json, commandStorageKey(request, device, json), requestFingerprint(json)) ?: (404 to error("NOT_FOUND"))
            }
            "/api/prepared" -> mutation(request, device) { json -> prepared?.mutate(json) ?: (404 to error("NOT_FOUND")) }
            "/api/queue/add" -> mutation(request, device) { json -> add(json, commandStorageKey(request, device, json), requestFingerprint(json)) }
            "/api/queue/play-now" -> mutation(request, device) { json -> playNow(json) }
            "/api/playback/seek" -> mutation(request, device) { json ->
                try {
                    val target=json.get("positionMs");require(target is Int || target is Long);require((target as Number).toLong()>=0)
                    val version=json.get("queueVersion");val generation=json.get("playbackGeneration")
                    require((version is Int || version is Long) && (generation is Int || generation is Long))
                    val result=dispatcher.call {coordinator.seekCurrent(json.getString("queueItemId"),(version as Number).toLong(),(generation as Number).toLong(),target.toLong())}
                    when(result) {
                        dev.siyovush.parentcast.tv.playback.SeekResult.APPLIED -> 200 to stateBody()
                        dev.siyovush.parentcast.tv.playback.SeekResult.CONFLICT -> 409 to error("PLAYBACK_CHANGED")
                        dev.siyovush.parentcast.tv.playback.SeekResult.UNAVAILABLE -> 409 to error("SEEK_UNAVAILABLE")
                        dev.siyovush.parentcast.tv.playback.SeekResult.STORAGE_ERROR -> 503 to error("COMMAND_STORAGE_ERROR")
                        dev.siyovush.parentcast.tv.playback.SeekResult.FAILED -> 503 to error("SEEK_FAILED")
                    }
                }catch(_:IllegalArgumentException){badRequest()}catch(_:org.json.JSONException){badRequest()}
            }
            "/api/playback" -> mutation(request, device) { json -> playback(json) }
            "/api/playback/volume" -> mutation(request, device) { json ->
                val percent = json.opt("percent") as? Int
                val control = volume
                when {
                    control == null -> 404 to error("NOT_FOUND")
                    percent == null || percent !in 0..100 -> badRequest()
                    else -> 200 to JSONObject().put("volumePercent", dispatcher.call { control(percent) }).toString()
                }
            }
            OPEN_LAUNCHER_PATH -> mutation(request, device) { json ->
                val launch = openStockLauncher
                if (launch == null) return@mutation 404 to error("NOT_FOUND")
                if (json.length() != 1) return@mutation badRequest()
                val result = dispatcher.call(launch)
                    ?: return@mutation 409 to error("OPEN_PLAYER_ON_TV")
                val body = JSONObject().put("message", result.message)
                if (result.success) 200 to body.toString()
                else 409 to body.put("error", "STOCK_LAUNCHER_UNAVAILABLE").toString()
            }
            "/api/queue/delete" -> mutation(request, device) { json -> deletePending(json) }
            "/api/queue/move" -> mutation(request, device) { json -> movePending(json) }
            "/api/queue/select" -> mutation(request, device) { json ->
                try {
                    val onlinePlaylist = if (json.has("onlinePlaylist")) {
                        json.get("onlinePlaylist") as? Boolean ?: throw IllegalArgumentException()
                    } else false
                    if(json.optBoolean("play") && displayReady?.invoke()==false) 409 to error("OPEN_PLAYER_ON_TV")
                    else if(json.optBoolean("play") && prepared != null && dispatcher.call {
                        coordinator.batchReplay(commandStorageKey(request,device,json),requestFingerprint(json)) == null &&
                            coordinator.currentSnapshot().queueState.version == json.optLong("queueVersion",-1) &&
                            coordinator.currentSnapshot().queueState.items.find { it.queueItemId == json.optString("queueItemId") }?.let {
                                (!onlinePlaylist || it.local) && !prepared.canPlay(it.videoId)
                            } == true
                    }) 409 to error("VIDEO_NOT_READY")
                    else when(dispatcher.call {coordinator.selectQueued(json.optString("queueItemId"),json.optLong("queueVersion",-1),json.optLong("positionMs",0),json.optBoolean("play"),commandStorageKey(request,device,json),requestFingerprint(json),json.optString("groupId").takeIf { it.isNotBlank() }, onlinePlaylist)}) {
                        dev.siyovush.parentcast.tv.queue.BatchAddResult.APPLIED,dev.siyovush.parentcast.tv.queue.BatchAddResult.REPLAY -> 200 to stateBody()
                        dev.siyovush.parentcast.tv.queue.BatchAddResult.CONFLICT -> conflict()
                        dev.siyovush.parentcast.tv.queue.BatchAddResult.KEY_REUSED -> 409 to error("IDEMPOTENCY_KEY_REUSED")
                        else -> 503 to error("COMMAND_STORAGE_ERROR")
                    }
                } catch (_:IllegalArgumentException){badRequest()} catch (_:org.json.JSONException){badRequest()}
            }
            "/api/queue/group-remove" -> mutation(request,device) { json ->
                try {
                    val result=dispatcher.call { coordinator.removeGroup(json.getString("groupId"),json.optLong("queueVersion",-1),commandStorageKey(request,device,json),requestFingerprint(json)) }
                    queueAdditionResponse(result,null,stateBody()).let {it.code to it.body}
                } catch (_:IllegalArgumentException){badRequest()} catch (_:org.json.JSONException){badRequest()}
            }
            "/api/queue/group-order" -> mutation(request, device) { json ->
                try {
                    val groupId=json.optString("groupId").takeIf { it.isNotBlank() }
                    val a=json.getJSONArray(if(groupId==null) "groupIds" else "videoIds");require(a.length()<=500)
                    val ids=List(a.length()) { a.getString(it) }
                    val result=dispatcher.call { coordinator.reorderGroups(ids,groupId,json.optLong("queueVersion",-1),commandStorageKey(request,device,json),requestFingerprint(json)) }
                    queueAdditionResponse(result,null,stateBody()).let { it.code to it.body }
                } catch (_:IllegalArgumentException) { badRequest() }
                  catch (_:org.json.JSONException) { badRequest() }
            }
            "/api/queue/reorder" -> mutation(request, device) { json ->
                try {
                    val a=json.getJSONArray("queueItemIds");require(a.length()<=10_000)
                    val ids=List(a.length()) { a.getString(it) }
                    when(dispatcher.call { coordinator.reorderPending(ids,json.optLong("queueVersion",-1),commandStorageKey(request,device,json),requestFingerprint(json)) }) {
                        dev.siyovush.parentcast.tv.queue.BatchAddResult.APPLIED,dev.siyovush.parentcast.tv.queue.BatchAddResult.REPLAY -> 200 to stateBody()
                        dev.siyovush.parentcast.tv.queue.BatchAddResult.CONFLICT -> conflict()
                        dev.siyovush.parentcast.tv.queue.BatchAddResult.KEY_REUSED -> 409 to error("IDEMPOTENCY_KEY_REUSED")
                        dev.siyovush.parentcast.tv.queue.BatchAddResult.RECEIPT_LIMIT -> 429 to error("COMMAND_STORAGE_LIMIT")
                        else -> 503 to error("COMMAND_STORAGE_ERROR")
                    }
                } catch (_: IllegalArgumentException) { badRequest() }
                  catch (_: org.json.JSONException) { badRequest() }
                  catch (_: Exception) { 503 to error("COMMAND_STORAGE_ERROR") }
            }
            "/api/queue/clear-all" -> mutation(request, device) { json ->
                try {
                    if (dispatcher.call { coordinator.clearAll(json.optLong("queueVersion", -1)) }) 200 to stateBody() else conflict()
                } catch (_: Exception) { 503 to error("COMMAND_STORAGE_ERROR") }
            }
            "/api/queue/clear" -> mutation(request, device) { json -> clearPending(json) }
            "/api/devices/revoke" -> mutation(request, device) { json -> revoke(json) }
            else -> if(online?.handles(request.path)==true) {
                mutation(request,device) { json -> online.mutate(request.path,device.deviceId,json,commandStorageKey(request,device,json),requestFingerprint(json)).let {it.code to it.body} }
            } else if(localMedia?.handles(request.path)==true) {
                mutation(request,device) { json -> localMedia.mutate(request.path,device.deviceId,json,commandStorageKey(request,device,json),requestFingerprint(json)) }
            } else if (playlists?.handles(request.path) == true) {
                mutation(request, device) { json ->
                    playlists.mutate(request.path, device.deviceId, json, commandStorageKey(request, device, json), requestFingerprint(json)).let { it.code to it.body }
                }
            } else ApiResponse(404, error("NOT_FOUND"))
        }
    }

    private fun authorizedDevice(headers: Map<String, String>): DeviceRecord? {
        val authorization = headers["authorization"] ?: return null
        if (!authorization.startsWith("Bearer ")) return null
        return tokenStore.verify(authorization.removePrefix("Bearer ").trim())
    }

    private fun mutation(
        request: ApiRequest,
        device: DeviceRecord,
        action: (JSONObject) -> Pair<Int, String>,
    ): ApiResponse {
        val json = request.json() ?: return ApiResponse(400, error("BAD_REQUEST"))
        val key = json.optString("idempotencyKey")
        if (key.length < 8 || key.length > 100) return ApiResponse(400, error("BAD_REQUEST"))
        val storageKey = commandStorageKey(request, device, json)
        val lock=synchronized(commandLocks){commandLocks.getOrPut(storageKey){CommandLock()}.also {it.users++}}
        return try { synchronized(lock){ mutateLocked(request,json,storageKey,action) } }
        finally { synchronized(commandLocks){lock.users--;if(lock.users==0)commandLocks.remove(storageKey)} }
    }

    private fun mutateLocked(request:ApiRequest,json:JSONObject,storageKey:String,action:(JSONObject)->Pair<Int,String>):ApiResponse {
        val responseStore = if (request.path == OPEN_LAUNCHER_PATH) launcherCommandStore else idempotencyStore
        val fingerprint = if (online?.handles(request.path)==true || playlists?.handles(request.path) == true || localMedia?.handles(request.path)==true || request.path.startsWith("/api/iptv/") || request.path in setOf("/api/queue/add", "/api/playback/volume", OPEN_LAUNCHER_PATH, "/api/prepared", "/api/storage", "/api/programme", "/api/covers/frame", "/api/queue/clear-all", "/api/queue/reorder", "/api/queue/select", "/api/queue/group-order", "/api/queue/group-remove")) requestFingerprint(json) else null
        val previewPath = request.path in setOf("/api/iptv/import/org-preview", "/api/iptv/import/manual-preview", "/api/iptv/import/m3u-preview")
        responseStore.get(storageKey)?.let {
            val legacyAdd = request.path == "/api/queue/add" && it.requestFingerprint == null
            if (fingerprint != null && !legacyAdd && it.requestFingerprint != fingerprint) return ApiResponse(409, error("IDEMPOTENCY_KEY_REUSED"))
            if (previewPath && it.code == 200) {
                val receipt = try { JSONObject(it.body) } catch (_: Exception) { null }
                if (receipt?.has("previewId") == true && receipt.has("fingerprint")) {
                    val replay = iptvImport?.replay(receipt) ?: (409 to error("PREVIEW_EXPIRED"))
                    return ApiResponse(replay.first, replay.second)
                }
            }
            return ApiResponse(it.code, it.body)
        }
        val result = action(json)
        if (fingerprint == null || (result.first < 500 && result.first != 429)) {
            try {
                val storedBody = if (previewPath && result.first == 200) {
                    val preview = JSONObject(result.second)
                    JSONObject()
                        .put("previewId", preview.getString("previewId"))
                        .put("fingerprint", preview.getString("fingerprint"))
                        .toString()
                } else {
                    result.second
                }
                responseStore.put(storageKey, StoredResponse(result.first, storedBody, System.currentTimeMillis(), fingerprint))
            } catch (_: Exception) {
                return ApiResponse(503, error("COMMAND_STORAGE_ERROR"))
            }
        }
        return ApiResponse(result.first, result.second)
    }

    private fun commandStorageKey(request: ApiRequest, device: DeviceRecord, json: JSONObject): String =
        "${device.deviceId}|${request.path}|${json.optString("idempotencyKey")}"

    private fun add(json: JSONObject, key: String, fingerprint: String): Pair<Int, String> {
        val links = json.optJSONArray("links") ?: return badRequest()
        if (links.length() == 0 || links.length() > 20) return badRequest()
        val videoIds = try {
            List(links.length()) { index -> dev.siyovush.parentcast.tv.media.OnlineMediaIds.parseLink(links.getString(index)) }
        } catch (error: Exception) {
            return badRequest()
        }
        if (json.has("queueVersion")) {
            val version = json.get("queueVersion")
            if ((version !is Int && version !is Long) || (version as Number).toLong() < 0) return badRequest()
        }
        val (result, addition) = dispatcher.call {
            val version = json.optLong("queueVersion", coordinator.currentSnapshot().queueState.version)
            coordinator.addBatch(videoIds, version, key, fingerprint) to coordinator.additionSummary(key)
        }
        return queueAdditionResponse(result, addition, stateBody()).let { it.code to it.body }
    }

    private fun playNow(json: JSONObject): Pair<Int, String> {
        if (displayReady?.invoke() == false) return 409 to error("OPEN_PLAYER_ON_TV")
        val videoId = try {
            dev.siyovush.parentcast.tv.media.OnlineMediaIds.parseLink(json.optString("videoId"))
        } catch (error: Exception) {
            return badRequest()
        }
        dispatcher.call { coordinator.playNow(videoId) }
        return 200 to stateBody()
    }

    private fun playback(json: JSONObject): Pair<Int, String> {
        val action = json.optString("action")
        if (action !in setOf("PLAY", "PAUSE_RESUME", "NEXT", "STOP")) return badRequest()
        val snapshot = dispatcher.call { coordinator.currentSnapshot() }
        val intent = snapshot.live?.intent ?: snapshot.queueState.intent
        val startsPlayback = action == "PLAY" || (action == "PAUSE_RESUME" && intent != dev.siyovush.parentcast.tv.queue.PlaybackIntent.PLAY) ||
            (action == "NEXT" && snapshot.live == null && intent == dev.siyovush.parentcast.tv.queue.PlaybackIntent.PLAY)
        if (startsPlayback && displayReady?.invoke() == false) return 409 to error("OPEN_PLAYER_ON_TV")
        dispatcher.call {
            when (action) {
                "PLAY" -> coordinator.play()
                "PAUSE_RESUME" -> coordinator.pauseResume()
                "NEXT" -> coordinator.next()
                "STOP" -> coordinator.stop()
            }
        }
        return 200 to stateBody()
    }

    private fun deletePending(json: JSONObject): Pair<Int, String> = withVersion(json) {
        dispatcher.call { coordinator.deletePending(json.optString("queueItemId")) }
        200 to stateBody()
    }

    private fun movePending(json: JSONObject): Pair<Int, String> = withVersion(json) {
        dispatcher.call { coordinator.movePending(json.optString("queueItemId"), json.optString("direction") == "UP") }
        200 to stateBody()
    }

    private fun clearPending(json: JSONObject): Pair<Int, String> = withVersion(json) {
        dispatcher.call { coordinator.clearPending() }
        200 to stateBody()
    }

    private fun withVersion(json: JSONObject, action: () -> Pair<Int, String>): Pair<Int, String> {
        val expected = json.optLong("queueVersion", -1)
        val current = dispatcher.call { coordinator.currentSnapshot().queueState.version }
        return if (expected != current) conflict() else action()
    }

    private fun revoke(json: JSONObject): Pair<Int, String> {
        val revoked = tokenStore.revoke(json.optString("deviceId"))
        return if (revoked) {
            200 to JSONObject().put("revoked", true).toString()
        } else {
            404 to error("DEVICE_NOT_FOUND")
        }
    }

    private fun devices(): ApiResponse {
        val items = JSONArray()
        tokenStore.list().forEach { device ->
            items.put(
                JSONObject()
                    .put("deviceId", device.deviceId)
                    .put("label", device.label)
                    .put("createdAtMs", device.createdAtMs)
                    .put("revokedAtMs", device.revokedAtMs),
            )
        }
        return ApiResponse(200, JSONObject().put("devices", items).toString())
    }

    internal fun stateBody(): String {
        val snapshot = dispatcher.call { coordinator.currentSnapshot() }
        val storage=prepared?.storageAvailability()
        return snapshotJson(snapshot,storage).apply {
            volume?.let { put("volumePercent", it(null)) }
            programme?.let { put("programme",it.state(snapshot)) }
            prepared?.let { put("prepared", it.state(checkNotNull(storage))) }
            streamingState?.let { put("streaming",it(snapshot,storage)) }
            connectUrls?.let { put("connectUrls", JSONArray(it())) }
            displayReady?.let { put("displayReady", it()) }
        }.toString()
    }

    private fun snapshotJson(snapshot: CoordinatorSnapshot,storage:StorageAvailability?=null): JSONObject {
        val items = JSONArray()
        snapshot.queueState.items.forEach { item ->
            val readiness = prepared?.readiness(item.videoId,storage)
            items.put(
                JSONObject()
                    .put("queueItemId", item.queueItemId)
                    .put("durationSeconds",mediaDuration(item.videoId) ?: JSONObject.NULL).put("videoId", item.videoId).put("local",item.local).put("title",mediaTitle(item.videoId).ifBlank { item.title })
                    .put("online",prepared?.online(item.videoId)==true).put("preparationStatus",readiness ?: JSONObject.NULL).put("ready",readiness=="READY").put("canStream",prepared?.canStream(item.videoId,storage)==true),
            )
        }
        val error = snapshot.error?.let { failure ->
            JSONObject()
                .put("kind", failure.kind.name)
                .put("diagnostic", failure.diagnostic)
        }
        return JSONObject()
            .put("queueVersion", snapshot.queueState.version)
            .put("items", items)
            .put("groups",JSONArray().apply { snapshot.queueState.groups.forEach { g -> put(JSONObject().put("id",g.id).put("name",g.name).put("source",g.source.name).put("videoIds",JSONArray(g.videoIds)).put("favorite",g.favorite).put("coverVideoId",g.coverVideoId ?: JSONObject.NULL).put("coverImageId",g.coverImageId ?: JSONObject.NULL)) } })
            .put("activeGroupId",snapshot.queueState.activeGroupId ?: JSONObject.NULL)
            .put("currentIndex", snapshot.queueState.currentIndex)
            .put("positionMs", snapshot.queueState.positionMs)
            .put("bufferedPositionMs",snapshot.bufferedPositionMs ?: JSONObject.NULL)
            .put("durationMs",snapshot.durationMs ?: snapshot.queueState.currentItem?.let { mediaDuration(it.videoId)?.times(1000) } ?: JSONObject.NULL)
            .put("seekable",snapshot.seekable).put("playbackGeneration",snapshot.generation)
            .put("intent", snapshot.queueState.intent.name)
            .put("finished", snapshot.queueState.finished)
            .put("status", snapshot.status.name)
            .put("localPlayback", snapshot.localPlayback)
            .put("currentTitle", snapshot.currentTitle)
            .put("live", liveStateJson(snapshot))
            .put("diagnostics", snapshot.diagnostics)
            .put("error", error ?: JSONObject.NULL)
            .put("updatedAtMs", snapshot.updatedAtMs)
            .put("serverTimeMs", System.currentTimeMillis())
    }

    private fun staticAsset(path: String, contentType: String): ApiResponse = try {
        ApiResponse(200, assetLoader(path), contentType)
    } catch (error: Exception) {
        ApiResponse(404, error("NOT_FOUND"))
    }

    private fun conflict(): Pair<Int, String> = 409 to JSONObject()
        .put("error", "QUEUE_VERSION_CONFLICT")
        .put("queueVersion", dispatcher.call { coordinator.currentSnapshot().queueState.version })
        .toString()

    private fun badRequest(): Pair<Int, String> = 400 to error("BAD_REQUEST")

    private fun error(code: String): String = JSONObject().put("error", code).toString()

    private fun ApiRequest.json(): JSONObject? = try {
        JSONObject(body)
    } catch (error: Exception) {
        null
    }
}

internal fun requestFingerprint(json: JSONObject): String {
    fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(prefix = "{", postfix = "}") {
            JSONObject.quote(it) + ":" + canonical(value.get(it))
        }
        is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        null, JSONObject.NULL -> "null"
        else -> value.toString()
    }
    return java.security.MessageDigest.getInstance("SHA-256").digest(canonical(json).toByteArray())
        .joinToString("") { "%02x".format(it) }
}

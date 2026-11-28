package dev.siyovush.parentcast.tv.ui

import android.app.AlertDialog
import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.text.method.PasswordTransformationMethod
import android.widget.CheckBox
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.ui.PlayerView
import dev.siyovush.parentcast.tv.R
import dev.siyovush.parentcast.tv.playback.CoordinatorSnapshot
import dev.siyovush.parentcast.tv.playback.Media3PlaybackPlayer
import dev.siyovush.parentcast.tv.playback.PlaybackCoordinator
import dev.siyovush.parentcast.tv.playback.StartupPlaybackPolicy
import dev.siyovush.parentcast.tv.playback.PlaybackErrorKind
import dev.siyovush.parentcast.tv.playback.PlaybackStatus
import dev.siyovush.parentcast.tv.queue.AtomicIdempotencyStore
import dev.siyovush.parentcast.tv.queue.AtomicQueueStore
import dev.siyovush.parentcast.tv.queue.QueueItem
import dev.siyovush.parentcast.tv.youtube.ytdlp.YtDlpYouTubeSource
import dev.siyovush.parentcast.tv.collections.AtomicCollectionStore
import dev.siyovush.parentcast.tv.playlist.PlaylistPreviewManager
import dev.siyovush.parentcast.tv.playlist.YtDlpPlaylistSource
import dev.siyovush.parentcast.tv.web.PlaylistApi
import dev.siyovush.parentcast.tv.web.ApiController
import dev.siyovush.parentcast.tv.web.AtomicTokenStore
import dev.siyovush.parentcast.tv.web.LocalAddressProvider
import dev.siyovush.parentcast.tv.web.MainThreadDispatcher
import dev.siyovush.parentcast.tv.web.PairingManager
import dev.siyovush.parentcast.tv.web.ParentHttpServer
import dev.siyovush.parentcast.tv.web.PinSecurity
import dev.siyovush.parentcast.tv.web.RequestSecurity
import dev.siyovush.parentcast.tv.web.SharedPinSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.siyovush.parentcast.tv.parent.ParentAccessGate
import dev.siyovush.parentcast.tv.parent.ParentAccessResult
import dev.siyovush.parentcast.tv.parent.SharedParentAttemptStore
import dev.siyovush.parentcast.tv.parent.ParentModeSettings
import dev.siyovush.parentcast.tv.kiosk.DeviceModeController
import dev.siyovush.parentcast.tv.kiosk.ManagedLockTaskMode
import dev.siyovush.parentcast.tv.parent.PrivilegedModeRequirements
import dev.siyovush.parentcast.tv.parent.PrivilegedTrialSession
import java.lang.ref.WeakReference
import java.io.File

open class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var playerRoot: View
    private lateinit var childLibrary: ChildLibraryView
    private var childBrowseRequested = false
    private lateinit var debugRoot: View
    private lateinit var playerStatus: TextView
    private lateinit var liveControls: View
    private lateinit var liveTitle: TextView
    private lateinit var livePauseResume: Button
    private lateinit var debugStatus: TextView
    private lateinit var storageWarning: TextView
    private lateinit var currentItem: TextView
    private lateinit var diagnostics: TextView
    private lateinit var queueContainer: LinearLayout
    private lateinit var linkInput: EditText
    private lateinit var playbackPlayer: Media3PlaybackPlayer
    private lateinit var coordinator: PlaybackCoordinator
    private lateinit var youTubeSession: dev.siyovush.parentcast.tv.youtube.YouTubeSession
    private lateinit var sessionStatus: TextView
    private lateinit var pairingManager: PairingManager
    private lateinit var tokenStore: AtomicTokenStore
    private var serviceRuntime: dev.siyovush.parentcast.tv.home.ParentCastRuntime? = null
    private var serviceBound = false
    private var panelUrlIndex = 0
    private var usbChoiceStarted = 0L
    private val runtimeObserver: (CoordinatorSnapshot) -> Unit = { render(it) }
    private val serviceConnection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName, binder: android.os.IBinder) {
            if (retired) return
            connectRuntime((binder as dev.siyovush.parentcast.tv.home.ParentCastService.LocalBinder).runtime)
        }
        override fun onServiceDisconnected(name: android.content.ComponentName) {
            ownerReady = false
            serviceRuntime = null
            parentGate.lock()
            playerStatus.text = "Пульт отключён. Откройте ParentCast заново."
            playerStatus.visibility = View.VISIBLE
        }
    }
    private lateinit var pinInput: EditText
    private lateinit var newPinInput: EditText
    private lateinit var pinSaveStatus: TextView
    private var pinSaving = false
    private lateinit var savePinButton: Button
    private lateinit var panelStatus: TextView
    private lateinit var devicesContainer: LinearLayout
    private var latestSnapshot = CoordinatorSnapshot()
    private var renderedQueue: Pair<List<QueueItem>, Int>? = null
    private var debugVisible = false
    private lateinit var parentGate: ParentAccessGate
    private lateinit var modeSettings: ParentModeSettings
    private lateinit var deviceMode: DeviceModeController
    private var parentDialog: AlertDialog? = null
    private var foreground = false
    private lateinit var preparedLibrary: dev.siyovush.parentcast.tv.prepared.PreparedLibrary
    private var retired = false
    private var ownerReady = false
    protected open val isPrivilegedKioskTask: Boolean = false
    private var recoveryChecks = 0
    private val privilegedRecoveryCheck = Runnable { checkPrivilegedRecovery() }
    private var renderingMode = false
    private var recoveryCaptureFailed = false
    private var heldParentKey: Int? = null
    private val parentHold = Runnable { heldParentKey = null; showParentPin() }


    private val savePosition = object : Runnable {
        override fun run() {
            if (debugVisible) renderConnectInfo()
            if (debugVisible && !parentGate.authorized()) showPlayer()
            if(ownerReady && childLibrary.visibility==View.VISIBLE)renderChildLibrary(coordinator.currentSnapshot())
            handler.postDelayed(this, SAVE_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // HOME and launcher may create different Activity tasks; the service remains the owner.
        val previous = activeActivity?.get()?.takeIf { it !== this && !it.retired && it.ownerReady }
        previous?.let {
            it.retirePlaybackOwner()
            it.finish()
        }
        activeActivity = WeakReference(this)
        window.setDecorFitsSystemWindows(false)
        modeSettings = ParentModeSettings(this)
        deviceMode = DeviceModeController(this)
        try { deviceMode.captureOriginalLauncher() } catch (_: Exception) { recoveryCaptureFailed = true }
        parentGate = ParentAccessGate(SharedPinSettings(this), SharedParentAttemptStore(this))
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::handleParentBack)


        playerRoot = layoutInflater.inflate(R.layout.activity_player, null)
        childLibrary = ChildLibraryView(this,::openChildGroup,::openChildChannel) { groupId, complete ->
            val runtime=serviceRuntime
            val group=latestSnapshot.queueState.groups.find { it.id==groupId }
            if(runtime!=null && group!=null)scope.launch {
                val image=runCatching { runtime.childCover(group) }.getOrNull()
                if(!retired)complete(image)
            } else complete(null)
        }.apply { visibility=View.GONE }
        (playerRoot as android.widget.FrameLayout).addView(childLibrary,android.widget.FrameLayout.LayoutParams(-1,-1))
        debugRoot = layoutInflater.inflate(R.layout.activity_debug, null)
        playerStatus = playerRoot.findViewById(R.id.playerStatus)
        liveControls = playerRoot.findViewById(R.id.liveControls)
        liveTitle = playerRoot.findViewById(R.id.liveTitle)
        livePauseResume = playerRoot.findViewById(R.id.livePauseResume)
        livePauseResume.setOnClickListener { coordinator.pauseResume() }
        playerRoot.findViewById<Button>(R.id.liveStop).setOnClickListener { coordinator.stop() }
        playerRoot.findViewById<Button>(R.id.liveReturnVideo).setOnClickListener { coordinator.stopLive() }
        debugStatus = debugRoot.findViewById(R.id.debugStatus)
        storageWarning = debugRoot.findViewById(R.id.storageWarning)
        currentItem = debugRoot.findViewById(R.id.currentItem)
        diagnostics = debugRoot.findViewById(R.id.diagnostics)
        queueContainer = debugRoot.findViewById(R.id.queueContainer)
        linkInput = debugRoot.findViewById(R.id.linkInput)
        sessionStatus = debugRoot.findViewById(R.id.sessionStatus)
        pinInput = debugRoot.findViewById(R.id.pinInput)
        newPinInput = debugRoot.findViewById(R.id.newPinInput)
        listOf(pinInput, newPinInput).forEach {
            it.transformationMethod = PasswordTransformationMethod.getInstance()
            it.isSaveEnabled = false
        }
        pinSaveStatus = debugRoot.findViewById(R.id.pinSaveStatus)
        savePinButton = debugRoot.findViewById(R.id.savePinButton)
        panelStatus = debugRoot.findViewById(R.id.panelStatus)
        devicesContainer = debugRoot.findViewById(R.id.devicesContainer)

        setContentView(playerRoot)
        window.insetsController?.let { controller ->
            controller.hide(WindowInsets.Type.systemBars())
            controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        val serviceIntent = android.content.Intent(this, dev.siyovush.parentcast.tv.home.ParentCastService::class.java)
        try {
            startForegroundService(serviceIntent)
            serviceBound = bindService(serviceIntent, serviceConnection, android.content.Context.BIND_AUTO_CREATE)
        } catch (_: Exception) { playerStatus.text = "Не удалось включить домашний пульт. Откройте ParentCast заново." }
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1101)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode != 1102) return
        val started=usbChoiceStarted; usbChoiceStarted=0
        if(started==0L || retired || android.os.SystemClock.elapsedRealtime()-started>300_000 || resultCode!=RESULT_OK) return
        val uri=data?.data ?: return
        val message=try {
            serviceRuntime?.usb?.grant(uri,data.flags) ?: error("SERVICE_UNAVAILABLE")
            "Папка подключена. В веб-пульте откройте раздел USB и выберите видео."
        } catch (_: Exception) { "Не удалось открыть папку. Повторите выбор из меню родителя." }
        android.widget.Toast.makeText(this,message,android.widget.Toast.LENGTH_LONG).show()
    }

    private fun connectRuntime(runtime: dev.siyovush.parentcast.tv.home.ParentCastRuntime) {
        serviceRuntime = runtime
        youTubeSession = runtime.session
        playbackPlayer = runtime.player
        coordinator = runtime.coordinator
        preparedLibrary = runtime.prepared
        tokenStore = runtime.tokens
        pairingManager = runtime.pairing
        runtime.attachDisplay(playerRoot.findViewById(R.id.playerView))
        ownerReady = true
        renderConnectInfo()
        debugRoot.findViewById<Button>(R.id.nextPanelAddressButton).setOnClickListener { if (requireParent()) { panelUrlIndex++; renderConnectInfo() } }
        debugRoot.findViewById<Button>(R.id.usbFolderButton).setOnClickListener {
            if (!requireParent()) return@setOnClickListener
            usbChoiceStarted = android.os.SystemClock.elapsedRealtime()
            try {
                startActivityForResult(android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE)
                    .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), 1102)
            } catch (_: Exception) { usbChoiceStarted = 0; debugStatus.text = "Выбор папки недоступен. Можно загрузить файл через браузер." }
        }
        debugRoot.findViewById<Button>(R.id.usbDisconnectButton).setOnClickListener {
            if (requireParent()) { runtime.usb.forget(); debugStatus.text = "Доступ к исходной папке отключён. Импортированные видео сохранены." }
        }
        savePinButton.setOnClickListener { savePin() }
        renderPinUi()
        configureParentModeControls()

        debugRoot.findViewById<Button>(R.id.addButton).setOnClickListener { addLink() }
        debugRoot.findViewById<Button>(R.id.playButton).setOnClickListener { if (requireParent()) { showPlayer(); coordinator.play() } }
        debugRoot.findViewById<Button>(R.id.pauseButton).setOnClickListener { if (requireParent()) coordinator.pauseResume() }
        debugRoot.findViewById<Button>(R.id.nextButton).setOnClickListener { if (requireParent()) coordinator.next() }
        debugRoot.findViewById<Button>(R.id.stopButton).setOnClickListener { if (requireParent()) coordinator.stop() }
        debugRoot.findViewById<Button>(R.id.backButton).setOnClickListener { showPlayer() }
        val sessionVisibility = if (youTubeSession.isSupported) View.VISIBLE else View.GONE
        listOf(
            sessionStatus,
            debugRoot.findViewById<Button>(R.id.importSessionButton),
            debugRoot.findViewById<Button>(R.id.disableSessionButton),
        ).forEach { it.visibility = sessionVisibility }
        debugRoot.findViewById<Button>(R.id.importSessionButton).setOnClickListener {
            importSession()
        }
        debugRoot.findViewById<Button>(R.id.disableSessionButton).setOnClickListener {
            disableSession()
        }

        runtime.observe(runtimeObserver)
        handler.postDelayed(savePosition, SAVE_INTERVAL_MS)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (retired || !ownerReady) return true
        if (debugVisible && !parentGate.authorized()) { showPlayer(); return true }
        if (!debugVisible && parentDialog == null) {
            if (event.keyCode in setOf(KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_DPAD_CENTER)) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.isLongPress) {
                        handler.removeCallbacks(parentHold); heldParentKey = null; showParentPin()
                    } else if (event.repeatCount == 0) {
                        heldParentKey = event.keyCode; handler.postDelayed(parentHold, 3000)
                    }
                } else if (event.action == KeyEvent.ACTION_UP && heldParentKey == event.keyCode) {
                    heldParentKey = null; handler.removeCallbacks(parentHold)
                    if(event.keyCode==KeyEvent.KEYCODE_DPAD_CENTER && childLibrary.visibility==View.VISIBLE) {
                        childLibrary.findFocus()?.performClick()
                    } else if(event.keyCode==KeyEvent.KEYCODE_DPAD_CENTER && latestSnapshot.live!=null && liveControls.visibility==View.VISIBLE) {
                        val focus=playerRoot.findFocus()
                        if(focus?.id in LIVE_BUTTON_IDS)focus.performClick()
                    }
                }
                return true
            }
            if (event.keyCode in setOf(KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_SEARCH,
                    KeyEvent.KEYCODE_ASSIST, KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_ALL_APPS,
                    KeyEvent.KEYCODE_APP_SWITCH)) return true
            if (event.keyCode == KeyEvent.KEYCODE_P && event.isCtrlPressed && event.isAltPressed) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) showParentPin()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (!retired && debugVisible) parentGate.touch()
    }

    override fun onResume() {
        super.onResume()
        if (retired) return
        foreground = true
        if (ownerReady) serviceRuntime?.attachDisplay(playerRoot.findViewById(R.id.playerView))
        if (!isPrivilegedKioskTask && checkPrivilegedRecovery()) return
        if (::deviceMode.isInitialized && modeSettings.childEnabled && !isPrivilegedKioskTask) {
            val snapshot = deviceMode.snapshot()
            if (snapshot.isDefaultHome && snapshot.recoveryAvailable && !parentGate.authorized()) deviceMode.startChildLockTask()
        }
        if (::debugRoot.isInitialized && debugVisible) renderModeUi()
    }

    override fun onStop() {
        serviceRuntime?.detachDisplay(playerRoot.findViewById(R.id.playerView), pause = true)
        super.onStop()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (retired) return
        parentDialog?.dismiss()
        showPlayer()
    }

    private fun handleParentBack() {
        if (!ownerReady) return
        if (parentDialog != null) parentDialog?.dismiss() else if (debugVisible) showPlayer()
        else if(latestSnapshot.live == null && (latestSnapshot.queueState.childScreen.enabled || hasApprovedChannels())) {
            if(childLibrary.visibility==View.VISIBLE) {
                if(latestSnapshot.queueState.currentItem!=null && latestSnapshot.queueState.intent!=dev.siyovush.parentcast.tv.queue.PlaybackIntent.STOP) {
                    childBrowseRequested=false;renderChildLibrary(latestSnapshot)
                }
            } else {
                childBrowseRequested=true
                if(latestSnapshot.queueState.intent==dev.siyovush.parentcast.tv.queue.PlaybackIntent.PLAY)coordinator.pauseResume()
                renderChildLibrary(latestSnapshot)
            }
        }
        // Leaving the player requires the authenticated Launcher exit, including when HOME is off.
    }

    override fun onBackPressed() { handleParentBack() }

    override fun onPause() {
        if (retired) { super.onPause(); return }
        foreground = false
        handler.removeCallbacks(parentHold)
        handler.removeCallbacks(privilegedRecoveryCheck)
        recoveryChecks = 0
        heldParentKey = null
        parentGate.lock()
        parentDialog?.dismiss()
        if (debugVisible) showPlayer()
        if (ownerReady) coordinator.savePosition()
        super.onPause()
    }

    private fun retirePlaybackOwner() {
        if (retired) return
        retired = true
        ownerReady = false
        foreground = false
        parentGate.lock()
        parentDialog?.dismiss()
        handler.removeCallbacksAndMessages(null)
        serviceRuntime?.unobserve(runtimeObserver)
        serviceRuntime?.detachDisplay(playerRoot.findViewById(R.id.playerView), pause = false)
        serviceRuntime = null
        if (serviceBound) { unbindService(serviceConnection); serviceBound = false }
        scope.cancel()
    }

    override fun onDestroy() {
        if (!retired) retirePlaybackOwner()
        if (activeActivity?.get() === this) activeActivity = null
        super.onDestroy()
    }

    private fun addLink() {
        if (!requireParent()) return
        try {
            val videoId = dev.siyovush.parentcast.tv.media.OnlineMediaIds.parseLink(linkInput.text.toString())
            coordinator.add(videoId)
            linkInput.text.clear()
            debugStatus.text = getString(R.string.debug_added, videoId)
        } catch (error: IllegalArgumentException) {
            debugStatus.setText(R.string.debug_invalid_link)
        }
    }

    private fun importSession() {
        if (!requireParent()) return
        try {
            val count = youTubeSession.importFromPrivateFile()
            coordinator.onSessionChanged()
            debugStatus.text = getString(R.string.debug_session_imported, count)
        } catch (error: Exception) {
            debugStatus.text = error.message ?: getString(R.string.debug_session_error)
        }
        renderSessionStatus()
    }

    private fun disableSession() {
        if (!requireParent()) return
        coordinator.stop()
        try {
            youTubeSession.disableAndDelete()
            debugStatus.text = getString(R.string.debug_session_deleted)
        } catch (error: Exception) {
            debugStatus.text = error.message ?: getString(R.string.debug_session_error)
        }
        renderSessionStatus()
    }

    private fun renderSessionStatus() {
        sessionStatus.setText(
            when {
                youTubeSession.isEnabled -> R.string.debug_session_enabled
                youTubeSession.hasStoredSession -> R.string.debug_session_file_ready
                else -> R.string.debug_session_disabled
            },
        )
    }

    private fun savePin() {
        if (pinSaving || !requireParent()) return
        val hasPin = pairingManager.hasPin()
        val currentPin = if (hasPin) pinInput.text.toString() else null
        val newPin = if (hasPin) newPinInput.text.toString() else pinInput.text.toString()
        if (!PinSecurity.isValidPin(newPin)) {
            pinSaveStatus.setText(R.string.debug_pin_invalid)
            return
        }
        pinSaving = true
        savePinButton.isEnabled = false
        pinInput.isEnabled = false
        newPinInput.isEnabled = false
        pinInput.text.clear()
        newPinInput.text.clear()
        pinSaveStatus.setText(R.string.debug_pin_saving)
        scope.launch {
            try {
                val saved = pairingManager.changePin(newPin, currentPin)
                if (!retired && !isDestroyed) {
                    pinSaveStatus.setText(if (saved) R.string.debug_pin_saved else R.string.debug_pin_wrong)
                    renderPinUi()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!retired && !isDestroyed) pinSaveStatus.setText(R.string.debug_pin_save_failed)
            } finally {
                pinSaving = false
                savePinButton.isEnabled = true
                pinInput.isEnabled = true
                newPinInput.isEnabled = true
            }
        }
    }

    private fun renderPinUi() {
        val hasPin = pairingManager.hasPin()
        pinInput.visibility = View.VISIBLE
        pinInput.setHint(if (hasPin) R.string.debug_current_pin_hint else R.string.debug_pin_hint)
        newPinInput.visibility = if (hasPin) View.VISIBLE else View.GONE
        savePinButton.visibility = View.VISIBLE
        savePinButton.setText(if (hasPin) R.string.debug_change_pin else R.string.debug_save_pin)
        renderDevices()
    }

    private fun renderDevices() {
        devicesContainer.removeAllViews()
        val devices = tokenStore.list().filter { it.revokedAtMs == 0L }
        if (devices.isEmpty()) {
            devicesContainer.addView(TextView(this).apply {
                text = "Нет сопряжённых устройств"
                setTextColor(0xFF9AA0A6.toInt())
            })
            return
        }
        devices.forEach { device ->
            devicesContainer.addView(Button(this).apply {
                text = getString(R.string.debug_revoke, device.label)
                setOnClickListener {
                    if (requireParent()) { tokenStore.revoke(device.deviceId); renderDevices() }
                }
            })
        }
    }

    private fun renderConnectInfo() {
        val runtime = serviceRuntime ?: return
        val urls = runtime.network.urls()
        panelStatus.text = if (runtime.serverError) "Пульт не удалось включить. Откройте приложение заново."
            else if (urls.isEmpty()) "Подключите приставку к домашнему Wi-Fi или кабелю."
            else "Пульт для телефона и компьютера:\n" + urls.joinToString("\n")
        val preferred = urls.getOrNull(if (urls.isEmpty()) 0 else panelUrlIndex % urls.size) ?: return
        val image = debugRoot.findViewById<android.widget.ImageView>(R.id.panelQr)
        if (image.tag != preferred) {
            val matrix = dev.siyovush.parentcast.tv.home.panelQrMatrix(preferred)
            image.contentDescription = "QR родительского пульта: $preferred"
            val pixels = IntArray(320 * 320) { i -> if (matrix[i % 320, i / 320]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
            image.setImageBitmap(android.graphics.Bitmap.createBitmap(pixels, 320, 320, android.graphics.Bitmap.Config.ARGB_8888))
            image.tag = preferred
        }
    }

    private fun panelText(hosts: Set<String>): String = hosts.joinToString("\n") { host ->
        if (host.contains(':')) "http://[$host]:$PANEL_PORT" else "http://$host:$PANEL_PORT"
    }

    private fun requireParent(): Boolean {
        if (!retired && debugVisible && parentGate.touch()) return true
        showPlayer()
        return false
    }

    private fun showParentPin() {
        if (!foreground || parentDialog != null) return
        parentGate.lock()
        val content = layoutInflater.inflate(R.layout.dialog_parent_pin, null)
        val input = content.findViewById<EditText>(R.id.pinGateInput)
        val confirmation = content.findViewById<EditText>(R.id.pinGateConfirm)
        val message = content.findViewById<TextView>(R.id.pinGateMessage)
        input.transformationMethod = PasswordTransformationMethod.getInstance()
        confirmation.transformationMethod = PasswordTransformationMethod.getInstance()
        val setup = !pairingManager.hasPin()
        confirmation.visibility = if (setup) View.VISIBLE else View.GONE
        var accepted = false
        val dialog = AlertDialog.Builder(this).setTitle(if (setup) "Создать родительский PIN" else "Вход родителя")
            .setView(content).setPositiveButton(if (setup) "Создать" else "Войти", null)
            .setNegativeButton("Отмена", null).create()
        parentDialog = dialog
        dialog.setOnDismissListener {
            input.text.clear(); confirmation.text.clear()
            if (!accepted) parentGate.lock()
            parentDialog = null
        }
        dialog.show()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pin = input.text.toString()
            val confirm = confirmation.text.toString()
            input.text.clear(); confirmation.text.clear()
            if (setup && (!PinSecurity.isValidPin(pin) || pin != confirm)) {
                message.text = "Нужны совпадающие PIN из 6–12 цифр."; return@setOnClickListener
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            message.text = "Проверка…"
            scope.launch {
                val result = withContext(Dispatchers.Default) {
                    if (setup && !pairingManager.createPin(pin)) ParentAccessResult.DENIED
                    else parentGate.authenticate(pin)
                }
                if (parentDialog !== dialog || !foreground) return@launch
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                if (result == ParentAccessResult.GRANTED && parentGate.authorized()) {
                    accepted = true
                    dialog.dismiss()
                    showDebug()
                } else {
                    message.text = when (result) {
                        ParentAccessResult.THROTTLED -> "Лимит попыток. Повторите позже (до 10 минут)."
                        ParentAccessResult.STORAGE_ERROR -> "Ошибка сохранения защиты; вход закрыт."
                        else -> "PIN не принят."
                    }
                }
            }
        }
    }

    private fun configureParentModeControls() {
        debugRoot.findViewById<Button>(R.id.selectHomeButton).setOnClickListener {
            if (!requireParent()) return@setOnClickListener
            if (isPrivilegedKioskTask) { debugStatus.text = "Сначала завершите системный kiosk по PIN."; return@setOnClickListener }
            modeAction { deviceMode.requestHomeSelection() }
        }
        debugRoot.findViewById<Button>(R.id.childModeButton).setOnClickListener {
            if (requireParent()) onParentChildModeToggle()
        }
        debugRoot.findViewById<Button>(R.id.restoreLauncherButton).setOnClickListener {
            if (requireParent()) onParentRestoreLauncher()
        }
        debugRoot.findViewById<Button>(R.id.privilegedTrialButton).setOnClickListener {
            if (!requireParent() || isPrivilegedKioskTask) return@setOnClickListener
            val requirements = currentPrivilegedRequirements()
            val mode = currentDeviceMode().lockTaskMode
            if (!requirements.isSystemApp || !privilegedCandidateDeclared()) {
                debugStatus.text = "Системная установка не подтверждена. Пробный kiosk не запущен."; return@setOnClickListener
            }
            if (!privilegedTrial.authorizeEntry(parentGate.authorized(), requirements, mode)) {
                debugStatus.text = "Нет условий для безопасного системного сеанса."; return@setOnClickListener
            }
            showPlayer()
            try {
                startActivity(android.content.Intent().setComponent(android.content.ComponentName(packageName,
                    "dev.siyovush.parentcast.tv.ui.PrivilegedKioskActivity"))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
            } catch (_: Exception) {
                privilegedTrial.clearEntry()
                android.widget.Toast.makeText(this,
                    "Системный kiosk не запущен. Повторите вход родителя для проверки.",
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
        debugRoot.findViewById<CheckBox>(R.id.autoResumeAfterBoot).setOnCheckedChangeListener { _, checked ->
            if (!renderingMode && requireParent()) {
                try { modeSettings.autoResumeAfterBoot = checked }
                catch (_: Exception) { debugStatus.text = "Не удалось сохранить автопродолжение."; renderModeUi(); return@setOnCheckedChangeListener }
                debugStatus.text = "Автопродолжение сохранённого PLAY при следующем запуске: " + if (checked) "включено" else "выключено (восстановится PAUSE)"
            }
        }
    }

    protected open fun onParentChildModeToggle() {
        val snapshot = deviceMode.snapshot()
        if (!snapshot.recoveryAvailable || !snapshot.isDefaultHome) {
            debugStatus.text = "Сначала проверьте возврат Launcher и выберите ParentCast HOME."; return
        }
        if (!persistChildMode(!modeSettings.childEnabled)) return
        if (modeSettings.childEnabled) {
            val result = deviceMode.startChildLockTask()
            renderModeUi()
            debugStatus.text = result.message
            showPlayer()
        } else modeAction { deviceMode.stopChildLockTask() }
    }

    protected open fun onParentRestoreLauncher() {
        if (!disarmChildAndStop()) return
        val result = deviceMode.restoreOriginalLauncher()
        if (!result.success) { debugStatus.text = result.message; renderModeUi() }
    }

    protected fun disarmChildAndStop(): Boolean {
        if (!persistChildMode(false)) return false
        try { coordinator.stop() } catch (_: Exception) {
            debugStatus.text = "Не удалось сохранить STOP; выход пока не подтверждён."; return false
        }
        return true
    }

    protected fun currentDeviceMode() = deviceMode.snapshot()

    protected fun currentPrivilegedRequirements(): PrivilegedModeRequirements {
        val snapshot = currentDeviceMode()
        return PrivilegedModeRequirements(
            isSystemApp = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0,
            pinConfigured = ::pairingManager.isInitialized && pairingManager.hasPin(), recoveryAvailable = snapshot.recoveryAvailable,
            isParentCastHome = snapshot.isDefaultHome, isForeground = foreground,
        )
    }

    private fun privilegedCandidateDeclared(): Boolean = try {
        packageManager.getActivityInfo(android.content.ComponentName(packageName,
            "dev.siyovush.parentcast.tv.ui.PrivilegedKioskActivity"), 0)
        true
    } catch (_: android.content.pm.PackageManager.NameNotFoundException) { false }

    private fun checkPrivilegedRecovery(): Boolean {
        if (isPrivilegedKioskTask || !privilegedTrial.hasPendingRecovery()) return false
        if (privilegedTrial.consumeRecovery(currentDeviceMode().lockTaskMode, foreground)) {
            recoveryChecks = 0
            onParentRestoreLauncher()
        } else if (foreground && ++recoveryChecks < 30) {
            handler.postDelayed(privilegedRecoveryCheck, 100)
        }
        return true
    }

    private fun persistChildMode(enabled: Boolean): Boolean = try {
        modeSettings.childEnabled = enabled
        true
    } catch (_: Exception) {
        debugStatus.text = "Не удалось сохранить режим. Переключение не выполнено."
        false
    }

    private fun modeAction(action: () -> dev.siyovush.parentcast.tv.kiosk.ModeResult) {
        try { debugStatus.text = action().message } catch (_: Exception) { debugStatus.text = "Android отклонил изменение режима." }
        renderModeUi()
    }

    private fun renderModeUi() {
        val snapshot = deviceMode.snapshot()
        debugRoot.findViewById<TextView>(R.id.modeStatus).text = buildString {
            if (recoveryCaptureFailed) append("Не удалось сохранить возврат Launcher. Изменение HOME пока запрещено.\n")
            append("HOME: ").append(if (snapshot.isDefaultHome) "ParentCast" else snapshot.homeResolver ?: "не выбран")
            append("\nВозврат: ").append(snapshot.originalLauncher ?: "не сохранён")
            append("\nДетский просмотр: ").append(if (modeSettings.childEnabled) "включён" else "выключен")
            append("\n")
            append(when (snapshot.lockTaskMode) {
                ManagedLockTaskMode.LOCKED -> "Настоящий Lock Task подтверждён Android."
                ManagedLockTaskMode.PINNED -> "Screen pinning — не полноценная блокировка."
                ManagedLockTaskMode.NONE -> if (snapshot.lockTaskPermitted || snapshot.ownDeviceOwner) "Lock Task разрешён DPC, пока не активен."
                    else "LOCKED сейчас не подтверждён: системные пути выхода остаются. HOME + PIN защищают только интерфейс ParentCast."
            })
        }
        debugRoot.findViewById<Button>(R.id.privilegedTrialButton).apply {
            visibility = if (!isPrivilegedKioskTask && privilegedCandidateDeclared()) View.VISIBLE else View.GONE
            isEnabled = currentPrivilegedRequirements().isSystemApp
        }
        debugRoot.findViewById<Button>(R.id.selectHomeButton).isEnabled = !isPrivilegedKioskTask
        debugRoot.findViewById<Button>(R.id.childModeButton).text = if (isPrivilegedKioskTask) "Завершить системный kiosk" else if (modeSettings.childEnabled) "Выключить детский просмотр" else "Включить детский просмотр (HOME + PIN)"
        renderingMode = true
        debugRoot.findViewById<CheckBox>(R.id.autoResumeAfterBoot).isChecked = modeSettings.autoResumeAfterBoot
        renderingMode = false
    }

    private fun showDebug() {
        if (!parentGate.authorized()) return
        debugVisible = true
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(debugRoot)
        renderPinUi()
        renderModeUi()
        render(latestSnapshot)
    }

    private fun showPlayer() {
        parentGate.lock()
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        pinInput.text.clear()
        newPinInput.text.clear()
        debugVisible = false
        setContentView(playerRoot)
        render(latestSnapshot)
    }

    private fun render(snapshot: CoordinatorSnapshot) {
        latestSnapshot = snapshot
        if (!ownerReady || retired) return
        if(snapshot.queueState.intent==dev.siyovush.parentcast.tv.queue.PlaybackIntent.PLAY)childBrowseRequested=false
        val playerMessage = when (snapshot.status) {
            PlaybackStatus.IDLE -> getString(R.string.player_waiting)
            PlaybackStatus.WAITING_FOR_SESSION -> getString(R.string.player_waiting_session)
            PlaybackStatus.LOADING -> if (preparedLibrary.snapshot().enabled) "Подготавливаем программу…" else getString(R.string.player_loading)
            PlaybackStatus.BUFFERING -> if (snapshot.localPlayback) null else getString(R.string.player_buffering)
            PlaybackStatus.PLAYING -> null
            PlaybackStatus.PAUSED -> getString(R.string.player_paused)
            PlaybackStatus.STOPPED -> getString(R.string.player_stopped)
            PlaybackStatus.ENDED -> getString(R.string.player_ended)
            PlaybackStatus.ERROR -> getString(R.string.player_error)
        }
        playerStatus.visibility = if (playerMessage == null) View.GONE else View.VISIBLE
        playerStatus.text = playerMessage.orEmpty()

        val live = snapshot.live
        val liveControlsWereVisible = liveControls.visibility == View.VISIBLE
        val focusedBefore = playerRoot.findFocus()?.id
        liveControls.visibility = if (live == null) View.GONE else View.VISIBLE
        if (live != null) {
            val channelName = serviceRuntime?.iptv?.catalog?.channel(live.spec.channelKey)?.name ?: live.spec.channelKey
            liveTitle.text = buildString {
                append("Прямой эфир: ");append(channelName)
                append("\n");append(debugStatusText(snapshot))
                if (snapshot.diagnostics.isNotBlank()) { append("\n");append(snapshot.diagnostics) }
                if (snapshot.error != null) { append("\n");append(errorStatusText(snapshot)) }
            }
            livePauseResume.text = if (live.intent == dev.siyovush.parentcast.tv.queue.PlaybackIntent.PLAY) "Пауза" else "Смотреть"
        }
        if (live != null && !liveControlsWereVisible) {
            livePauseResume.requestFocus()
        } else if (live == null && liveControlsWereVisible && focusedBefore in LIVE_BUTTON_IDS) {
            playerRoot.findViewById<View>(R.id.playerView).requestFocus()
        }

        debugStatus.text = debugStatusText(snapshot)
        renderSessionStatus()
        storageWarning.visibility = if (snapshot.storageWarning) View.VISIBLE else View.GONE
        val current = snapshot.queueState.currentItem
        currentItem.text = if (live != null) {
            "Прямой эфир: ${serviceRuntime?.iptv?.catalog?.channel(live.spec.channelKey)?.name ?: live.spec.channelKey}"
        } else if (current == null) {
            getString(R.string.debug_empty)
        } else {
            buildString {
                append("Текущий ${snapshot.queueState.currentIndex + 1}/${snapshot.queueState.items.size}: ")
                append(current.videoId)
                if (snapshot.currentTitle.isNotBlank()) {
                    append("\n")
                    append(snapshot.currentTitle)
                }
            }
        }
        diagnostics.text = snapshot.diagnostics
        renderQueue(snapshot)
        renderChildLibrary(snapshot)
    }

    private fun renderChildLibrary(snapshot:CoordinatorSnapshot) {
        val q=snapshot.queueState
        val channels=approvedChannelCards(serviceRuntime?.iptv?.catalog ?: dev.siyovush.parentcast.tv.iptv.IptvCatalog.Empty)
        childLibrary.renderChannels(channels)
        val show=!debugVisible && snapshot.live==null && (q.childScreen.enabled || channels.isNotEmpty()) &&
            (childBrowseRequested || q.intent==dev.siyovush.parentcast.tv.queue.PlaybackIntent.STOP || q.finished || q.items.isEmpty())
        val appeared=show && childLibrary.visibility!=View.VISIBLE
        childLibrary.visibility=if(show)View.VISIBLE else View.GONE
        if(!q.childScreen.enabled && channels.isEmpty())childBrowseRequested=false
        if(!show)return
        val allowed=q.childScreen.groupIds.toSet()
        childLibrary.render(q.groups.filter { it.id in allowed }.map { group ->
            val first=if(q.activeGroupId==group.id && !q.finished && q.positionMs>0)q.currentItem?.videoId else group.videoIds.firstOrNull()
            ChildPlaylistCard(group.id,group.name,group.videoIds.count { preparedLibrary.mediaReadiness(it)=="READY" },group.videoIds.size,
                first!=null && preparedLibrary.mediaReadiness(first)=="READY",group.coverImageId ?: group.coverVideoId ?: group.videoIds.first())
        })
        if(appeared)childLibrary.focusFirst()
    }

    private fun openChildChannel(spec: dev.siyovush.parentcast.tv.iptv.LiveStreamSpec) {
        if(!ownerReady || debugVisible || retired)return
        val runtime=serviceRuntime ?: return
        if(!runtime.iptv.isApproved(spec)) {
            android.widget.Toast.makeText(this,"Этот поток не разрешён родителем.",android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        childBrowseRequested=false
        coordinator.playLive(spec)
    }

    private fun hasApprovedChannels():Boolean =
        serviceRuntime?.iptv?.catalog?.childVisibleChannels?.isNotEmpty() == true

    private fun openChildGroup(id:String) {
        if(!ownerReady || debugVisible || retired)return
        val q=coordinator.currentSnapshot().queueState
        if(!q.childScreen.enabled || id !in q.childScreen.groupIds)return
        val group=q.groups.find { it.id==id } ?: return
        val resume=q.activeGroupId==id && !q.finished && q.positionMs>0
        val item=if(resume)q.currentItem else q.items.find { it.videoId==group.videoIds.first() }
        if(item==null || item.videoId !in group.videoIds || preparedLibrary.mediaReadiness(item.videoId)!="READY") {
            android.widget.Toast.makeText(this,"Программа ещё готовится. Выберите другую или попросите родителя.",android.widget.Toast.LENGTH_SHORT).show();return
        }
        childBrowseRequested=false
        // Selecting a child programme also clears a parent's one-off next-video override.
        // Otherwise a pending video outside the approved programme could play at its end.
        coordinator.selectQueued(item.queueItemId,q.version,if(resume)q.positionMs else 0,true,
            "child-"+java.util.UUID.randomUUID(),"child-select:$id:${item.videoId}:${q.version}",id)
    }

    private fun renderQueue(snapshot: CoordinatorSnapshot) {
        val structure = snapshot.queueState.items to snapshot.queueState.currentIndex
        if (structure == renderedQueue) return
        renderedQueue = structure
        queueContainer.removeAllViews()
        if (snapshot.queueState.items.isEmpty()) {
            queueContainer.addView(TextView(this).apply {
                setText(R.string.debug_empty)
                setTextColor(0xFFE8EAED.toInt())
                textSize = 18f
            })
            return
        }
        snapshot.queueState.items.forEachIndexed { index, item ->
            if (index > snapshot.queueState.currentIndex) {
                queueContainer.addView(Button(this).apply {
                    text = getString(R.string.debug_delete, index + 1, item.videoId)
                    setOnClickListener { if (requireParent()) coordinator.deletePending(item.queueItemId) }
                })
            } else {
                queueContainer.addView(TextView(this).apply {
                    val marker = if (index == snapshot.queueState.currentIndex) " — текущий" else " — завершён"
                    text = "${index + 1}. ${item.videoId}$marker"
                    setTextColor(0xFFE8EAED.toInt())
                    textSize = 18f
                })
            }
        }
    }

    private fun debugStatusText(snapshot: CoordinatorSnapshot): String = when (snapshot.status) {
        PlaybackStatus.IDLE -> "Очередь пуста"
        PlaybackStatus.WAITING_FOR_SESSION -> "Ожидание включения сессии; сохранённое состояние не изменено"
        PlaybackStatus.LOADING -> "Получение потока через extractor…"
        PlaybackStatus.BUFFERING -> "Плеер готовит дорожки…"
        PlaybackStatus.PLAYING -> "Первый кадр показан; плеер воспроизводит"
        PlaybackStatus.PAUSED -> "Пауза; позиция сохранена"
        PlaybackStatus.STOPPED -> "Остановлено; автозапуска нет"
        PlaybackStatus.ENDED -> "Очередь завершена; автоподбора нет"
        PlaybackStatus.ERROR -> errorStatusText(snapshot)
    }

    private fun errorStatusText(snapshot: CoordinatorSnapshot): String {
        if (snapshot.error?.diagnostic?.contains("FILE_DAMAGED") == true)
            return "Скачанный файл повреждён. Повторно подготовьте ролик в родительском пульте."
        val summary = when (snapshot.error?.kind) {
            PlaybackErrorKind.INVALID_LINK -> getString(R.string.debug_invalid_link)
            PlaybackErrorKind.UNAVAILABLE -> "Ошибка: ролик недоступен"
            PlaybackErrorKind.UNSUPPORTED -> "Ошибка: тип ролика или поток не поддерживается"
            PlaybackErrorKind.NETWORK -> "Ошибка сети. Проверьте соединение и нажмите «Играть»."
            PlaybackErrorKind.EXTRACTOR -> "Ошибка extractor или ограничение сервиса"
            PlaybackErrorKind.DECODER -> "Ошибка декодера устройства"
            PlaybackErrorKind.PLAYBACK, null -> "Ошибка воспроизведения"
        }
        val diagnostic = snapshot.error?.diagnostic.orEmpty()
        return if (diagnostic.isBlank()) summary else "$summary\n$diagnostic"
    }

    companion object {
        internal val privilegedTrial = PrivilegedTrialSession(android.os.SystemClock::elapsedRealtime)
        private var activeActivity: WeakReference<MainActivity>? = null
        private const val SAVE_INTERVAL_MS = 5_000L
        private const val PANEL_PORT = 8765
        private val LIVE_BUTTON_IDS = setOf(R.id.livePauseResume, R.id.liveStop, R.id.liveReturnVideo)
    }
}

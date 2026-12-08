package com.pocketcam.camera.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.LifecycleService
import com.pocketcam.camera.MainActivity
import com.pocketcam.camera.R
import com.pocketcam.camera.model.CameraLens
import com.pocketcam.camera.model.ConnectionStatus
import com.pocketcam.camera.model.OrientationMode
import com.pocketcam.camera.model.StreamSource
import com.pocketcam.camera.model.StreamState
import com.pocketcam.camera.model.VideoQualityPreset
import com.pocketcam.camera.signaling.SignalingClient
import com.pocketcam.camera.util.Prefs
import com.pocketcam.camera.webrtc.CameraXWebRtcManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.EglBase
import org.webrtc.SurfaceViewRenderer

class CameraStreamService : LifecycleService() {

    companion object {
        const val ACTION_START = "com.pocketcam.camera.action.START"
        const val ACTION_STOP = "com.pocketcam.camera.action.STOP"
        const val ACTION_SWITCH_SOURCE = "com.pocketcam.camera.action.SWITCH_SOURCE"
        const val EXTRA_SERVER_URL = "extra_server_url"
        const val EXTRA_ROOM_ID = "extra_room_id"
        const val EXTRA_PIN = "extra_pin"
        const val EXTRA_PIN_ENABLED = "extra_pin_enabled"
        const val EXTRA_AUTH_TOKEN = "extra_auth_token"
        const val EXTRA_DEVICE_ID = "extra_device_id"
        const val EXTRA_DEVICE_NAME = "extra_device_name"
        const val EXTRA_SOURCE = "extra_source"
        const val EXTRA_PROJECTION_DATA = "extra_projection_data"

        private const val CHANNEL_ID = "pocketcam_stream_channel"
        private const val NOTIFICATION_ID = 1001
    }

    inner class LocalBinder : Binder() {
        fun getService(): CameraStreamService = this@CameraStreamService
    }

    private val binder = LocalBinder()
    private val _state = MutableStateFlow(StreamState())
    val state: StateFlow<StreamState> = _state.asStateFlow()

    private var webRtcManager: CameraXWebRtcManager? = null
    private var signalingClient: SignalingClient? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var pendingRenderer: SurfaceViewRenderer? = null
    private var batteryReceiverRegistered = false
    private var networkCallbackRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            signalingClient?.reconnectNow()
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL

            _state.update { it.copy(batteryLevel = pct, isCharging = charging) }
            broadcastStatusUpdate()
        }
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        batteryReceiverRegistered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> stopStreaming()
            ACTION_START -> {
                val serverUrl = intent.getStringExtra(EXTRA_SERVER_URL).orEmpty()
                val roomId = intent.getStringExtra(EXTRA_ROOM_ID).orEmpty()
                val pin = intent.getStringExtra(EXTRA_PIN).orEmpty()
                val pinEnabled = intent.getBooleanExtra(EXTRA_PIN_ENABLED, true)
                val authToken = intent.getStringExtra(EXTRA_AUTH_TOKEN).orEmpty()
                val deviceId = intent.getStringExtra(EXTRA_DEVICE_ID).orEmpty()
                val deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME).orEmpty()
                val source = if (intent.getStringExtra(EXTRA_SOURCE) == "screen") {
                    StreamSource.SCREEN
                } else {
                    StreamSource.CAMERA
                }
                val projectionData = IntentCompat.getParcelableExtra(
                    intent,
                    EXTRA_PROJECTION_DATA,
                    Intent::class.java
                )
                startStreaming(
                    serverUrl = serverUrl,
                    roomId = roomId,
                    pin = pin,
                    pinEnabled = pinEnabled,
                    initialSource = source,
                    projectionData = projectionData,
                    authToken = authToken,
                    deviceId = deviceId,
                    deviceName = deviceName
                )
            }
            ACTION_SWITCH_SOURCE -> {
                val source = if (intent.getStringExtra(EXTRA_SOURCE) == "screen") {
                    StreamSource.SCREEN
                } else {
                    StreamSource.CAMERA
                }
                val projectionData = IntentCompat.getParcelableExtra(
                    intent,
                    EXTRA_PROJECTION_DATA,
                    Intent::class.java
                )
                switchSource(source, projectionData)
            }
        }
        return START_NOT_STICKY
    }

    private fun switchSource(source: StreamSource, projectionData: Intent?) {
        val manager = webRtcManager ?: return
        val current = _state.value
        if (source == StreamSource.SCREEN) {
            if (projectionData == null) return
            RemoteTouchBridge.setAllowed(true)
            startForegroundInternal("Sharing Screen • ${current.roomId}", StreamSource.SCREEN)
            manager.switchToScreen(projectionData)
        } else {
            RemoteTouchBridge.setAllowed(false)
            startForegroundInternal("Live • ${current.roomId}", StreamSource.CAMERA)
            manager.switchToCamera()
        }
    }

    fun startStreaming(
        serverUrl: String,
        roomId: String,
        pin: String,
        pinEnabled: Boolean,
        initialSource: StreamSource = StreamSource.CAMERA,
        projectionData: Intent? = null,
        authToken: String = "",
        deviceId: String = "",
        deviceName: String = ""
    ) {
        if (serverUrl.isBlank() || roomId.isBlank()) {
            _state.update {
                it.copy(
                    status = ConnectionStatus.ERROR,
                    errorMessage = "Server URL and Room ID are required."
                )
            }
            return
        }
        if (initialSource == StreamSource.SCREEN && projectionData == null) {
            _state.update {
                it.copy(
                    status = ConnectionStatus.ERROR,
                    errorMessage = "Screen sharing permission is required."
                )
            }
            return
        }

        // Tear down any existing session cleanly before restarting
        teardownSessionOnly()

        val httpBase = Prefs.normalizeHttpBaseUrl(serverUrl)
        val wsUrl = Prefs.toWebSocketUrl(serverUrl)
        val viewerUrl = "$httpBase/watch/$roomId"
        val pinHash = if (pinEnabled && pin.isNotBlank()) {
            Prefs.sha256Hex("$roomId:$pin")
        } else {
            ""
        }

        val initialQuality = Prefs.getVideoQuality(applicationContext)
        val initialOrientation = Prefs.getOrientationMode(applicationContext)
        _state.update {
            it.copy(
                status = ConnectionStatus.CONNECTING,
                source = initialSource,
                serverUrl = httpBase,
                roomId = roomId,
                viewerUrl = viewerUrl,
                pinEnabled = pinEnabled,
                videoQuality = initialQuality,
                orientationMode = initialOrientation,
                exposureIndex = 0,
                talkbackActive = false,
                remoteControlEnabled = RemoteTouchBridge.isActive(),
                viewerCount = 0,
                errorMessage = null
            )
        }
        RemoteTouchBridge.setAllowed(initialSource == StreamSource.SCREEN)

        val startMsg = if (initialSource == StreamSource.SCREEN) {
            "Starting screen share ($roomId)..."
        } else {
            "Starting camera stream ($roomId)..."
        }
        startForegroundInternal(startMsg, initialSource)
        acquireLocks()

        val manager = CameraXWebRtcManager(
            context = applicationContext,
            lifecycleOwner = this,
            callbacks = object : CameraXWebRtcManager.Callbacks {
                override fun onCameraStateUpdated(
                    source: StreamSource,
                    lens: CameraLens,
                    torchEnabled: Boolean,
                    hasFlash: Boolean,
                    zoomRatio: Float,
                    minZoom: Float,
                    maxZoom: Float,
                    micEnabled: Boolean,
                    videoQuality: VideoQualityPreset,
                    orientationMode: OrientationMode,
                    exposureIndex: Int,
                    minExposure: Int,
                    maxExposure: Int,
                    talkbackActive: Boolean
                ) {
                    _state.update {
                        it.copy(
                            source = source,
                            lens = lens,
                            torchEnabled = torchEnabled,
                            hasFlash = hasFlash,
                            zoomRatio = zoomRatio,
                            minZoom = minZoom,
                            maxZoom = maxZoom,
                            micEnabled = micEnabled,
                            videoQuality = videoQuality,
                            orientationMode = orientationMode,
                            exposureIndex = exposureIndex,
                            minExposure = minExposure,
                            maxExposure = maxExposure,
                            talkbackActive = talkbackActive
                        )
                    }
                    val st = _state.value
                    if (st.status == ConnectionStatus.LIVE) {
                        val prefix = if (source == StreamSource.SCREEN) "Screen Share" else "Live"
                        updateNotification("$prefix • ${st.roomId} • ${st.viewerCount} watching")
                    }
                    broadcastStatusUpdate()
                }

                override fun onSendSignal(viewerId: String, payload: JSONObject) {
                    signalingClient?.sendSignal(viewerId, payload)
                }

                override fun onRemoteControlCommand(viewerId: String, command: JSONObject) {
                    handleRemoteCommand(viewerId, command)
                }

                override fun onViewerDataChannelOpen(viewerId: String) {
                    sendStatusToViewer(viewerId)
                }

                override fun onScreenProjectionStopped() {
                    stopStreaming()
                }

                override fun onError(message: String) {
                    _state.update {
                        it.copy(status = ConnectionStatus.ERROR, errorMessage = message)
                    }
                }
            }
        )
        webRtcManager = manager
        manager.setCustomTurnServer(
            Prefs.getCustomTurnUrl(applicationContext),
            Prefs.getCustomTurnUsername(applicationContext),
            Prefs.getCustomTurnPassword(applicationContext)
        )
        manager.startCapture(initialSource, projectionData, initialQuality, initialOrientation)
        pendingRenderer?.let { renderer ->
            manager.attachLocalRenderer(renderer)
        }

        val resolvedDeviceName = deviceName.trim().ifBlank {
            Prefs.getDeviceLabel(applicationContext)
        }
        val resolvedDeviceId = deviceId.trim().ifBlank {
            Prefs.getOrCreateDeviceId(applicationContext)
        }
        val resolvedAuthToken = authToken.trim().ifBlank {
            Prefs.getAuthToken(applicationContext)
        }
        val cameraSecret = Prefs.getOrCreateCameraSecret(applicationContext)

        val signaling = SignalingClient(
            wsUrl = wsUrl,
            roomId = roomId,
            pinHash = pinHash,
            deviceName = resolvedDeviceName,
            cameraSecret = cameraSecret,
            authToken = resolvedAuthToken,
            deviceId = resolvedDeviceId,
            listener = object : SignalingClient.Listener {
                override fun onConnectedAndRegistered(iceServersJson: JSONArray, viewerCount: Int) {
                    webRtcManager?.updateIceServers(iceServersJson)
                    _state.update {
                        it.copy(
                            status = ConnectionStatus.LIVE,
                            viewerCount = viewerCount,
                            errorMessage = null
                        )
                    }
                    val prefix = if (_state.value.source == StreamSource.SCREEN) "Screen Share" else "Live"
                    updateNotification("$prefix • $roomId • $viewerCount watching")
                }

                override fun onViewerJoined(viewerId: String, viewerCount: Int) {
                    _state.update { it.copy(viewerCount = viewerCount) }
                    val prefix = if (_state.value.source == StreamSource.SCREEN) "Screen Share" else "Live"
                    updateNotification("$prefix • $roomId • $viewerCount watching")
                    webRtcManager?.createOfferForViewer(viewerId)
                }

                override fun onViewerLeft(viewerId: String, viewerCount: Int) {
                    webRtcManager?.removeViewer(viewerId)
                    _state.update { it.copy(viewerCount = viewerCount) }
                    val prefix = if (_state.value.source == StreamSource.SCREEN) "Screen Share" else "Live"
                    updateNotification("$prefix • $roomId • $viewerCount watching")
                    broadcastStatusUpdate()
                }

                override fun onSignal(fromId: String, payload: JSONObject) {
                    webRtcManager?.handleViewerSignal(fromId, payload)
                }

                override fun onControl(fromId: String, payload: JSONObject) {
                    handleRemoteCommand(fromId, payload)
                }

                override fun onFatalError(message: String) {
                    if (message.contains("session expired", ignoreCase = true) ||
                        message.contains("unlinked", ignoreCase = true) ||
                        message.contains("does not match", ignoreCase = true)
                    ) {
                        Prefs.clearAuthSession(applicationContext)
                    }
                    _state.update {
                        it.copy(status = ConnectionStatus.ERROR, errorMessage = message)
                    }
                    stopStreaming(preserveError = true)
                }

                override fun onDisconnected(willRetry: Boolean) {
                    if (willRetry) {
                        val hasLiveMedia = webRtcManager?.hasActiveMediaPeers() == true
                        _state.update {
                            it.copy(
                                status = if (hasLiveMedia) ConnectionStatus.LIVE else ConnectionStatus.CONNECTING,
                                errorMessage = if (hasLiveMedia) null else "Reconnecting to signaling server..."
                            )
                        }
                        if (!hasLiveMedia) {
                            updateNotification("Reconnecting • $roomId...")
                        }
                    }
                }
            }
        )
        signalingClient = signaling
        signaling.connect()
    }

    private fun handleRemoteCommand(viewerId: String, command: JSONObject) {
        when (command.optString("action")) {
            "switch_camera" -> webRtcManager?.switchCamera()
            "toggle_torch" -> webRtcManager?.setTorch(command.optBoolean("enabled", false))
            "set_zoom" -> {
                val ratio = command.optDouble("ratio", 1.0).toFloat()
                webRtcManager?.setZoom(ratio)
            }
            "set_mic" -> webRtcManager?.setMicEnabled(command.optBoolean("enabled", true))
            "set_quality" -> {
                val preset = VideoQualityPreset.fromId(command.optString("quality"))
                setVideoQuality(preset)
            }
            "set_orientation" -> {
                val mode = OrientationMode.fromId(command.optString("mode"))
                setOrientationMode(mode)
            }
            "set_exposure" -> {
                val idx = command.optInt("index", 0)
                webRtcManager?.setExposureIndex(idx)
            }
            "tap_focus" -> {
                val nx = command.optDouble("nx", 0.5).toFloat()
                val ny = command.optDouble("ny", 0.5).toFloat()
                if (nx in 0f..1f && ny in 0f..1f) {
                    webRtcManager?.tapFocus(nx, ny)
                }
            }
            "set_talkback" -> {
                val enabled = command.optBoolean("enabled", false)
                webRtcManager?.setViewerTalkback(viewerId, enabled)
            }
            "renegotiate" -> {
                val iceRestart = command.optBoolean("iceRestart", false)
                webRtcManager?.renegotiateForViewer(viewerId, iceRestart)
            }
            "request_status" -> sendStatusToViewer(viewerId)
            "touch_tap" -> {
                if (_state.value.source == StreamSource.SCREEN) {
                    val nx = command.optDouble("nx", -1.0).toFloat()
                    val ny = command.optDouble("ny", -1.0).toFloat()
                    if (nx in 0f..1f && ny in 0f..1f) {
                        RemoteTouchBridge.performTap(nx, ny)
                    }
                }
            }
            "touch_swipe" -> {
                if (_state.value.source == StreamSource.SCREEN) {
                    val x1 = command.optDouble("x1", -1.0).toFloat()
                    val y1 = command.optDouble("y1", -1.0).toFloat()
                    val x2 = command.optDouble("x2", -1.0).toFloat()
                    val y2 = command.optDouble("y2", -1.0).toFloat()
                    val durationMs = command.optLong("durationMs", 260L)
                    if (x1 in 0f..1f && y1 in 0f..1f && x2 in 0f..1f && y2 in 0f..1f) {
                        RemoteTouchBridge.performSwipe(x1, y1, x2, y2, durationMs)
                    }
                }
            }
            "nav_action" -> {
                if (_state.value.source == StreamSource.SCREEN) {
                    val btn = command.optString("button")
                    RemoteTouchBridge.performSystemButton(btn)
                }
            }
            "input_text" -> {
                if (_state.value.source == StreamSource.SCREEN) {
                    val text = command.optString("text", "")
                    if (text.isNotEmpty()) {
                        RemoteTouchBridge.inputText(text)
                    }
                }
            }
        }
    }

    private fun buildStatusJson(): JSONObject {
        val st = _state.value
        val remoteActive = RemoteTouchBridge.isActive()
        return JSONObject()
            .put("action", "status")
            .put("source", if (st.source == StreamSource.SCREEN) "screen" else "camera")
            .put("lens", if (st.lens == CameraLens.BACK) "back" else "front")
            .put("torchEnabled", st.torchEnabled)
            .put("hasFlash", st.hasFlash)
            .put("zoomRatio", st.zoomRatio.toDouble())
            .put("minZoom", st.minZoom.toDouble())
            .put("maxZoom", st.maxZoom.toDouble())
            .put("micEnabled", st.micEnabled)
            .put("quality", st.videoQuality.id)
            .put("orientationMode", st.orientationMode.id)
            .put("exposureIndex", st.exposureIndex)
            .put("minExposure", st.minExposure)
            .put("maxExposure", st.maxExposure)
            .put("talkbackActive", st.talkbackActive)
            .put("talkbackSupported", true)
            .put("remoteControlSupported", RemoteTouchBridge.isSupported())
            .put("remoteControlEnabled", remoteActive)
            .put("batteryLevel", st.batteryLevel)
            .put("isCharging", st.isCharging)
            .put("viewerCount", st.viewerCount)
            .put("streaming", st.status == ConnectionStatus.LIVE)
    }

    fun refreshRemoteControlStatus() {
        val active = RemoteTouchBridge.isActive()
        _state.update { it.copy(remoteControlEnabled = active) }
        if (_state.value.status == ConnectionStatus.LIVE) {
            broadcastStatusUpdate()
        }
    }

    private fun sendStatusToViewer(viewerId: String) {
        val status = buildStatusJson()
        val sentOverDc = webRtcManager?.sendStatusToViewer(viewerId, status) == true
        if (!sentOverDc) {
            signalingClient?.sendControlStatus(status, viewerId)
        }
    }

    private fun broadcastStatusUpdate() {
        val status = buildStatusJson()
        webRtcManager?.broadcastStatusDataChannel(status)
        signalingClient?.sendControlStatus(status)
    }

    fun getEglContext(): EglBase.Context? = webRtcManager?.eglBase?.eglBaseContext

    fun attachLocalRenderer(renderer: SurfaceViewRenderer) {
        pendingRenderer = renderer
        webRtcManager?.attachLocalRenderer(renderer)
    }

    fun detachLocalRenderer(renderer: SurfaceViewRenderer) {
        if (pendingRenderer === renderer) {
            pendingRenderer = null
        }
        webRtcManager?.detachLocalRenderer(renderer)
    }

    fun switchCamera() = webRtcManager?.switchCamera()
    fun toggleTorch() = webRtcManager?.setTorch(!_state.value.torchEnabled)
    fun toggleMic() = webRtcManager?.setMicEnabled(!_state.value.micEnabled)

    fun captureSnapshotDataUrl(onResult: (String?) -> Unit) {
        val manager = webRtcManager
        if (manager == null) {
            onResult(null)
            return
        }
        manager.captureSnapshotDataUrl(onResult)
    }

    fun setVideoQuality(preset: VideoQualityPreset) {
        Prefs.setVideoQuality(applicationContext, preset)
        _state.update { it.copy(videoQuality = preset) }
        webRtcManager?.setVideoQuality(preset)
    }

    fun setOrientationMode(mode: OrientationMode) {
        Prefs.setOrientationMode(applicationContext, mode)
        _state.update { it.copy(orientationMode = mode) }
        webRtcManager?.setOrientationMode(mode)
    }

    fun stopStreaming(preserveError: Boolean = false) {
        teardownSessionOnly()
        releaseLocks()
        _state.update { current ->
            current.copy(
                status = if (preserveError && current.errorMessage != null) {
                    ConnectionStatus.ERROR
                } else {
                    ConnectionStatus.OFFLINE
                },
                torchEnabled = false,
                viewerCount = 0,
                errorMessage = if (preserveError) current.errorMessage else null
            )
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun teardownSessionOnly() {
        RemoteTouchBridge.setAllowed(false)
        signalingClient?.close()
        signalingClient = null
        webRtcManager?.stopAndRelease()
        webRtcManager = null
    }

    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (wakeLock?.isHeld != true) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketCam::StreamWakeLock")
            wakeLock?.acquire(12 * 60 * 60 * 1000L)
        }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (wifiLock?.isHeld != true) {
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "PocketCam::StreamWifiLock")
            wifiLock?.acquire()
        }

        if (!networkCallbackRegistered) {
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.registerDefaultNetworkCallback(networkCallback)
                networkCallbackRegistered = true
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseLocks() {
        if (networkCallbackRegistered) {
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(networkCallback)
            } catch (_: Exception) {
            }
            networkCallbackRegistered = false
        }

        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null

        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, CameraStreamService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_cam)
            .setContentTitle("PocketCam Active")
            .setContentText(contentText)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openPending)
            .addAction(0, "Stop Stream", stopPending)
            .build()
    }

    private fun startForegroundInternal(contentText: String, source: StreamSource) {
        val notification = buildNotification(contentText)
        val serviceType = if (source == StreamSource.SCREEN) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    override fun onDestroy() {
        if (batteryReceiverRegistered) {
            unregisterReceiver(batteryReceiver)
            batteryReceiverRegistered = false
        }
        teardownSessionOnly()
        releaseLocks()
        super.onDestroy()
    }
}

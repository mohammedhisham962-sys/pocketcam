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
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import com.pocketcam.camera.MainActivity
import com.pocketcam.camera.R
import com.pocketcam.camera.model.CameraLens
import com.pocketcam.camera.model.ConnectionStatus
import com.pocketcam.camera.model.StreamState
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
        const val EXTRA_SERVER_URL = "extra_server_url"
        const val EXTRA_ROOM_ID = "extra_room_id"
        const val EXTRA_PIN = "extra_pin"
        const val EXTRA_PIN_ENABLED = "extra_pin_enabled"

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
                startStreaming(serverUrl, roomId, pin, pinEnabled)
            }
        }
        return START_NOT_STICKY
    }

    fun startStreaming(serverUrl: String, roomId: String, pin: String, pinEnabled: Boolean) {
        if (serverUrl.isBlank() || roomId.isBlank()) {
            _state.update {
                it.copy(
                    status = ConnectionStatus.ERROR,
                    errorMessage = "Server URL and Room ID are required."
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

        _state.update {
            it.copy(
                status = ConnectionStatus.CONNECTING,
                serverUrl = httpBase,
                roomId = roomId,
                viewerUrl = viewerUrl,
                pinEnabled = pinEnabled,
                viewerCount = 0,
                errorMessage = null
            )
        }

        startForegroundInternal("Starting camera stream ($roomId)...")
        acquireLocks()

        val manager = CameraXWebRtcManager(
            context = applicationContext,
            lifecycleOwner = this,
            callbacks = object : CameraXWebRtcManager.Callbacks {
                override fun onCameraStateUpdated(
                    lens: CameraLens,
                    torchEnabled: Boolean,
                    hasFlash: Boolean,
                    zoomRatio: Float,
                    minZoom: Float,
                    maxZoom: Float,
                    micEnabled: Boolean
                ) {
                    _state.update {
                        it.copy(
                            lens = lens,
                            torchEnabled = torchEnabled,
                            hasFlash = hasFlash,
                            zoomRatio = zoomRatio,
                            minZoom = minZoom,
                            maxZoom = maxZoom,
                            micEnabled = micEnabled
                        )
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

                override fun onError(message: String) {
                    _state.update {
                        it.copy(status = ConnectionStatus.ERROR, errorMessage = message)
                    }
                }
            }
        )
        webRtcManager = manager
        manager.startCapture()
        pendingRenderer?.let { renderer ->
            manager.attachLocalRenderer(renderer)
        }

        val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val cameraSecret = Prefs.getOrCreateCameraSecret(applicationContext)

        val signaling = SignalingClient(
            wsUrl = wsUrl,
            roomId = roomId,
            pinHash = pinHash,
            deviceName = deviceName,
            cameraSecret = cameraSecret,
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
                    updateNotification("Live • $roomId • $viewerCount watching")
                }

                override fun onViewerJoined(viewerId: String, viewerCount: Int) {
                    _state.update { it.copy(viewerCount = viewerCount) }
                    updateNotification("Live • $roomId • $viewerCount watching")
                    webRtcManager?.createOfferForViewer(viewerId)
                }

                override fun onViewerLeft(viewerId: String, viewerCount: Int) {
                    webRtcManager?.removeViewer(viewerId)
                    _state.update { it.copy(viewerCount = viewerCount) }
                    updateNotification("Live • $roomId • $viewerCount watching")
                    broadcastStatusUpdate()
                }

                override fun onSignal(fromId: String, payload: JSONObject) {
                    webRtcManager?.handleViewerSignal(fromId, payload)
                }

                override fun onControl(fromId: String, payload: JSONObject) {
                    handleRemoteCommand(fromId, payload)
                }

                override fun onFatalError(message: String) {
                    _state.update {
                        it.copy(status = ConnectionStatus.ERROR, errorMessage = message)
                    }
                    stopStreaming(preserveError = true)
                }

                override fun onDisconnected(willRetry: Boolean) {
                    if (willRetry) {
                        _state.update {
                            it.copy(
                                status = ConnectionStatus.CONNECTING,
                                errorMessage = "Reconnecting to signaling server..."
                            )
                        }
                        updateNotification("Reconnecting • $roomId...")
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
            "request_status" -> sendStatusToViewer(viewerId)
        }
    }

    private fun buildStatusJson(): JSONObject {
        val st = _state.value
        return JSONObject()
            .put("action", "status")
            .put("lens", if (st.lens == CameraLens.BACK) "back" else "front")
            .put("torchEnabled", st.torchEnabled)
            .put("hasFlash", st.hasFlash)
            .put("zoomRatio", st.zoomRatio.toDouble())
            .put("minZoom", st.minZoom.toDouble())
            .put("maxZoom", st.maxZoom.toDouble())
            .put("micEnabled", st.micEnabled)
            .put("batteryLevel", st.batteryLevel)
            .put("isCharging", st.isCharging)
            .put("viewerCount", st.viewerCount)
            .put("streaming", st.status == ConnectionStatus.LIVE)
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
    }

    private fun releaseLocks() {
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
            .setContentIntent(openPending)
            .addAction(0, "Stop Stream", stopPending)
            .build()
    }

    private fun startForegroundInternal(contentText: String) {
        val notification = buildNotification(contentText)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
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

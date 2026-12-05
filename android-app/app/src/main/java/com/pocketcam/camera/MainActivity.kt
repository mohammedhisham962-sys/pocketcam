package com.pocketcam.camera

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.pocketcam.camera.databinding.ActivityMainBinding
import com.pocketcam.camera.model.CameraLens
import com.pocketcam.camera.model.ConnectionStatus
import com.pocketcam.camera.model.StreamSource
import com.pocketcam.camera.model.StreamState
import com.pocketcam.camera.service.CameraStreamService
import com.pocketcam.camera.service.RemoteControlAccessibilityService
import com.pocketcam.camera.util.Prefs
import com.pocketcam.camera.util.QrGenerator
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.webrtc.EglBase
import org.webrtc.RendererCommon

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var streamService: CameraStreamService? = null
    private var bound = false
    private var stateJob: Job? = null

    private var rendererInitialized = false
    private var boundEglContext: EglBase.Context? = null
    private var blackoutActive = false
    private var savedBrightness: Float = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

    private var selectedSource: StreamSource = StreamSource.CAMERA
    private var pendingActionSource: StreamSource = StreamSource.CAMERA
    private var pendingSwitchWhileLive = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val micOk = grants[Manifest.permission.RECORD_AUDIO] == true ||
            hasPermission(Manifest.permission.RECORD_AUDIO)
        val camOk = grants[Manifest.permission.CAMERA] == true ||
            hasPermission(Manifest.permission.CAMERA)

        if (!micOk) {
            Toast.makeText(
                this,
                "Microphone permission is required for PocketCam.",
                Toast.LENGTH_LONG
            ).show()
            return@registerForActivityResult
        }

        if (pendingActionSource == StreamSource.CAMERA && !camOk) {
            Toast.makeText(
                this,
                "Camera permission is required for Camera Mode.",
                Toast.LENGTH_LONG
            ).show()
            val currentSource = streamService?.state?.value?.source
            if (isStreamActive() && currentSource != null) {
                selectedSource = currentSource
                updateSourceButtonsUI()
            }
            return@registerForActivityResult
        }

        proceedAfterPermissions()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val data = result.data!!
            if (isStreamActive()) {
                val intent = Intent(this, CameraStreamService::class.java).apply {
                    action = CameraStreamService.ACTION_SWITCH_SOURCE
                    putExtra(CameraStreamService.EXTRA_SOURCE, "screen")
                    putExtra(CameraStreamService.EXTRA_PROJECTION_DATA, data)
                }
                ContextCompat.startForegroundService(this, intent)
            } else {
                startStreamService(StreamSource.SCREEN, data)
            }
        } else {
            Toast.makeText(this, "Screen sharing permission was cancelled.", Toast.LENGTH_SHORT).show()
            // Restore toggle highlight to active source if streaming
            val currentSource = streamService?.state?.value?.source
            if (isStreamActive() && currentSource != null) {
                selectedSource = currentSource
                updateSourceButtonsUI()
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? CameraStreamService.LocalBinder ?: return
            val svc = binder.getService()
            streamService = svc
            bound = true
            observeServiceState(svc)
            ensureRendererAttached(svc)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            streamService = null
            bound = false
            stateJob?.cancel()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        initInputs()
        setupListeners()
        updateSourceButtonsUI()
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, CameraStreamService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryBanner()
        refreshRemoteTouchBanner()
        streamService?.refreshRemoteControlStatus()
    }

    override fun onStop() {
        super.onStop()
        streamService?.detachLocalRenderer(binding.localSurfaceView)
        if (bound) {
            unbindService(serviceConnection)
            bound = false
        }
        stateJob?.cancel()
    }

    override fun onDestroy() {
        if (rendererInitialized) {
            binding.localSurfaceView.release()
            rendererInitialized = false
            boundEglContext = null
        }
        super.onDestroy()
    }

    private fun initInputs() {
        binding.etServerUrl.setText(Prefs.getServerUrl(this))
        binding.etRoomId.setText(Prefs.getOrCreateRoomId(this))
        binding.etPin.setText(Prefs.getOrCreatePin(this))

        val pinEnabled = Prefs.isPinEnabled(this)
        binding.switchPinEnabled.isChecked = pinEnabled
        binding.tilPin.visibility = if (pinEnabled) View.VISIBLE else View.GONE

        binding.switchIncludePinInQr.isChecked = Prefs.isIncludePinInQr(this)
    }

    private fun setupListeners() {
        binding.btnSourceCamera.setOnClickListener {
            selectedSource = StreamSource.CAMERA
            updateSourceButtonsUI()
            if (isStreamActive() && streamService?.state?.value?.source != StreamSource.CAMERA) {
                requestPermissionsFor(StreamSource.CAMERA, switchWhileLive = true)
            }
        }

        binding.btnSourceScreen.setOnClickListener {
            selectedSource = StreamSource.SCREEN
            updateSourceButtonsUI()
            if (isStreamActive() && streamService?.state?.value?.source != StreamSource.SCREEN) {
                requestPermissionsFor(StreamSource.SCREEN, switchWhileLive = true)
            }
        }

        binding.btnRegenerateRoom.setOnClickListener {
            val newId = Prefs.generateRoomId()
            binding.etRoomId.setText(newId)
            Prefs.setRoomId(this, newId)
        }

        binding.switchPinEnabled.setOnCheckedChangeListener { _, isChecked ->
            Prefs.setPinEnabled(this, isChecked)
            binding.tilPin.visibility = if (isChecked) View.VISIBLE else View.GONE
            refreshShareCard(streamService?.state?.value)
        }

        binding.switchIncludePinInQr.setOnCheckedChangeListener { _, isChecked ->
            Prefs.setIncludePinInQr(this, isChecked)
            refreshShareCard(streamService?.state?.value)
        }

        binding.btnToggleStream.setOnClickListener {
            if (isStreamActive()) {
                streamService?.stopStreaming()
                exitBlackoutMode()
            } else {
                requestPermissionsFor(selectedSource, switchWhileLive = false)
            }
        }

        binding.btnFlipCamera.setOnClickListener { streamService?.switchCamera() }
        binding.btnTorch.setOnClickListener { streamService?.toggleTorch() }
        binding.btnMic.setOnClickListener { streamService?.toggleMic() }
        binding.btnBlackout.setOnClickListener { enterBlackoutMode() }
        binding.btnBatteryUnrestricted.setOnClickListener { requestBatteryExemption() }
        binding.btnRemoteTouchSetup.setOnClickListener { showRemoteTouchSetupDialog() }

        binding.btnCopyLink.setOnClickListener {
            val url = currentShareableViewerUrl(streamService?.state?.value) ?: return@setOnClickListener
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("PocketCam Viewer URL", url))
            Toast.makeText(this, "Viewer link copied", Toast.LENGTH_SHORT).show()
        }

        binding.btnShareLink.setOnClickListener {
            val url = currentShareableViewerUrl(streamService?.state?.value) ?: return@setOnClickListener
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Watch my PocketCam live stream")
                putExtra(Intent.EXTRA_TEXT, url)
            }
            startActivity(Intent.createChooser(shareIntent, "Share PocketCam Viewer Link"))
        }

        val doubleTapDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    exitBlackoutMode()
                    return true
                }
            }
        )
        binding.blackoutOverlay.setOnTouchListener { _, event ->
            doubleTapDetector.onTouchEvent(event)
            true
        }
    }

    private fun isStreamActive(): Boolean {
        val st = streamService?.state?.value ?: return false
        return st.status == ConnectionStatus.LIVE || st.status == ConnectionStatus.CONNECTING
    }

    private fun updateSourceButtonsUI() {
        val isScreen = selectedSource == StreamSource.SCREEN
        binding.btnSourceCamera.backgroundTintList = ContextCompat.getColorStateList(
            this,
            if (!isScreen) R.color.accent_blue else android.R.color.transparent
        )
        binding.btnSourceScreen.backgroundTintList = ContextCompat.getColorStateList(
            this,
            if (isScreen) R.color.accent_blue else android.R.color.transparent
        )
        if (!isStreamActive()) {
            binding.btnToggleStream.text = if (isScreen) "Start Screen Share" else "Start Camera Stream"
            binding.tvPlaceholderHint.text = if (isScreen) {
                "Tap Start Screen Share to broadcast your phone screen & mic"
            } else {
                "Tap Start Camera Stream to broadcast live video & audio"
            }
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun validateConfigInputs(): Boolean {
        val rawServer = binding.etServerUrl.text?.toString()?.trim().orEmpty()
        val roomId = binding.etRoomId.text?.toString()?.trim().orEmpty()
        val pinEnabled = binding.switchPinEnabled.isChecked
        val pin = binding.etPin.text?.toString()?.trim().orEmpty()

        if (rawServer.isBlank()) {
            Toast.makeText(
                this,
                "Enter your Signaling Server URL (https://... or http://IP:3000)",
                Toast.LENGTH_LONG
            ).show()
            binding.etServerUrl.requestFocus()
            return false
        }
        if (!Regex("^[a-zA-Z0-9_-]{3,48}$").matches(roomId)) {
            Toast.makeText(
                this,
                "Room ID must be 3-48 characters (letters, numbers, - or _).",
                Toast.LENGTH_LONG
            ).show()
            binding.etRoomId.requestFocus()
            return false
        }
        if (pinEnabled && pin.length < 4) {
            Toast.makeText(this, "Enter at least a 4-digit PIN (or disable PIN lock).", Toast.LENGTH_LONG).show()
            binding.etPin.requestFocus()
            return false
        }

        Prefs.setServerUrl(this, rawServer)
        Prefs.setRoomId(this, roomId)
        Prefs.setPinEnabled(this, pinEnabled)
        if (pin.isNotEmpty()) Prefs.setPin(this, pin)
        return true
    }

    private fun requestPermissionsFor(source: StreamSource, switchWhileLive: Boolean) {
        if (!switchWhileLive && !validateConfigInputs()) return

        pendingActionSource = source
        pendingSwitchWhileLive = switchWhileLive

        val missing = mutableListOf<String>()
        if (source == StreamSource.CAMERA && !hasPermission(Manifest.permission.CAMERA)) {
            missing.add(Manifest.permission.CAMERA)
        }
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (missing.isEmpty()) {
            proceedAfterPermissions()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun proceedAfterPermissions() {
        if (pendingActionSource == StreamSource.SCREEN) {
            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
        } else {
            if (pendingSwitchWhileLive && isStreamActive()) {
                val intent = Intent(this, CameraStreamService::class.java).apply {
                    action = CameraStreamService.ACTION_SWITCH_SOURCE
                    putExtra(CameraStreamService.EXTRA_SOURCE, "camera")
                }
                ContextCompat.startForegroundService(this, intent)
            } else {
                startStreamService(StreamSource.CAMERA, null)
            }
        }
    }

    private fun startStreamService(source: StreamSource, projectionData: Intent?) {
        val rawServer = binding.etServerUrl.text?.toString()?.trim().orEmpty()
        val roomId = binding.etRoomId.text?.toString()?.trim().orEmpty()
        val pinEnabled = binding.switchPinEnabled.isChecked
        val pin = binding.etPin.text?.toString()?.trim().orEmpty()

        val serviceIntent = Intent(this, CameraStreamService::class.java).apply {
            action = CameraStreamService.ACTION_START
            putExtra(CameraStreamService.EXTRA_SERVER_URL, rawServer)
            putExtra(CameraStreamService.EXTRA_ROOM_ID, roomId)
            putExtra(CameraStreamService.EXTRA_PIN, pin)
            putExtra(CameraStreamService.EXTRA_PIN_ENABLED, pinEnabled)
            putExtra(
                CameraStreamService.EXTRA_SOURCE,
                if (source == StreamSource.SCREEN) "screen" else "camera"
            )
            if (projectionData != null) {
                putExtra(CameraStreamService.EXTRA_PROJECTION_DATA, projectionData)
            }
        }
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun observeServiceState(service: CameraStreamService) {
        stateJob?.cancel()
        stateJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                service.state.collect { state ->
                    renderState(state, service)
                }
            }
        }
    }

    private fun ensureRendererAttached(service: CameraStreamService) {
        val eglCtx = service.getEglContext() ?: return
        if (rendererInitialized && boundEglContext !== eglCtx) {
            binding.localSurfaceView.release()
            rendererInitialized = false
            boundEglContext = null
        }
        if (!rendererInitialized) {
            binding.localSurfaceView.init(eglCtx, null)
            binding.localSurfaceView.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            binding.localSurfaceView.setEnableHardwareScaler(true)
            rendererInitialized = true
            boundEglContext = eglCtx
        }
        service.attachLocalRenderer(binding.localSurfaceView)
    }

    private fun renderState(state: StreamState, service: CameraStreamService) {
        val isActive = state.status == ConnectionStatus.LIVE || state.status == ConnectionStatus.CONNECTING
        val isScreen = state.source == StreamSource.SCREEN

        if (isActive) {
            selectedSource = state.source
            updateSourceButtonsUI()
            if (isScreen) {
                service.detachLocalRenderer(binding.localSurfaceView)
                binding.previewPlaceholder.visibility = View.VISIBLE
                binding.tvPlaceholderHint.text =
                    "Sharing your phone screen live.\nYou can minimize this app or open any app now."
            } else {
                ensureRendererAttached(service)
                binding.previewPlaceholder.visibility = View.GONE
            }
            binding.btnToggleStream.text = if (isScreen) "Stop Screen Share" else "Stop Camera Stream"
            binding.btnToggleStream.backgroundTintList =
                ContextCompat.getColorStateList(this, R.color.status_danger)
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            service.detachLocalRenderer(binding.localSurfaceView)
            binding.previewPlaceholder.visibility = View.VISIBLE
            updateSourceButtonsUI()
            binding.btnToggleStream.backgroundTintList =
                ContextCompat.getColorStateList(this, R.color.accent_blue)
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            exitBlackoutMode()
        }

        when (state.status) {
            ConnectionStatus.OFFLINE -> {
                binding.tvStatusBadge.text = "OFFLINE"
                binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
            ConnectionStatus.CONNECTING -> {
                binding.tvStatusBadge.text = "CONNECTING"
                binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
            }
            ConnectionStatus.LIVE -> {
                binding.tvStatusBadge.text = "LIVE"
                binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.status_live))
            }
            ConnectionStatus.ERROR -> {
                binding.tvStatusBadge.text = "ERROR"
                binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.status_danger))
            }
        }

        binding.tvLensBadge.text = when {
            isScreen -> "SCREEN SHARE"
            state.lens == CameraLens.BACK -> "BACK LENS"
            else -> "FRONT LENS"
        }
        binding.tvViewerCountBadge.text = "${state.viewerCount} watching"
        binding.tvBlackoutStatus.text = "Live • ${state.roomId} • ${state.viewerCount} watching"

        binding.btnFlipCamera.isEnabled = isActive && !isScreen
        binding.btnTorch.isEnabled = isActive && !isScreen && state.hasFlash
        binding.btnTorch.text = if (state.torchEnabled) "Flash On" else "Flash"
        binding.btnMic.isEnabled = isActive
        binding.btnMic.text = if (state.micEnabled) "Mic On" else "Mic Muted"
        binding.btnBlackout.isEnabled = isActive && !isScreen

        // Lock config inputs while streaming
        binding.etServerUrl.isEnabled = !isActive
        binding.etRoomId.isEnabled = !isActive
        binding.btnRegenerateRoom.isEnabled = !isActive
        binding.switchPinEnabled.isEnabled = !isActive
        binding.etPin.isEnabled = !isActive

        if (!state.errorMessage.isNullOrBlank()) {
            binding.tvErrorBanner.text = state.errorMessage
            binding.tvErrorBanner.visibility = View.VISIBLE
        } else {
            binding.tvErrorBanner.visibility = View.GONE
        }

        refreshShareCard(state)
    }

    private fun currentShareableViewerUrl(state: StreamState?): String? {
        val base = state?.viewerUrl?.takeIf { it.isNotBlank() } ?: return null
        val includePin = binding.switchIncludePinInQr.isChecked && binding.switchPinEnabled.isChecked
        val pin = binding.etPin.text?.toString()?.trim().orEmpty()
        return if (includePin && pin.isNotEmpty()) {
            Uri.parse(base).buildUpon().appendQueryParameter("pin", pin).build().toString()
        } else {
            base
        }
    }

    private fun refreshShareCard(state: StreamState?) {
        val shareUrl = currentShareableViewerUrl(state)
        val isActive = state != null &&
            (state.status == ConnectionStatus.LIVE || state.status == ConnectionStatus.CONNECTING)
        if (!isActive || shareUrl.isNullOrBlank()) {
            binding.cardShare.visibility = View.GONE
            return
        }
        binding.cardShare.visibility = View.VISIBLE
        binding.tvViewerUrl.text = shareUrl
        binding.ivQrCode.setImageBitmap(QrGenerator.createQrBitmap(shareUrl, 512))
    }

    private fun enterBlackoutMode() {
        if (blackoutActive) return
        blackoutActive = true
        savedBrightness = window.attributes.screenBrightness
        val lp = window.attributes
        lp.screenBrightness = 0.01f
        window.attributes = lp
        binding.blackoutOverlay.visibility = View.VISIBLE
    }

    private fun exitBlackoutMode() {
        if (!blackoutActive) return
        blackoutActive = false
        val lp = window.attributes
        lp.screenBrightness = savedBrightness
        window.attributes = lp
        binding.blackoutOverlay.visibility = View.GONE
    }

    private fun refreshBatteryBanner() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val unrestricted = pm.isIgnoringBatteryOptimizations(packageName)
        binding.btnBatteryUnrestricted.visibility = if (unrestricted) View.GONE else View.VISIBLE
    }

    private fun refreshRemoteTouchBanner() {
        val enabled = RemoteControlAccessibilityService.isServiceActive()
        if (enabled) {
            binding.btnRemoteTouchSetup.text = "Remote Touch Control Active ✓"
            binding.btnRemoteTouchSetup.setTextColor(ContextCompat.getColor(this, R.color.status_live))
            binding.btnRemoteTouchSetup.strokeColor = ContextCompat.getColorStateList(this, R.color.status_live)
        } else {
            binding.btnRemoteTouchSetup.text = "Enable Remote Touch Control (Tap & Type from Laptop)"
            binding.btnRemoteTouchSetup.setTextColor(0xFF93C5FD.toInt())
            binding.btnRemoteTouchSetup.strokeColor = ContextCompat.getColorStateList(this, R.color.stroke_subtle)
        }
    }

    private fun showRemoteTouchSetupDialog() {
        if (RemoteControlAccessibilityService.isServiceActive()) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Enable Remote Touch Control")
            .setMessage(
                "To tap, swipe, and type from your laptop during Screen Share:\n\n" +
                    "1. On Android 13/14+, first open App Info → tap the 3 dots (⋮) top-right → tap \"Allow restricted settings\".\n\n" +
                    "2. Then open Accessibility → tap \"PocketCam Remote Touch\" → turn it ON."
            )
            .setPositiveButton("Open Accessibility") { _, _ ->
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNeutralButton("1. Open App Info") { _, _ ->
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun requestBatteryExemption() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(
                    this,
                    "Open Settings -> Apps -> PocketCam -> Battery -> Unrestricted",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}

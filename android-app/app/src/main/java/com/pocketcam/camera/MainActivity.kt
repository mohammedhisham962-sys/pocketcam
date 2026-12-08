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
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.pocketcam.camera.databinding.ActivityMainBinding
import com.pocketcam.camera.model.CameraLens
import com.pocketcam.camera.model.ChatMessage
import com.pocketcam.camera.model.ConnectionStatus
import com.pocketcam.camera.model.OrientationMode
import com.pocketcam.camera.model.StreamSource
import com.pocketcam.camera.model.StreamState
import com.pocketcam.camera.model.VideoQualityPreset
import com.pocketcam.camera.service.CameraStreamService
import com.pocketcam.camera.service.RemoteTouchBridge
import com.pocketcam.camera.signaling.AuthClient
import com.pocketcam.camera.signaling.ChatClient
import com.pocketcam.camera.ui.ChatAdapter
import com.pocketcam.camera.util.ImageCodec
import com.pocketcam.camera.util.PairingPayloadParser
import com.pocketcam.camera.util.ParsedPairingInput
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
    private var selectedQuality: VideoQualityPreset = VideoQualityPreset.FHD_1080
    private var selectedOrientation: OrientationMode = OrientationMode.AUTO
    private var pendingActionSource: StreamSource = StreamSource.CAMERA
    private var pendingSwitchWhileLive = false
    private var autoStartAttempted = false

    private var chatClient: ChatClient? = null
    private lateinit var chatAdapter: ChatAdapter
    private var chatSocketConnected = false

    private val snapshotCameraLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicturePreview()
    ) { bitmap ->
        if (bitmap == null) return@registerForActivityResult
        val dataUrl = ImageCodec.encodeBitmapToDataUrl(bitmap)
        bitmap.recycle()
        sendSnapshotPayload(dataUrl)
    }

    private val snapshotCameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            snapshotCameraLauncher.launch(null)
        } else {
            Toast.makeText(this, "Camera permission is required to capture a photo.", Toast.LENGTH_LONG).show()
        }
    }

    private val qrScanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val qrText = result.data?.getStringExtra(QrScanActivity.EXTRA_QR_TEXT).orEmpty()
            if (qrText.isNotBlank()) {
                handleRawPairingInput(qrText)
            }
        }
    }

    private val qrCameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            qrScanLauncher.launch(Intent(this, QrScanActivity::class.java))
        } else {
            Toast.makeText(
                this,
                "Camera permission is required to scan a pairing QR code.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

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
            maybeAutoStartCamera()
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

        initChatUI()
        initInputs()
        setupListeners()
        updateSourceButtonsUI()
        handleDeepLinkIntent(intent)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    binding.photoLightboxOverlay.visibility == View.VISIBLE -> {
                        binding.photoLightboxOverlay.visibility = View.GONE
                    }
                    binding.settingsOverlay.visibility == View.VISIBLE -> {
                        binding.settingsOverlay.visibility = View.GONE
                    }
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLinkIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, CameraStreamService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        connectChatIfLinked()
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryBanner()
        refreshRemoteTouchBanner()
        streamService?.refreshRemoteControlStatus()
    }

    override fun onStop() {
        super.onStop()
        persistEditableInputs()
        chatClient?.disconnect()
        streamService?.detachLocalRenderer(binding.localSurfaceView)
        if (bound) {
            unbindService(serviceConnection)
            bound = false
        }
        stateJob?.cancel()
    }

    private fun persistEditableInputs() {
        val label = binding.etDeviceName.text?.toString()?.trim().orEmpty()
        if (label.isNotBlank()) {
            Prefs.setDeviceLabel(this, label)
        }
        val turnEnabled = binding.switchCustomTurn.isChecked
        val turnUrl = if (turnEnabled) binding.etCustomTurnUrl.text?.toString().orEmpty() else ""
        val turnUser = if (turnEnabled) binding.etCustomTurnUser.text?.toString().orEmpty() else ""
        val turnPass = if (turnEnabled) binding.etCustomTurnPass.text?.toString().orEmpty() else ""
        Prefs.setCustomTurnConfig(this, turnUrl, turnUser, turnPass)
    }

    override fun onDestroy() {
        chatClient?.release()
        chatClient = null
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
        binding.etDeviceName.setText(Prefs.getDeviceLabel(this))
        binding.switchAutoStart.isChecked = Prefs.isAutoStartEnabled(this)
        selectedQuality = Prefs.getVideoQuality(this)
        selectedOrientation = Prefs.getOrientationMode(this)
        updateQualityButtonsUI()
        updateOrientationButtonsUI()

        val savedTurnUrl = Prefs.getCustomTurnUrl(this)
        binding.switchCustomTurn.isChecked = savedTurnUrl.isNotBlank()
        binding.customTurnBox.visibility = if (savedTurnUrl.isNotBlank()) View.VISIBLE else View.GONE
        binding.etCustomTurnUrl.setText(savedTurnUrl)
        binding.etCustomTurnUser.setText(Prefs.getCustomTurnUsername(this))
        binding.etCustomTurnPass.setText(Prefs.getCustomTurnPassword(this))

        val pinEnabled = Prefs.isPinEnabled(this)
        binding.switchPinEnabled.isChecked = pinEnabled
        binding.tilPin.visibility = if (pinEnabled) View.VISIBLE else View.GONE

        binding.switchIncludePinInQr.isChecked = Prefs.isIncludePinInQr(this)
        refreshAccountUI()
    }

    private fun setupListeners() {
        binding.btnPairCode.setOnClickListener {
            val raw = binding.etPairingCode.text?.toString().orEmpty()
            handleRawPairingInput(raw)
        }
        binding.btnScanPairQr.setOnClickListener {
            if (hasPermission(Manifest.permission.CAMERA)) {
                qrScanLauncher.launch(Intent(this, QrScanActivity::class.java))
            } else {
                qrCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }
        binding.btnAuthSignIn.setOnClickListener { performAccountAuth(register = false) }
        binding.btnAuthRegister.setOnClickListener { performAccountAuth(register = true) }
        binding.btnSignOut.setOnClickListener {
            val wasDeviceScope = Prefs.getAuthScope(this) == "device"
            if (isStreamActive()) {
                streamService?.stopStreaming()
            }
            chatClient?.disconnect()
            chatAdapter.submitMessages(emptyList())
            Prefs.clearAuthSession(this)
            binding.settingsOverlay.visibility = View.GONE
            refreshAccountUI()
            Toast.makeText(
                this,
                if (wasDeviceScope) "Device unlinked from dashboard" else "Signed out",
                Toast.LENGTH_SHORT
            ).show()
        }
        binding.btnHeaderSettings.setOnClickListener {
            binding.settingsOverlay.visibility = View.VISIBLE
        }
        binding.btnOpenSettingsOnboarding.setOnClickListener {
            binding.settingsOverlay.visibility = View.VISIBLE
        }
        binding.btnCloseSettings.setOnClickListener {
            persistEditableInputs()
            binding.settingsOverlay.visibility = View.GONE
            refreshHeaderIdentity(streamService?.state?.value)
        }
        binding.btnHeaderVideo.setOnClickListener {
            if (isStreamActive()) {
                streamService?.stopStreaming()
                exitBlackoutMode()
            } else {
                requestPermissionsFor(selectedSource, switchWhileLive = false)
            }
        }
        binding.btnSwitchSourceQuick.setOnClickListener {
            val target = if (streamService?.state?.value?.source == StreamSource.SCREEN) {
                StreamSource.CAMERA
            } else {
                StreamSource.SCREEN
            }
            selectedSource = target
            updateSourceButtonsUI()
            if (isStreamActive()) {
                requestPermissionsFor(target, switchWhileLive = true)
            }
        }
        binding.btnChatSend.setOnClickListener { sendChatText() }
        binding.etChatInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendChatText()
                true
            } else {
                false
            }
        }
        binding.btnChatSnapshot.setOnClickListener { handleChatSnapshotClick() }
        binding.btnCloseLightbox.setOnClickListener {
            binding.photoLightboxOverlay.visibility = View.GONE
        }
        binding.photoLightboxOverlay.setOnClickListener {
            binding.photoLightboxOverlay.visibility = View.GONE
        }
        binding.switchAutoStart.setOnCheckedChangeListener { _, isChecked ->
            Prefs.setAutoStartEnabled(this, isChecked)
        }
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

        val qualityButtons = listOf(
            binding.btnQualityFhd to VideoQualityPreset.FHD_1080,
            binding.btnQualityHd to VideoQualityPreset.HD_720,
            binding.btnQualitySmooth60 to VideoQualityPreset.SMOOTH_60,
            binding.btnQualitySaver to VideoQualityPreset.SAVER_480
        )
        for ((btn, preset) in qualityButtons) {
            btn.setOnClickListener {
                selectedQuality = preset
                Prefs.setVideoQuality(this, preset)
                updateQualityButtonsUI()
                if (isStreamActive()) {
                    streamService?.setVideoQuality(preset)
                }
            }
        }

        val orientationButtons = listOf(
            binding.btnOrientAuto to OrientationMode.AUTO,
            binding.btnOrientPortrait to OrientationMode.PORTRAIT,
            binding.btnOrientLandscape to OrientationMode.LANDSCAPE
        )
        for ((btn, mode) in orientationButtons) {
            btn.setOnClickListener {
                selectedOrientation = mode
                Prefs.setOrientationMode(this, mode)
                updateOrientationButtonsUI()
                if (isStreamActive()) {
                    streamService?.setOrientationMode(mode)
                }
            }
        }

        binding.switchCustomTurn.setOnCheckedChangeListener { _, isChecked ->
            binding.customTurnBox.visibility = if (isChecked) View.VISIBLE else View.GONE
            if (!isChecked) {
                Prefs.setCustomTurnConfig(this, "", "", "")
            }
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

    private fun <T> highlightSelectedButton(
        pairs: List<Pair<com.google.android.material.button.MaterialButton, T>>,
        activeValue: T
    ) {
        for ((btn, value) in pairs) {
            btn.backgroundTintList = ContextCompat.getColorStateList(
                this,
                if (value == activeValue) R.color.accent_blue else android.R.color.transparent
            )
        }
    }

    private fun updateQualityButtonsUI() {
        highlightSelectedButton(
            listOf(
                binding.btnQualityFhd to VideoQualityPreset.FHD_1080,
                binding.btnQualityHd to VideoQualityPreset.HD_720,
                binding.btnQualitySmooth60 to VideoQualityPreset.SMOOTH_60,
                binding.btnQualitySaver to VideoQualityPreset.SAVER_480
            ),
            selectedQuality
        )
        val mbps = selectedQuality.maxBitrateBps / 1_000_000.0
        binding.tvQualitySummary.text =
            "${selectedQuality.targetWidth}x${selectedQuality.targetHeight} • ${selectedQuality.targetFps}fps • up to ${"%.1f".format(mbps)} Mbps • H.264/VP9 + HD Voice"
    }

    private fun updateOrientationButtonsUI() {
        highlightSelectedButton(
            listOf(
                binding.btnOrientAuto to OrientationMode.AUTO,
                binding.btnOrientPortrait to OrientationMode.PORTRAIT,
                binding.btnOrientLandscape to OrientationMode.LANDSCAPE
            ),
            selectedOrientation
        )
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
        persistEditableInputs()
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
        val deviceName = binding.etDeviceName.text?.toString()?.trim()
            ?.takeIf { it.isNotBlank() } ?: Prefs.getDeviceLabel(this)
        Prefs.setDeviceLabel(this, deviceName)

        val serviceIntent = Intent(this, CameraStreamService::class.java).apply {
            action = CameraStreamService.ACTION_START
            putExtra(CameraStreamService.EXTRA_SERVER_URL, rawServer)
            putExtra(CameraStreamService.EXTRA_ROOM_ID, roomId)
            putExtra(CameraStreamService.EXTRA_PIN, pin)
            putExtra(CameraStreamService.EXTRA_PIN_ENABLED, pinEnabled)
            putExtra(CameraStreamService.EXTRA_AUTH_TOKEN, Prefs.getAuthToken(this@MainActivity))
            putExtra(CameraStreamService.EXTRA_DEVICE_ID, Prefs.getOrCreateDeviceId(this@MainActivity))
            putExtra(CameraStreamService.EXTRA_DEVICE_NAME, deviceName)
            putExtra(
                CameraStreamService.EXTRA_SOURCE,
                if (source == StreamSource.SCREEN) "screen" else "camera"
            )
            if (projectionData != null) {
                putExtra(CameraStreamService.EXTRA_PROJECTION_DATA, projectionData)
            }
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        binding.settingsOverlay.visibility = View.GONE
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
        val loggedIn = Prefs.getAuthToken(this).isNotBlank() && Prefs.getAuthUsername(this).isNotBlank()

        if (isActive) {
            selectedSource = state.source
            if (selectedQuality != state.videoQuality) {
                selectedQuality = state.videoQuality
                updateQualityButtonsUI()
            }
            if (selectedOrientation != state.orientationMode) {
                selectedOrientation = state.orientationMode
                updateOrientationButtonsUI()
            }
            updateSourceButtonsUI()
            binding.onboardingScroll.visibility = View.GONE
            binding.chatWorkspace.visibility = View.VISIBLE
            binding.videoCallPanel.visibility = View.VISIBLE
            binding.dmComposerBar.visibility = if (loggedIn) View.VISIBLE else View.GONE

            if (isScreen) {
                service.detachLocalRenderer(binding.localSurfaceView)
                binding.previewPlaceholder.visibility = View.VISIBLE
                binding.tvPlaceholderHint.text =
                    "Sharing your phone screen live.\nYou can minimize this app or open any app now."
            } else {
                ensureRendererAttached(service)
                binding.previewPlaceholder.visibility = View.GONE
            }
            binding.btnSwitchSourceQuick.text = if (isScreen) "Camera" else "Screen"
            binding.btnHeaderVideo.text = "End Live"
            binding.btnHeaderVideo.backgroundTintList =
                ContextCompat.getColorStateList(this, R.color.status_danger)
            binding.btnToggleStream.text = if (isScreen) "Stop Screen Share" else "Stop Camera Stream"
            binding.btnToggleStream.backgroundTintList =
                ContextCompat.getColorStateList(this, R.color.status_danger)
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            service.detachLocalRenderer(binding.localSurfaceView)
            binding.previewPlaceholder.visibility = View.VISIBLE
            binding.videoCallPanel.visibility = View.GONE
            binding.onboardingScroll.visibility = if (loggedIn) View.GONE else View.VISIBLE
            binding.chatWorkspace.visibility = if (loggedIn) View.VISIBLE else View.GONE
            binding.dmComposerBar.visibility = if (loggedIn) View.VISIBLE else View.GONE
            updateSourceButtonsUI()
            binding.btnHeaderVideo.text = "Live"
            binding.btnHeaderVideo.backgroundTintList =
                ContextCompat.getColorStateList(this, R.color.accent_blue)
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
        } + if (state.talkbackActive) " • TALKBACK" else ""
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
        binding.etDeviceName.isEnabled = !isActive
        binding.btnSignOut.isEnabled = !isActive
        binding.switchCustomTurn.isEnabled = !isActive
        binding.etCustomTurnUrl.isEnabled = !isActive
        binding.etCustomTurnUser.isEnabled = !isActive
        binding.etCustomTurnPass.isEnabled = !isActive

        if (!state.errorMessage.isNullOrBlank()) {
            binding.tvErrorBanner.text = state.errorMessage
            binding.tvErrorBanner.visibility = View.VISIBLE
            if (state.errorMessage.contains("session expired", ignoreCase = true) ||
                state.errorMessage.contains("unlinked", ignoreCase = true) ||
                state.errorMessage.contains("does not match", ignoreCase = true)
            ) {
                Prefs.clearAuthSession(this)
                chatClient?.disconnect()
                refreshAccountUI()
            }
        } else {
            binding.tvErrorBanner.visibility = View.GONE
        }

        refreshHeaderIdentity(state)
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
        if (!RemoteTouchBridge.isSupported()) {
            binding.btnBatteryUnrestricted.text = "Set Battery → Unrestricted (Fixes Minimized Drops)"
        }
    }

    private fun refreshRemoteTouchBanner() {
        if (!RemoteTouchBridge.isSupported()) {
            binding.btnRemoteTouchSetup.visibility = View.GONE
            return
        }
        binding.btnRemoteTouchSetup.visibility = View.VISIBLE
        val enabled = RemoteTouchBridge.isActive()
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
        RemoteTouchBridge.openRemoteTouchSetup(this)
    }

    private fun requestBatteryExemption() {
        RemoteTouchBridge.openBatterySettings(this)
    }

    private fun initChatUI() {
        chatAdapter = ChatAdapter { msg -> openPhotoLightbox(msg) }
        val lm = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.rvChatMessages.layoutManager = lm
        binding.rvChatMessages.adapter = chatAdapter

        chatClient = ChatClient(object : ChatClient.Listener {
            override fun onChatHistory(
                deviceId: String,
                roomId: String,
                deviceName: String,
                ownerUsername: String,
                messages: List<ChatMessage>
            ) {
                if (roomId.isNotBlank() && Prefs.getOrCreateRoomId(this@MainActivity) != roomId) {
                    Prefs.setRoomId(this@MainActivity, roomId)
                    binding.etRoomId.setText(roomId)
                }
                chatAdapter.submitMessages(messages)
                updateChatEmptyState()
                if (messages.isNotEmpty()) {
                    binding.rvChatMessages.scrollToPosition(messages.size - 1)
                }
                refreshHeaderIdentity(streamService?.state?.value)
            }

            override fun onChatMessage(message: ChatMessage) {
                val added = chatAdapter.upsertMessage(message)
                updateChatEmptyState()
                if (added && chatAdapter.itemCount > 0) {
                    binding.rvChatMessages.smoothScrollToPosition(chatAdapter.itemCount - 1)
                }
            }

            override fun onChatAuthRevoked(message: String) {
                if (isStreamActive()) {
                    streamService?.stopStreaming()
                }
                Prefs.clearAuthSession(this@MainActivity)
                chatAdapter.submitMessages(emptyList())
                refreshAccountUI()
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            }

            override fun onChatConnectionChanged(connected: Boolean) {
                chatSocketConnected = connected
                refreshHeaderIdentity(streamService?.state?.value)
            }
        })
    }

    private fun updateChatEmptyState() {
        val empty = chatAdapter.itemCount == 0
        binding.chatEmptyState.visibility = if (empty) View.VISIBLE else View.GONE
        val roomId = Prefs.getOrCreateRoomId(this)
        val owner = Prefs.getAuthUsername(this)
        binding.tvChatEmptyMeta.text = if (owner.isNotBlank()) {
            "Linked to @$owner • ID: $roomId\nSend a message, tap 📷 for a snapshot, or tap Live for HD video."
        } else {
            "Tap Live above to share HD video & audio."
        }
    }

    private fun refreshHeaderIdentity(state: StreamState?) {
        val token = Prefs.getAuthToken(this)
        val owner = Prefs.getAuthUsername(this)
        val loggedIn = token.isNotBlank() && owner.isNotBlank()
        val active = state != null &&
            (state.status == ConnectionStatus.LIVE || state.status == ConnectionStatus.CONNECTING)
        val roomId = Prefs.getOrCreateRoomId(this)

        if (loggedIn) {
            val initials = owner.take(2).uppercase()
            binding.tvHeaderInitials.text = initials.ifBlank { "PC" }
            binding.tvDmHeaderTitle.text = "@$owner"
            binding.tvDmHeaderSub.text = when {
                active && state != null -> "Live • $roomId • ${state.viewerCount} watching"
                chatSocketConnected -> "Linked • ID: $roomId • Direct Chat Active"
                else -> "Linked • ID: $roomId • Connecting chat..."
            }
        } else {
            binding.tvHeaderInitials.text = "PC"
            binding.tvDmHeaderTitle.text = "PocketCam"
            binding.tvDmHeaderSub.text = when {
                active && state != null -> "Guest Stream • $roomId • ${state.viewerCount} watching"
                else -> "Link device or sign in to chat"
            }
        }
        updateChatEmptyState()
    }

    private fun connectChatIfLinked() {
        val token = Prefs.getAuthToken(this)
        val owner = Prefs.getAuthUsername(this)
        if (token.isBlank() || owner.isBlank()) {
            chatClient?.disconnect()
            return
        }
        val serverUrl = binding.etServerUrl.text?.toString()?.trim()
            ?.takeIf { it.isNotBlank() } ?: Prefs.getServerUrl(this)
        val deviceId = Prefs.getOrCreateDeviceId(this)
        val roomId = Prefs.getOrCreateRoomId(this)
        val deviceName = binding.etDeviceName.text?.toString()?.trim()
            ?.takeIf { it.isNotBlank() } ?: Prefs.getDeviceLabel(this)
        chatClient?.connect(serverUrl, token, deviceId, roomId, deviceName)
    }

    private fun sendChatText() {
        val text = binding.etChatInput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        val token = Prefs.getAuthToken(this)
        if (token.isBlank()) {
            Toast.makeText(this, "Link this device or sign in to send messages.", Toast.LENGTH_SHORT).show()
            return
        }
        val serverUrl = Prefs.getServerUrl(this)
        val deviceId = Prefs.getOrCreateDeviceId(this)
        binding.btnChatSend.isEnabled = false

        chatClient?.sendMessage(
            serverUrl = serverUrl,
            authToken = token,
            deviceId = deviceId,
            kind = "text",
            text = text
        ) { msg, err ->
            binding.btnChatSend.isEnabled = true
            if (err != null || msg == null) {
                Toast.makeText(this, err ?: "Failed to send message.", Toast.LENGTH_SHORT).show()
                return@sendMessage
            }
            binding.etChatInput.setText("")
            val added = chatAdapter.upsertMessage(msg)
            updateChatEmptyState()
            if (added && chatAdapter.itemCount > 0) {
                binding.rvChatMessages.smoothScrollToPosition(chatAdapter.itemCount - 1)
            }
        }
    }

    private fun handleChatSnapshotClick() {
        val token = Prefs.getAuthToken(this)
        if (token.isBlank()) {
            Toast.makeText(this, "Link this device first to send snapshots.", Toast.LENGTH_SHORT).show()
            return
        }
        val service = streamService
        if (isStreamActive() && service != null) {
            binding.btnChatSnapshot.isEnabled = false
            service.captureSnapshotDataUrl { dataUrl ->
                binding.btnChatSnapshot.isEnabled = true
                if (dataUrl.isNullOrBlank()) {
                    Toast.makeText(this, "Video frame not ready yet — try again.", Toast.LENGTH_SHORT).show()
                } else {
                    sendSnapshotPayload(dataUrl)
                }
            }
        } else {
            if (hasPermission(Manifest.permission.CAMERA)) {
                snapshotCameraLauncher.launch(null)
            } else {
                snapshotCameraPermLauncher.launch(Manifest.permission.CAMERA)
            }
        }
    }

    private fun sendSnapshotPayload(dataUrl: String) {
        val token = Prefs.getAuthToken(this)
        if (token.isBlank()) return
        val serverUrl = Prefs.getServerUrl(this)
        val deviceId = Prefs.getOrCreateDeviceId(this)
        val caption = binding.etChatInput.text?.toString()?.trim().orEmpty()
        binding.btnChatSnapshot.isEnabled = false

        chatClient?.sendMessage(
            serverUrl = serverUrl,
            authToken = token,
            deviceId = deviceId,
            kind = "snapshot",
            text = caption,
            imageDataUrl = dataUrl
        ) { msg, err ->
            binding.btnChatSnapshot.isEnabled = true
            if (err != null || msg == null) {
                Toast.makeText(this, err ?: "Failed to send snapshot.", Toast.LENGTH_SHORT).show()
                return@sendMessage
            }
            if (caption.isNotEmpty()) {
                binding.etChatInput.setText("")
            }
            val added = chatAdapter.upsertMessage(msg)
            updateChatEmptyState()
            if (added && chatAdapter.itemCount > 0) {
                binding.rvChatMessages.smoothScrollToPosition(chatAdapter.itemCount - 1)
            }
        }
    }

    private fun openPhotoLightbox(msg: ChatMessage) {
        val bmp = ImageCodec.decodeDataUrlBitmap(msg.id, msg.imageDataUrl) ?: return
        binding.ivLightboxPhoto.setImageBitmap(bmp)
        binding.tvLightboxCaption.text = msg.text.ifBlank { "${msg.senderName} Snapshot" }
        binding.photoLightboxOverlay.visibility = View.VISIBLE
    }

    private fun refreshAccountUI() {
        val token = Prefs.getAuthToken(this)
        val username = Prefs.getAuthUsername(this)
        val loggedIn = token.isNotBlank() && username.isNotBlank()
        val isDeviceScope = Prefs.getAuthScope(this) == "device"
        binding.accountLoggedOutBox.visibility = if (loggedIn) View.GONE else View.VISIBLE
        binding.accountLoggedInBox.visibility = if (loggedIn) View.VISIBLE else View.GONE
        if (!isStreamActive()) {
            binding.onboardingScroll.visibility = if (loggedIn) View.GONE else View.VISIBLE
            binding.chatWorkspace.visibility = if (loggedIn) View.VISIBLE else View.GONE
            binding.dmComposerBar.visibility = if (loggedIn) View.VISIBLE else View.GONE
        }
        if (loggedIn) {
            if (isDeviceScope) {
                val assignedId = Prefs.getOrCreateRoomId(this)
                binding.tvSignedInUser.text = "Linked to @$username • ID: $assignedId"
                binding.btnSignOut.text = "Unlink"
            } else {
                binding.tvSignedInUser.text = "Signed in as @$username"
                binding.btnSignOut.text = "Sign Out"
            }
            connectChatIfLinked()
        } else {
            chatClient?.disconnect()
        }
        refreshHeaderIdentity(streamService?.state?.value)
    }

    private fun handleDeepLinkIntent(incoming: Intent?) {
        val dataStr = incoming?.data?.toString()?.takeIf { it.isNotBlank() } ?: return
        val parsed = PairingPayloadParser.parse(dataStr)
        if (parsed != null) {
            incoming.data = null
            beginPairingApproval(parsed)
        }
    }

    private fun handleRawPairingInput(rawText: String) {
        val parsed = PairingPayloadParser.parse(rawText)
        if (parsed == null) {
            Toast.makeText(
                this,
                "Enter a valid 6-digit Pairing Code or scan a PocketCam Pairing QR.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        beginPairingApproval(parsed)
    }

    private fun setPairingControlsEnabled(enabled: Boolean) {
        binding.btnPairCode.isEnabled = enabled
        binding.btnScanPairQr.isEnabled = enabled
        binding.btnAuthSignIn.isEnabled = enabled
        binding.btnAuthRegister.isEnabled = enabled
        binding.btnPairCode.text = if (enabled) "Pair Code" else "Checking..."
    }

    private fun beginPairingApproval(parsed: ParsedPairingInput) {
        if (isStreamActive()) {
            Toast.makeText(this, "Stop active stream before linking to another dashboard.", Toast.LENGTH_LONG).show()
            return
        }
        val targetServer = parsed.serverUrl?.takeIf { it.isNotBlank() }
            ?: binding.etServerUrl.text?.toString()?.trim().orEmpty().ifBlank { Prefs.DEFAULT_SERVER_URL }

        binding.etServerUrl.setText(targetServer)
        Prefs.setServerUrl(this, targetServer)
        binding.etPairingCode.setText(parsed.code)
        setPairingControlsEnabled(false)

        AuthClient.previewPairingCode(targetServer, parsed.code) { ownerUsername, err ->
            setPairingControlsEnabled(true)
            if (err != null || ownerUsername.isNullOrBlank()) {
                Toast.makeText(this, err ?: "Invalid or expired pairing code.", Toast.LENGTH_LONG).show()
                return@previewPairingCode
            }

            MaterialAlertDialogBuilder(this)
                .setTitle("Link Phone to $ownerUsername?")
                .setMessage(
                    "This phone will be assigned a unique Device ID & Room ID under $ownerUsername's PocketCam web dashboard.\n\n" +
                        "Live chat, snapshots, and camera/microphone streaming will appear under that dashboard while active. You can stop streaming or unlink anytime."
                )
                .setPositiveButton("Approve & Connect") { _, _ ->
                    completePairingClaim(targetServer, parsed.code)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun completePairingClaim(serverUrl: String, code: String) {
        val deviceName = binding.etDeviceName.text?.toString()?.trim()
            ?.takeIf { it.isNotBlank() } ?: Prefs.getDeviceLabel(this)
        setPairingControlsEnabled(false)

        AuthClient.claimPairingCode(serverUrl, code, deviceName) { claim, err ->
            setPairingControlsEnabled(true)
            if (err != null || claim == null) {
                Toast.makeText(this, err ?: "Failed to pair device.", Toast.LENGTH_LONG).show()
                return@claimPairingCode
            }
            Prefs.savePairedDeviceSession(
                context = this,
                token = claim.token,
                ownerUsername = claim.ownerUsername,
                deviceId = claim.deviceId,
                roomId = claim.roomId,
                deviceName = claim.deviceName
            )
            binding.etPairingCode.setText("")
            binding.etRoomId.setText(claim.roomId)
            binding.etDeviceName.setText(claim.deviceName)
            binding.switchPinEnabled.isChecked = false
            binding.tilPin.visibility = View.GONE
            binding.switchAutoStart.isChecked = true
            refreshAccountUI()
            Toast.makeText(
                this,
                "Linked to ${claim.ownerUsername} (ID: ${claim.roomId}). Direct Chat & Camera ready!",
                Toast.LENGTH_LONG
            ).show()
            selectedSource = StreamSource.CAMERA
            updateSourceButtonsUI()
            requestPermissionsFor(StreamSource.CAMERA, switchWhileLive = false)
        }
    }

    private fun performAccountAuth(register: Boolean) {
        val rawServer = binding.etServerUrl.text?.toString()?.trim().orEmpty()
        val username = binding.etAuthUsername.text?.toString()?.trim().orEmpty()
        val password = binding.etAuthPassword.text?.toString().orEmpty()

        if (rawServer.isBlank()) {
            Toast.makeText(this, "Enter Signaling Server URL first.", Toast.LENGTH_SHORT).show()
            return
        }
        if (username.length < 3 || password.length < 4) {
            Toast.makeText(
                this,
                "Username (3+ chars) and Password (4+ chars) required.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        Prefs.setServerUrl(this, rawServer)
        binding.btnAuthSignIn.isEnabled = false
        binding.btnAuthRegister.isEnabled = false
        binding.btnAuthSignIn.text = "Please wait..."

        AuthClient.authenticate(rawServer, username, password, register) { token, cleanUser, err ->
            if (err != null || token.isNullOrBlank() || cleanUser.isNullOrBlank()) {
                binding.btnAuthSignIn.isEnabled = true
                binding.btnAuthRegister.isEnabled = true
                binding.btnAuthSignIn.text = "Sign In"
                Toast.makeText(this, err ?: "Authentication failed", Toast.LENGTH_LONG).show()
                return@authenticate
            }
            Prefs.saveAuthSession(this, token, cleanUser)
            val deviceId = Prefs.getOrCreateDeviceId(this)
            val localRoomId = Prefs.getOrCreateRoomId(this)
            val label = binding.etDeviceName.text?.toString()?.trim()
                ?.takeIf { it.isNotBlank() } ?: Prefs.getDeviceLabel(this)

            AuthClient.registerDevice(rawServer, token, deviceId, localRoomId, label) { assignedRoom, _ ->
                binding.btnAuthSignIn.isEnabled = true
                binding.btnAuthRegister.isEnabled = true
                binding.btnAuthSignIn.text = "Sign In"
                if (!assignedRoom.isNullOrBlank()) {
                    Prefs.setRoomId(this, assignedRoom)
                    binding.etRoomId.setText(assignedRoom)
                } else {
                    binding.etRoomId.setText(localRoomId)
                }
                binding.etAuthPassword.setText("")
                refreshAccountUI()
                Toast.makeText(
                    this,
                    "Signed in as @$cleanUser. Direct Chat & Live Camera ready!",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun maybeAutoStartCamera() {
        if (autoStartAttempted) return
        autoStartAttempted = true
        if (Prefs.getAuthToken(this).isBlank() || !Prefs.isAutoStartEnabled(this)) return
        if (isStreamActive()) return
        if (!hasPermission(Manifest.permission.CAMERA) || !hasPermission(Manifest.permission.RECORD_AUDIO)) {
            return
        }
        if (validateConfigInputs()) {
            startStreamService(StreamSource.CAMERA, null)
        }
    }
}

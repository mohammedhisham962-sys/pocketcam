package com.pocketcam.camera.webrtc

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.pocketcam.camera.model.CameraLens
import com.pocketcam.camera.model.OrientationMode
import com.pocketcam.camera.model.StreamSource
import com.pocketcam.camera.model.VideoQualityPreset
import com.pocketcam.camera.util.ImageCodec
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

class CameraXWebRtcManager(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onCameraStateUpdated(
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
        )
        fun onSendSignal(viewerId: String, payload: JSONObject)
        fun onRemoteControlCommand(viewerId: String, command: JSONObject)
        fun onViewerDataChannelOpen(viewerId: String)
        fun onScreenProjectionStopped()
        fun onError(message: String)
    }

    private data class PeerSession(
        val viewerId: String,
        val peerConnection: PeerConnection,
        var dataChannel: DataChannel? = null,
        var remoteDescSet: Boolean = false,
        val pendingIce: MutableList<IceCandidate> = mutableListOf(),
        var remoteAudioTrack: AudioTrack? = null,
        var talkbackRequested: Boolean = false,
        var iceRestartAttempted: Boolean = false,
        var pendingDisconnectCheck: Runnable? = null
    )

    val eglBase: EglBase = EglBase.create()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val peers = ConcurrentHashMap<String, PeerSession>()

    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var cameraTextureHelper: SurfaceTextureHelper? = null
    private var screenTextureHelper: SurfaceTextureHelper? = null
    private var screenCapturer: ScreenCapturerAndroid? = null
    private var stoppingScreenIntentionally = false

    private var videoSource: VideoSource? = null
    private var audioSource: AudioSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var localAudioTrack: AudioTrack? = null
    private var attachedRenderer: SurfaceViewRenderer? = null

    private var cameraProvider: ProcessCameraProvider? = null
    private var activeCamera: Camera? = null
    private var activePreview: Preview? = null
    private var orientationListener: OrientationEventListener? = null
    private var lastTargetRotation: Int = Surface.ROTATION_0

    private var currentSource: StreamSource = StreamSource.CAMERA
    private var currentLens: CameraLens = CameraLens.BACK
    private var torchEnabled: Boolean = false
    private var hasFlash: Boolean = false
    private var zoomRatio: Float = 1.0f
    private var minZoom: Float = 1.0f
    private var maxZoom: Float = 4.0f
    private var micEnabled: Boolean = true
    private var currentQuality: VideoQualityPreset = VideoQualityPreset.FHD_1080
    private var orientationMode: OrientationMode = OrientationMode.AUTO
    private var exposureIndex: Int = 0
    private var minExposure: Int = 0
    private var maxExposure: Int = 0
    private var talkbackRouted: Boolean = false
    private var savedAudioMode: Int = AudioManager.MODE_NORMAL
    private var savedSpeakerphoneOn: Boolean = false

    @Volatile
    private var started = false
    @Volatile
    private var releasing = false

    private var customIceServers: List<PeerConnection.IceServer> = emptyList()
    private var iceServers: List<PeerConnection.IceServer> = listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer()
    )

    fun setCustomTurnServer(urlRaw: String, username: String, password: String) {
        val cleaned = urlRaw.trim()
        if (cleaned.isEmpty()) {
            customIceServers = emptyList()
            return
        }
        val urls = cleaned.split(Regex("[\\s,]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { if (it.startsWith("turn:", true) || it.startsWith("turns:", true) || it.startsWith("stun:", true)) it else "turn:$it" }
        if (urls.isEmpty()) {
            customIceServers = emptyList()
            return
        }
        val builder = PeerConnection.IceServer.builder(urls)
        if (username.isNotBlank()) builder.setUsername(username.trim())
        if (password.isNotBlank()) builder.setPassword(password.trim())
        customIceServers = listOf(builder.createIceServer())
    }

    fun startCapture(
        initialSource: StreamSource = StreamSource.CAMERA,
        projectionData: Intent? = null,
        initialQuality: VideoQualityPreset = VideoQualityPreset.FHD_1080,
        initialOrientation: OrientationMode = OrientationMode.AUTO
    ) {
        if (started) return
        releasing = false
        started = true
        currentQuality = initialQuality
        orientationMode = initialOrientation
        lastTargetRotation = when (initialOrientation) {
            OrientationMode.PORTRAIT -> Surface.ROTATION_0
            OrientationMode.LANDSCAPE -> Surface.ROTATION_90
            OrientationMode.AUTO -> Surface.ROTATION_0
        }

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )

        val audioDeviceModule = JavaAudioDeviceModule.builder(context.applicationContext)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()

        peerConnectionFactory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioDeviceModule)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .createPeerConnectionFactory()

        audioDeviceModule.release()

        val factory = peerConnectionFactory ?: return

        videoSource = factory.createVideoSource(false)
        localVideoTrack = factory.createVideoTrack("pocketcam-video", videoSource).apply {
            setEnabled(true)
        }

        val audioConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googTypingNoiseDetection", "true"))
        }
        audioSource = factory.createAudioSource(audioConstraints)
        localAudioTrack = factory.createAudioTrack("pocketcam-audio", audioSource).apply {
            setEnabled(micEnabled)
        }

        if (initialSource == StreamSource.SCREEN && projectionData != null) {
            switchToScreen(projectionData)
        } else {
            switchToCamera()
        }
    }

    fun switchToCamera() {
        runOnMain {
            if (!started || releasing) return@runOnMain
            stopScreenCaptureInternal()
            currentSource = StreamSource.CAMERA

            if (cameraTextureHelper == null) {
                cameraTextureHelper = SurfaceTextureHelper.create("PocketCamCapture", eglBase.eglBaseContext)
                cameraTextureHelper?.startListening { frame ->
                    if (!releasing) {
                        videoSource?.capturerObserver?.onFrameCaptured(frame)
                    }
                }
            }

            attachedRenderer?.let { renderer ->
                localVideoTrack?.removeSink(renderer)
                localVideoTrack?.addSink(renderer)
                renderer.setMirror(currentLens == CameraLens.FRONT)
            }

            ensureOrientationListener()
            bindCamera()
        }
    }

    private fun ensureOrientationListener() {
        if (orientationListener == null) {
            orientationListener = object : OrientationEventListener(context.applicationContext) {
                override fun onOrientationChanged(orientation: Int) {
                    if (orientation == ORIENTATION_UNKNOWN || orientationMode != OrientationMode.AUTO) {
                        return
                    }
                    // Use generous hysteresis bands around 45/135/225/315 so flat/tabletop resting never flickers
                    val candidate: Int? = when {
                        orientation >= 337 || orientation < 23 -> Surface.ROTATION_0
                        orientation in 67..113 -> Surface.ROTATION_270
                        orientation in 157..203 -> Surface.ROTATION_180
                        orientation in 247..293 -> Surface.ROTATION_90
                        else -> null
                    }
                    if (candidate != null && candidate != lastTargetRotation) {
                        lastTargetRotation = candidate
                        runOnMain {
                            if (orientationMode == OrientationMode.AUTO) {
                                activePreview?.targetRotation = candidate
                            }
                        }
                    }
                }
            }
        }
        if (orientationMode == OrientationMode.AUTO) {
            orientationListener?.let { if (it.canDetectOrientation()) it.enable() }
        } else {
            orientationListener?.disable()
        }
    }

    fun switchToScreen(projectionData: Intent) {
        runOnMain {
            if (!started || releasing) return@runOnMain
            stopCameraCaptureInternal()
            stopScreenCaptureInternal()

            currentSource = StreamSource.SCREEN
            torchEnabled = false
            hasFlash = false
            minZoom = 1.0f
            maxZoom = 1.0f
            zoomRatio = 1.0f
            exposureIndex = 0
            minExposure = 0
            maxExposure = 0

            attachedRenderer?.let { localVideoTrack?.removeSink(it) }

            val helper = SurfaceTextureHelper.create("PocketCamScreen", eglBase.eglBaseContext)
            screenTextureHelper = helper

            stoppingScreenIntentionally = false
            val capturer = ScreenCapturerAndroid(
                projectionData,
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        if (!stoppingScreenIntentionally) {
                            runOnMain {
                                callbacks.onScreenProjectionStopped()
                            }
                        }
                    }
                }
            )
            screenCapturer = capturer

            try {
                capturer.initialize(helper, context.applicationContext, videoSource?.capturerObserver)
                val (width, height) = computeScreenCaptureSize()
                capturer.startCapture(width, height, currentQuality.targetFps)
                notifyCameraState()
            } catch (e: Exception) {
                Log.e("PocketCamWebRTC", "Screen capture start failed", e)
                stopScreenCaptureInternal()
                callbacks.onError("Failed to start screen sharing: ${e.message}")
            }
        }
    }

    private fun computeScreenCaptureSize(): Pair<Int, Int> {
        val metrics = DisplayMetrics()
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            metrics.widthPixels = bounds.width()
            metrics.heightPixels = bounds.height()
        } else {
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
        }

        val rawW = max(16, metrics.widthPixels)
        val rawH = max(16, metrics.heightPixels)
        val maxLongSide = currentQuality.targetWidth.toDouble()
        val longSide = max(rawW, rawH).toDouble()
        val scale = if (longSide > maxLongSide) maxLongSide / longSide else 1.0

        val alignedW = ((((rawW * scale) / 16.0).roundToInt()) * 16).coerceAtLeast(16)
        val alignedH = ((((rawH * scale) / 16.0).roundToInt()) * 16).coerceAtLeast(16)
        return alignedW to alignedH
    }

    private fun stopCameraCaptureInternal() {
        orientationListener?.disable()
        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }
        activeCamera = null
        activePreview = null
        try {
            cameraTextureHelper?.stopListening()
            cameraTextureHelper?.dispose()
        } catch (_: Exception) {
        }
        cameraTextureHelper = null
    }

    private fun stopScreenCaptureInternal() {
        val capturer = screenCapturer
        screenCapturer = null
        if (capturer != null) {
            stoppingScreenIntentionally = true
            try {
                capturer.stopCapture()
            } catch (_: Exception) {
            }
            try {
                capturer.dispose()
            } catch (_: Exception) {
            }
        }
        try {
            screenTextureHelper?.dispose()
        } catch (_: Exception) {
        }
        screenTextureHelper = null
    }

    fun updateIceServers(iceServersJson: JSONArray) {
        val parsed = mutableListOf<PeerConnection.IceServer>()
        for (i in 0 until iceServersJson.length()) {
            val obj = iceServersJson.optJSONObject(i) ?: continue
            val urlsVal = obj.opt("urls") ?: continue
            val urlsList = when (urlsVal) {
                is String -> listOf(urlsVal)
                is JSONArray -> (0 until urlsVal.length()).mapNotNull { idx ->
                    urlsVal.optString(idx).takeIf { it.isNotBlank() }
                }
                else -> emptyList()
            }
            if (urlsList.isEmpty()) continue
            val builder = PeerConnection.IceServer.builder(urlsList)
            val username = obj.optString("username")
            val credential = obj.optString("credential")
            if (username.isNotBlank()) builder.setUsername(username)
            if (credential.isNotBlank()) builder.setPassword(credential)
            parsed.add(builder.createIceServer())
        }
        if (parsed.isNotEmpty() || customIceServers.isNotEmpty()) {
            iceServers = (parsed + customIceServers).ifEmpty { iceServers }
        }
    }

    fun attachLocalRenderer(renderer: SurfaceViewRenderer) {
        if (releasing) return
        if (attachedRenderer === renderer) {
            if (currentSource == StreamSource.CAMERA) {
                localVideoTrack?.removeSink(renderer)
                localVideoTrack?.addSink(renderer)
            }
            return
        }
        attachedRenderer?.let { prev -> localVideoTrack?.removeSink(prev) }
        attachedRenderer = renderer
        if (currentSource == StreamSource.CAMERA) {
            renderer.setMirror(currentLens == CameraLens.FRONT)
            localVideoTrack?.addSink(renderer)
        }
    }

    fun detachLocalRenderer(renderer: SurfaceViewRenderer) {
        if (attachedRenderer === renderer) {
            localVideoTrack?.removeSink(renderer)
            attachedRenderer = null
        }
    }

    private fun executeCameraSurfaceTask(action: Runnable) {
        if (!releasing && !cameraExecutor.isShutdown) {
            try {
                cameraExecutor.execute(action)
                return
            } catch (_: Exception) {
            }
        }
        action.run()
    }

    private fun buildPreviewUseCase(
        provider: ProcessCameraProvider,
        selector: CameraSelector,
        quality: VideoQualityPreset,
        useCamera2Tuning: Boolean
    ): Preview {
        val resolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(quality.targetWidth, quality.targetHeight),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        val previewBuilder = Preview.Builder()
            .setResolutionSelector(resolutionSelector)
            .setTargetRotation(lastTargetRotation)
        if (useCamera2Tuning) {
            applyCamera2QualityOptions(previewBuilder, provider, selector, quality)
        }
        val preview = previewBuilder.build()
        preview.setSurfaceProvider(ContextCompat.getMainExecutor(context)) { request ->
            val helper = cameraTextureHelper
            if (helper == null || releasing) {
                request.willNotProvideSurface()
                return@setSurfaceProvider
            }
            val size = request.resolution
            helper.setTextureSize(size.width, size.height)
            request.setTransformationInfoListener(cameraExecutor) { info ->
                helper.setFrameRotation(info.rotationDegrees)
            }
            val surface = Surface(helper.surfaceTexture)
            request.provideSurface(surface, { r -> executeCameraSurfaceTask(r) }) {
                surface.release()
            }
        }
        return preview
    }

    private fun bindPreviewWithFallback(
        provider: ProcessCameraProvider,
        selector: CameraSelector,
        quality: VideoQualityPreset
    ): Pair<Camera, Preview> {
        val attempts = listOf(
            quality to true,
            quality to false,
            VideoQualityPreset.HD_720 to false
        ).distinct()

        var lastException: Exception? = null
        for ((preset, withCamera2Tuning) in attempts) {
            try {
                val preview = buildPreviewUseCase(provider, selector, preset, withCamera2Tuning)
                provider.unbindAll()
                val cam = provider.bindToLifecycle(lifecycleOwner, selector, preview)
                return cam to preview
            } catch (e: Exception) {
                Log.w(
                    "PocketCamWebRTC",
                    "Camera bind attempt (${preset.id}, camera2=$withCamera2Tuning) failed: ${e.message}"
                )
                lastException = e
            }
        }
        throw lastException ?: IllegalStateException("Camera binding failed")
    }

    private fun bindCamera() {
        if (!started || releasing || currentSource != StreamSource.CAMERA) return
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            if (!started || releasing || currentSource != StreamSource.CAMERA) return@addListener
            try {
                val provider = providerFuture.get()
                cameraProvider = provider
                val selector = if (currentLens == CameraLens.BACK) {
                    CameraSelector.DEFAULT_BACK_CAMERA
                } else {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                }

                val (camera, preview) = bindPreviewWithFallback(provider, selector, currentQuality)
                activePreview = preview
                activeCamera = camera

                hasFlash = camera.cameraInfo.hasFlashUnit()
                if (!hasFlash) {
                    torchEnabled = false
                } else if (torchEnabled) {
                    camera.cameraControl.enableTorch(true)
                }

                val zoomState = camera.cameraInfo.zoomState.value
                minZoom = zoomState?.minZoomRatio ?: 1.0f
                maxZoom = zoomState?.maxZoomRatio ?: 4.0f
                zoomRatio = (zoomState?.zoomRatio ?: 1.0f).coerceIn(minZoom, maxZoom)

                val expState = camera.cameraInfo.exposureState
                if (expState.isExposureCompensationSupported) {
                    val range = expState.exposureCompensationRange
                    minExposure = range.lower
                    maxExposure = range.upper
                    exposureIndex = exposureIndex.coerceIn(minExposure, maxExposure)
                    if (exposureIndex != 0) {
                        camera.cameraControl.setExposureCompensationIndex(exposureIndex)
                    }
                } else {
                    minExposure = 0
                    maxExposure = 0
                    exposureIndex = 0
                }

                attachedRenderer?.setMirror(currentLens == CameraLens.FRONT)
                notifyCameraState()
            } catch (e: Exception) {
                Log.e("PocketCamWebRTC", "CameraX bind failed", e)
                callbacks.onError("Failed to start camera: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun applyCamera2QualityOptions(
        previewBuilder: Preview.Builder,
        provider: ProcessCameraProvider,
        selector: CameraSelector,
        quality: VideoQualityPreset
    ) {
        try {
            val cameraInfo = selector.filter(provider.availableCameraInfos).firstOrNull() ?: return
            val chars = Camera2CameraInfo.extractCameraCharacteristics(cameraInfo)
            val extender = Camera2Interop.Extender(previewBuilder)

            selectBestFpsRange(
                chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES),
                quality.targetFps
            )?.let { fpsRange ->
                extender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            }

            val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            if (afModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true) {
                extender.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                )
            }

            val videoStabModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            val opticalStabModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    videoStabModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION) == true -> {
                    extender.setCaptureRequestOption(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                    )
                }
                videoStabModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true -> {
                    extender.setCaptureRequestOption(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    )
                }
                opticalStabModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true -> {
                    extender.setCaptureRequestOption(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                    )
                }
            }

            val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            if (nrModes?.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST) == true) {
                extender.setCaptureRequestOption(
                    CaptureRequest.NOISE_REDUCTION_MODE,
                    CaptureRequest.NOISE_REDUCTION_MODE_FAST
                )
            }
        } catch (e: Exception) {
            Log.w("PocketCamWebRTC", "Camera2 quality interop skipped", e)
        }
    }

    private fun selectBestFpsRange(ranges: Array<Range<Int>>?, targetFps: Int): Range<Int>? {
        if (ranges.isNullOrEmpty()) return null
        val exactUpper = ranges.filter { it.upper == targetFps }
        val pool = when {
            exactUpper.isNotEmpty() -> exactUpper
            else -> {
                val above = ranges.filter { it.upper > targetFps }
                if (above.isNotEmpty()) {
                    val minUpper = above.minOf { it.upper }
                    above.filter { it.upper == minUpper }
                } else {
                    val maxUpper = ranges.maxOf { it.upper }
                    ranges.filter { it.upper == maxUpper }
                }
            }
        }
        return pool.maxByOrNull { it.lower }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    fun switchCamera() {
        runOnMain {
            if (!started || releasing || currentSource != StreamSource.CAMERA) return@runOnMain
            currentLens = if (currentLens == CameraLens.BACK) CameraLens.FRONT else CameraLens.BACK
            torchEnabled = false
            zoomRatio = 1.0f
            exposureIndex = 0
            bindCamera()
        }
    }

    fun setTorch(enabled: Boolean) {
        runOnMain {
            if (!started || releasing || currentSource != StreamSource.CAMERA) return@runOnMain
            val cam = activeCamera ?: return@runOnMain
            if (!cam.cameraInfo.hasFlashUnit()) {
                torchEnabled = false
                notifyCameraState()
                return@runOnMain
            }
            torchEnabled = enabled
            cam.cameraControl.enableTorch(enabled)
            notifyCameraState()
        }
    }

    fun setZoom(ratio: Float) {
        runOnMain {
            if (!started || releasing || currentSource != StreamSource.CAMERA) return@runOnMain
            val cam = activeCamera ?: return@runOnMain
            val clamped = ratio.coerceIn(minZoom, maxZoom)
            zoomRatio = clamped
            cam.cameraControl.setZoomRatio(clamped)
            notifyCameraState()
        }
    }

    fun setExposureIndex(index: Int) {
        runOnMain {
            if (!started || releasing || currentSource != StreamSource.CAMERA) return@runOnMain
            val cam = activeCamera ?: return@runOnMain
            val expState = cam.cameraInfo.exposureState
            if (!expState.isExposureCompensationSupported) return@runOnMain
            val range = expState.exposureCompensationRange
            minExposure = range.lower
            maxExposure = range.upper
            val clamped = index.coerceIn(minExposure, maxExposure)
            exposureIndex = clamped
            cam.cameraControl.setExposureCompensationIndex(clamped)
            notifyCameraState()
        }
    }

    fun tapFocus(nx: Float, ny: Float) {
        runOnMain {
            if (!started || releasing || currentSource != StreamSource.CAMERA) return@runOnMain
            val cam = activeCamera ?: return@runOnMain
            val preview = activePreview ?: return@runOnMain
            val x = nx.coerceIn(0.02f, 0.98f)
            val y = ny.coerceIn(0.02f, 0.98f)
            try {
                val point = SurfaceOrientedMeteringPointFactory(1f, 1f, preview).createPoint(x, y)
                val action = FocusMeteringAction.Builder(
                    point,
                    FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                )
                    .setAutoCancelDuration(4, TimeUnit.SECONDS)
                    .build()
                cam.cameraControl.startFocusAndMetering(action)
            } catch (e: Exception) {
                Log.w("PocketCamWebRTC", "Tap to focus skipped", e)
            }
        }
    }

    fun setOrientationMode(mode: OrientationMode) {
        runOnMain {
            if (releasing) return@runOnMain
            orientationMode = mode
            when (mode) {
                OrientationMode.PORTRAIT -> lastTargetRotation = Surface.ROTATION_0
                OrientationMode.LANDSCAPE -> lastTargetRotation = Surface.ROTATION_90
                OrientationMode.AUTO -> Unit
            }
            ensureOrientationListener()
            activePreview?.targetRotation = lastTargetRotation
            notifyCameraState()
        }
    }

    fun setMicEnabled(enabled: Boolean) {
        runOnMain {
            if (releasing) return@runOnMain
            micEnabled = enabled
            localAudioTrack?.setEnabled(enabled)
            notifyCameraState()
        }
    }

    fun setVideoQuality(preset: VideoQualityPreset) {
        runOnMain {
            if (releasing) return@runOnMain
            val changed = preset != currentQuality
            currentQuality = preset
            for (session in peers.values) {
                applyVideoSenderParameters(session.peerConnection, preset)
            }
            if (started && changed) {
                if (currentSource == StreamSource.CAMERA) {
                    bindCamera()
                } else {
                    val (width, height) = computeScreenCaptureSize()
                    try {
                        screenCapturer?.changeCaptureFormat(width, height, preset.targetFps)
                    } catch (e: Exception) {
                        Log.w("PocketCamWebRTC", "Failed to resize screen capture format", e)
                    }
                }
            }
            notifyCameraState()
        }
    }

    fun hasActiveMediaPeers(): Boolean = peers.values.any { session ->
        try {
            val s = session.peerConnection.iceConnectionState()
            s == PeerConnection.IceConnectionState.CONNECTED ||
                s == PeerConnection.IceConnectionState.COMPLETED
        } catch (_: Exception) {
            false
        }
    }

    fun createOfferForViewer(viewerId: String) {
        runOnMain {
            if (!started || releasing) return@runOnMain
            val factory = peerConnectionFactory ?: return@runOnMain
            val existing = peers[viewerId]
            if (existing != null) {
                val state = existing.peerConnection.iceConnectionState()
                if (state == PeerConnection.IceConnectionState.CONNECTED ||
                    state == PeerConnection.IceConnectionState.COMPLETED
                ) {
                    renegotiateForViewerInternal(viewerId, iceRestart = false)
                    callbacks.onViewerDataChannelOpen(viewerId)
                    return@runOnMain
                }
            }
            removeViewerInternal(viewerId)

            val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            }

            val pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                    mainHandler.post {
                        if (releasing) return@post
                        val session = peers[viewerId] ?: return@post
                        session.pendingDisconnectCheck?.let {
                            mainHandler.removeCallbacks(it)
                            session.pendingDisconnectCheck = null
                        }
                        when (newState) {
                            PeerConnection.IceConnectionState.CONNECTED,
                            PeerConnection.IceConnectionState.COMPLETED -> {
                                session.iceRestartAttempted = false
                                val q = currentQuality
                                try {
                                    session.peerConnection.setBitrate(
                                        q.minBitrateBps,
                                        q.startBitrateBps,
                                        q.maxBitrateBps
                                    )
                                } catch (_: Exception) {
                                }
                            }
                            PeerConnection.IceConnectionState.DISCONNECTED -> {
                                val check = Runnable {
                                    if (!releasing && !session.iceRestartAttempted) {
                                        val cur = peers[viewerId]?.peerConnection?.iceConnectionState()
                                        if (cur == PeerConnection.IceConnectionState.DISCONNECTED) {
                                            session.iceRestartAttempted = true
                                            renegotiateForViewerInternal(viewerId, iceRestart = true)
                                        }
                                    }
                                }
                                session.pendingDisconnectCheck = check
                                mainHandler.postDelayed(check, 4000)
                            }
                            PeerConnection.IceConnectionState.FAILED -> {
                                if (!session.iceRestartAttempted) {
                                    session.iceRestartAttempted = true
                                    renegotiateForViewerInternal(viewerId, iceRestart = true)
                                } else {
                                    removeViewerInternal(viewerId)
                                }
                            }
                            PeerConnection.IceConnectionState.CLOSED -> {
                                removeViewerInternal(viewerId)
                            }
                            else -> Unit
                        }
                    }
                }
                override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {}
                override fun onIceCandidate(candidate: IceCandidate?) {
                    candidate ?: return
                    if (releasing) return
                    val payload = JSONObject()
                        .put("candidate", candidate.sdp)
                        .put("sdpMid", candidate.sdpMid)
                        .put("sdpMLineIndex", candidate.sdpMLineIndex)
                    callbacks.onSendSignal(viewerId, payload)
                }
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
                override fun onAddStream(stream: MediaStream?) {}
                override fun onRemoveStream(stream: MediaStream?) {}
                override fun onDataChannel(dc: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                    handleIncomingRemoteTrack(viewerId, receiver?.track())
                }
                override fun onTrack(transceiver: RtpTransceiver?) {
                    handleIncomingRemoteTrack(viewerId, transceiver?.receiver?.track())
                }
            }) ?: return@runOnMain

            localVideoTrack?.let { pc.addTrack(it, listOf("pocketcam-stream")) }
            localAudioTrack?.let { pc.addTrack(it, listOf("pocketcam-stream")) }
            applyVideoSenderParameters(pc, currentQuality)

            val dc = pc.createDataChannel("controls", DataChannel.Init().apply { ordered = true })
            dc.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) {}
                override fun onStateChange() {
                    if (releasing) return
                    if (dc.state() == DataChannel.State.OPEN) {
                        callbacks.onViewerDataChannelOpen(viewerId)
                    }
                }
                override fun onMessage(buffer: DataChannel.Buffer?) {
                    buffer ?: return
                    if (releasing) return
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    val text = String(bytes, Charsets.UTF_8)
                    try {
                        callbacks.onRemoteControlCommand(viewerId, JSONObject(text))
                    } catch (_: Exception) {
                    }
                }
            })

            val session = PeerSession(viewerId, pc, dc)
            peers[viewerId] = session
            createAndSendOffer(session, iceRestart = false)
        }
    }

    fun renegotiateForViewer(viewerId: String, iceRestart: Boolean = false) {
        runOnMain {
            renegotiateForViewerInternal(viewerId, iceRestart)
        }
    }

    private fun renegotiateForViewerInternal(viewerId: String, iceRestart: Boolean) {
        if (!started || releasing) return
        val session = peers[viewerId] ?: return
        createAndSendOffer(session, iceRestart)
    }

    private fun createAndSendOffer(session: PeerSession, iceRestart: Boolean) {
        val pc = session.peerConnection
        val offerConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            if (iceRestart) {
                mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            }
        }
        val offerQuality = currentQuality
        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                sdp ?: return
                val tunedDescription = SdpMediaOptimizer.optimizeOfferSdp(sdp.description, offerQuality)
                val tunedSdp = SessionDescription(sdp.type, tunedDescription)
                mainHandler.post {
                    if (releasing || peers[session.viewerId] !== session) return@post
                    pc.setLocalDescription(object : SimpleSdpObserver() {
                        override fun onSetSuccess() {
                            val payload = JSONObject()
                                .put("sdpType", "offer")
                                .put("sdp", tunedSdp.description)
                            callbacks.onSendSignal(session.viewerId, payload)
                        }

                        override fun onSetFailure(error: String?) {
                            Log.w("PocketCamWebRTC", "Optimized SDP rejected ($error), falling back to default SDP")
                            mainHandler.post {
                                if (releasing || peers[session.viewerId] !== session) return@post
                                pc.setLocalDescription(object : SimpleSdpObserver() {
                                    override fun onSetSuccess() {
                                        val payload = JSONObject()
                                            .put("sdpType", "offer")
                                            .put("sdp", sdp.description)
                                        callbacks.onSendSignal(session.viewerId, payload)
                                    }
                                }, sdp)
                            }
                        }
                    }, tunedSdp)
                }
            }
        }, offerConstraints)
    }

    private fun handleIncomingRemoteTrack(viewerId: String, track: org.webrtc.MediaStreamTrack?) {
        val remoteAudio = track as? AudioTrack ?: return
        mainHandler.post {
            if (releasing) return@post
            val session = peers[viewerId] ?: return@post
            session.remoteAudioTrack = remoteAudio
            try {
                remoteAudio.setEnabled(session.talkbackRequested)
                remoteAudio.setVolume(if (session.talkbackRequested) 1.0 else 0.0)
            } catch (_: Exception) {
            }
            updateTalkbackAudioRouting()
        }
    }

    fun setViewerTalkback(viewerId: String, enabled: Boolean) {
        runOnMain {
            if (releasing) return@runOnMain
            val session = peers[viewerId] ?: return@runOnMain
            session.talkbackRequested = enabled
            session.remoteAudioTrack?.let { track ->
                try {
                    track.setEnabled(enabled)
                    track.setVolume(if (enabled) 1.0 else 0.0)
                } catch (_: Exception) {
                }
            }
            updateTalkbackAudioRouting()
        }
    }

    private fun updateTalkbackAudioRouting() {
        val anyActiveTalkback = peers.values.any { it.talkbackRequested }
        enableSpeakerRouting(anyActiveTalkback)
        notifyCameraState()
    }

    private fun enableSpeakerRouting(enable: Boolean) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            if (enable && !talkbackRouted) {
                savedAudioMode = am.mode
                @Suppress("DEPRECATION")
                savedSpeakerphoneOn = am.isSpeakerphoneOn
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
                talkbackRouted = true
            } else if (!enable && talkbackRouted) {
                am.mode = savedAudioMode
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = savedSpeakerphoneOn
                talkbackRouted = false
            }
        } catch (e: Exception) {
            Log.w("PocketCamWebRTC", "Audio routing update failed", e)
        }
    }

    private fun applyVideoSenderParameters(pc: PeerConnection, preset: VideoQualityPreset) {
        try {
            pc.setBitrate(preset.minBitrateBps, preset.startBitrateBps, preset.maxBitrateBps)
        } catch (e: Exception) {
            Log.w("PocketCamWebRTC", "Unable to set PeerConnection bitrate", e)
        }
        val videoSender = pc.senders.firstOrNull { it.track()?.kind() == "video" } ?: return
        try {
            val params = videoSender.parameters
            params.degradationPreference = if (preset.maintainFramerate) {
                RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            } else {
                RtpParameters.DegradationPreference.BALANCED
            }
            for (encoding in params.encodings) {
                encoding.maxBitrateBps = preset.maxBitrateBps
                encoding.minBitrateBps = preset.minBitrateBps
                encoding.maxFramerate = preset.targetFps
                encoding.bitratePriority = 4.0
                encoding.networkPriority = 3
            }
            videoSender.parameters = params
        } catch (e: Exception) {
            Log.w("PocketCamWebRTC", "Unable to tune video sender params", e)
        }
    }

    fun handleViewerSignal(viewerId: String, payload: JSONObject) {
        runOnMain {
            if (!started || releasing) return@runOnMain
            val session = peers[viewerId] ?: return@runOnMain
            val sdpType = payload.optString("sdpType")
            if (sdpType == "answer") {
                val sdp = payload.optString("sdp")
                val desc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
                session.peerConnection.setRemoteDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        mainHandler.post {
                            if (releasing || peers[viewerId] !== session) return@post
                            session.remoteDescSet = true
                            for (cand in session.pendingIce) {
                                try {
                                    session.peerConnection.addIceCandidate(cand)
                                } catch (_: Exception) {
                                }
                            }
                            session.pendingIce.clear()
                        }
                    }
                }, desc)
            } else if (payload.has("candidate")) {
                val cand = IceCandidate(
                    payload.optString("sdpMid"),
                    payload.optInt("sdpMLineIndex"),
                    payload.optString("candidate")
                )
                if (session.remoteDescSet) {
                    try {
                        session.peerConnection.addIceCandidate(cand)
                    } catch (_: Exception) {
                    }
                } else {
                    session.pendingIce.add(cand)
                }
            }
        }
    }

    fun sendStatusToViewer(viewerId: String, statusJson: JSONObject): Boolean {
        if (releasing) return false
        val session = peers[viewerId] ?: return false
        val dc = session.dataChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        val bytes = statusJson.toString().toByteArray(Charsets.UTF_8)
        runOnMain {
            if (!releasing && peers[viewerId] === session && dc.state() == DataChannel.State.OPEN) {
                try {
                    dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
                } catch (_: Exception) {
                }
            }
        }
        return true
    }

    fun broadcastStatusDataChannel(statusJson: JSONObject) {
        if (releasing) return
        val bytes = statusJson.toString().toByteArray(Charsets.UTF_8)
        runOnMain {
            if (releasing) return@runOnMain
            for (session in peers.values) {
                val dc = session.dataChannel ?: continue
                try {
                    if (dc.state() == DataChannel.State.OPEN) {
                        dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    fun removeViewer(viewerId: String) {
        runOnMain {
            removeViewerInternal(viewerId)
        }
    }

    private fun removeViewerInternal(viewerId: String) {
        val session = peers.remove(viewerId) ?: return
        session.pendingDisconnectCheck?.let { mainHandler.removeCallbacks(it) }
        session.pendingDisconnectCheck = null
        session.remoteAudioTrack = null
        try {
            session.dataChannel?.close()
            session.dataChannel?.dispose()
        } catch (_: Exception) {
        }
        try {
            session.peerConnection.close()
            session.peerConnection.dispose()
        } catch (_: Exception) {
        }
        if (!releasing) {
            updateTalkbackAudioRouting()
        }
    }

    private fun notifyCameraState() {
        if (releasing) return
        callbacks.onCameraStateUpdated(
            source = currentSource,
            lens = currentLens,
            torchEnabled = torchEnabled,
            hasFlash = hasFlash,
            zoomRatio = zoomRatio,
            minZoom = minZoom,
            maxZoom = maxZoom,
            micEnabled = micEnabled,
            videoQuality = currentQuality,
            orientationMode = orientationMode,
            exposureIndex = exposureIndex,
            minExposure = minExposure,
            maxExposure = maxExposure,
            talkbackActive = talkbackRouted
        )
    }

    fun captureSnapshotDataUrl(onResult: (String?) -> Unit) {
        runOnMain {
            val track = localVideoTrack
            if (!started || releasing || track == null) {
                onResult(null)
                return@runOnMain
            }
            val done = AtomicBoolean(false)
            lateinit var sink: VideoSink
            val timeoutRunnable = Runnable {
                if (done.compareAndSet(false, true)) {
                    try {
                        track.removeSink(sink)
                    } catch (_: Exception) {
                    }
                    onResult(null)
                }
            }
            sink = VideoSink { frame ->
                if (!done.compareAndSet(false, true)) return@VideoSink
                frame.retain()
                val mirrorSnapshot = currentLens == CameraLens.FRONT && currentSource == StreamSource.CAMERA
                mainHandler.post {
                    mainHandler.removeCallbacks(timeoutRunnable)
                    try {
                        track.removeSink(sink)
                    } catch (_: Exception) {
                    }
                }
                cameraExecutor.execute {
                    val dataUrl = try {
                        ImageCodec.encodeVideoFrameToDataUrl(frame, mirror = mirrorSnapshot)
                    } finally {
                        frame.release()
                    }
                    mainHandler.post { onResult(dataUrl) }
                }
            }
            mainHandler.postDelayed(timeoutRunnable, 1800L)
            track.addSink(sink)
        }
    }

    fun stopAndRelease() {
        releasing = true
        started = false
        runOnMain {
            for (viewerId in peers.keys.toList()) {
                removeViewerInternal(viewerId)
            }
            enableSpeakerRouting(false)
            stopCameraCaptureInternal()
            stopScreenCaptureInternal()
            orientationListener = null

            attachedRenderer?.let { localVideoTrack?.removeSink(it) }
            attachedRenderer = null

            try {
                localVideoTrack?.dispose()
            } catch (_: Exception) {
            }
            localVideoTrack = null
            try {
                localAudioTrack?.dispose()
            } catch (_: Exception) {
            }
            localAudioTrack = null
            try {
                videoSource?.dispose()
            } catch (_: Exception) {
            }
            videoSource = null
            try {
                audioSource?.dispose()
            } catch (_: Exception) {
            }
            audioSource = null
            try {
                peerConnectionFactory?.dispose()
            } catch (_: Exception) {
            }
            peerConnectionFactory = null
            try {
                eglBase.release()
            } catch (_: Exception) {
            }
            try {
                cameraExecutor.shutdown()
            } catch (_: Exception) {
            }
        }
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {
            Log.w("PocketCamWebRTC", "SDP create failure: $error")
        }
        override fun onSetFailure(error: String?) {
            Log.w("PocketCamWebRTC", "SDP set failure: $error")
        }
    }
}

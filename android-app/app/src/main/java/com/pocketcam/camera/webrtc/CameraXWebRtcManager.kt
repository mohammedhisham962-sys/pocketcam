package com.pocketcam.camera.webrtc

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.pocketcam.camera.model.CameraLens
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
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class CameraXWebRtcManager(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onCameraStateUpdated(
            lens: CameraLens,
            torchEnabled: Boolean,
            hasFlash: Boolean,
            zoomRatio: Float,
            minZoom: Float,
            maxZoom: Float,
            micEnabled: Boolean
        )
        fun onSendSignal(viewerId: String, payload: JSONObject)
        fun onRemoteControlCommand(viewerId: String, command: JSONObject)
        fun onViewerDataChannelOpen(viewerId: String)
        fun onError(message: String)
    }

    private data class PeerSession(
        val viewerId: String,
        val peerConnection: PeerConnection,
        var dataChannel: DataChannel? = null,
        var remoteDescSet: Boolean = false,
        val pendingIce: MutableList<IceCandidate> = mutableListOf()
    )

    val eglBase: EglBase = EglBase.create()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val peers = ConcurrentHashMap<String, PeerSession>()

    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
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

    private var currentLens: CameraLens = CameraLens.BACK
    private var torchEnabled: Boolean = false
    private var hasFlash: Boolean = false
    private var zoomRatio: Float = 1.0f
    private var minZoom: Float = 1.0f
    private var maxZoom: Float = 4.0f
    private var micEnabled: Boolean = true
    private var started = false

    private var iceServers: List<PeerConnection.IceServer> = listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
    )

    fun startCapture() {
        if (started) return
        started = true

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

        surfaceTextureHelper = SurfaceTextureHelper.create("PocketCamCapture", eglBase.eglBaseContext)
        videoSource = factory.createVideoSource(false)
        surfaceTextureHelper?.startListening { frame ->
            videoSource?.capturerObserver?.onFrameCaptured(frame)
        }
        localVideoTrack = factory.createVideoTrack("pocketcam-video", videoSource).apply {
            setEnabled(true)
        }

        val audioConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
        }
        audioSource = factory.createAudioSource(audioConstraints)
        localAudioTrack = factory.createAudioTrack("pocketcam-audio", audioSource).apply {
            setEnabled(micEnabled)
        }

        attachedRenderer?.let { renderer ->
            localVideoTrack?.addSink(renderer)
            renderer.setMirror(currentLens == CameraLens.FRONT)
        }

        orientationListener = object : OrientationEventListener(context.applicationContext) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val rotation = when {
                    orientation >= 315 || orientation < 45 -> Surface.ROTATION_0
                    orientation in 45..134 -> Surface.ROTATION_270
                    orientation in 135..224 -> Surface.ROTATION_180
                    else -> Surface.ROTATION_90
                }
                if (rotation != lastTargetRotation) {
                    lastTargetRotation = rotation
                    runOnMain {
                        activePreview?.targetRotation = rotation
                    }
                }
            }
        }.apply {
            if (canDetectOrientation()) enable()
        }

        bindCamera()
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
        if (parsed.isNotEmpty()) {
            iceServers = parsed
        }
    }

    fun attachLocalRenderer(renderer: SurfaceViewRenderer) {
        if (attachedRenderer === renderer) return
        attachedRenderer?.let { prev -> localVideoTrack?.removeSink(prev) }
        attachedRenderer = renderer
        renderer.setMirror(currentLens == CameraLens.FRONT)
        localVideoTrack?.addSink(renderer)
    }

    fun detachLocalRenderer(renderer: SurfaceViewRenderer) {
        if (attachedRenderer === renderer) {
            localVideoTrack?.removeSink(renderer)
            attachedRenderer = null
        }
    }

    private fun bindCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            if (!started) return@addListener
            try {
                val provider = providerFuture.get()
                cameraProvider = provider

                val resolutionSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(1280, 720),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()

                val preview = Preview.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setTargetRotation(lastTargetRotation)
                    .build()
                activePreview = preview

                preview.setSurfaceProvider(ContextCompat.getMainExecutor(context)) { request ->
                    val helper = surfaceTextureHelper
                    if (helper == null) {
                        request.willNotProvideSurface()
                        return@setSurfaceProvider
                    }
                    val size = request.resolution
                    helper.setTextureSize(size.width, size.height)
                    request.setTransformationInfoListener(cameraExecutor) { info ->
                        helper.setFrameRotation(info.rotationDegrees)
                    }
                    val surface = Surface(helper.surfaceTexture)
                    request.provideSurface(surface, cameraExecutor) {
                        surface.release()
                    }
                }

                val selector = if (currentLens == CameraLens.BACK) {
                    CameraSelector.DEFAULT_BACK_CAMERA
                } else {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                }

                provider.unbindAll()
                val camera = provider.bindToLifecycle(lifecycleOwner, selector, preview)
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

                attachedRenderer?.setMirror(currentLens == CameraLens.FRONT)
                notifyCameraState()
            } catch (e: Exception) {
                Log.e("PocketCamWebRTC", "CameraX bind failed", e)
                callbacks.onError("Failed to start camera: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(context))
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
            currentLens = if (currentLens == CameraLens.BACK) CameraLens.FRONT else CameraLens.BACK
            torchEnabled = false
            zoomRatio = 1.0f
            bindCamera()
        }
    }

    fun setTorch(enabled: Boolean) {
        runOnMain {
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
            val cam = activeCamera ?: return@runOnMain
            val clamped = ratio.coerceIn(minZoom, maxZoom)
            zoomRatio = clamped
            cam.cameraControl.setZoomRatio(clamped)
            notifyCameraState()
        }
    }

    fun setMicEnabled(enabled: Boolean) {
        runOnMain {
            micEnabled = enabled
            localAudioTrack?.setEnabled(enabled)
            notifyCameraState()
        }
    }

    fun createOfferForViewer(viewerId: String) {
        val factory = peerConnectionFactory ?: return
        removeViewer(viewerId)

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        val sessionHolder = arrayOfNulls<PeerSession>(1)
        val pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                if (newState == PeerConnection.IceConnectionState.FAILED ||
                    newState == PeerConnection.IceConnectionState.CLOSED
                ) {
                    removeViewer(viewerId)
                }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate ?: return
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
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
            override fun onTrack(transceiver: RtpTransceiver?) {}
        }) ?: return

        localVideoTrack?.let { pc.addTrack(it, listOf("pocketcam-stream")) }
        localAudioTrack?.let { pc.addTrack(it, listOf("pocketcam-stream")) }

        val dc = pc.createDataChannel("controls", DataChannel.Init().apply { ordered = true })
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                if (dc.state() == DataChannel.State.OPEN) {
                    callbacks.onViewerDataChannelOpen(viewerId)
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer?) {
                buffer ?: return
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
        sessionHolder[0] = session
        peers[viewerId] = session

        val offerConstraints = MediaConstraints()
        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                sdp ?: return
                pc.setLocalDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        val payload = JSONObject()
                            .put("sdpType", "offer")
                            .put("sdp", sdp.description)
                        callbacks.onSendSignal(viewerId, payload)
                    }
                }, sdp)
            }
        }, offerConstraints)
    }

    fun handleViewerSignal(viewerId: String, payload: JSONObject) {
        val session = peers[viewerId] ?: return
        val sdpType = payload.optString("sdpType")
        if (sdpType == "answer") {
            val sdp = payload.optString("sdp")
            val desc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
            session.peerConnection.setRemoteDescription(object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    synchronized(session) {
                        session.remoteDescSet = true
                        for (cand in session.pendingIce) {
                            session.peerConnection.addIceCandidate(cand)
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
            synchronized(session) {
                if (session.remoteDescSet) {
                    session.peerConnection.addIceCandidate(cand)
                } else {
                    session.pendingIce.add(cand)
                }
            }
        }
    }

    fun sendStatusToViewer(viewerId: String, statusJson: JSONObject): Boolean {
        val dc = peers[viewerId]?.dataChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        val bytes = statusJson.toString().toByteArray(Charsets.UTF_8)
        return dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
    }

    fun broadcastStatusDataChannel(statusJson: JSONObject) {
        val bytes = statusJson.toString().toByteArray(Charsets.UTF_8)
        for (session in peers.values) {
            val dc = session.dataChannel ?: continue
            if (dc.state() == DataChannel.State.OPEN) {
                dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
            }
        }
    }

    fun removeViewer(viewerId: String) {
        val session = peers.remove(viewerId) ?: return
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
    }

    private fun notifyCameraState() {
        callbacks.onCameraStateUpdated(
            lens = currentLens,
            torchEnabled = torchEnabled,
            hasFlash = hasFlash,
            zoomRatio = zoomRatio,
            minZoom = minZoom,
            maxZoom = maxZoom,
            micEnabled = micEnabled
        )
    }

    fun stopAndRelease() {
        started = false
        orientationListener?.disable()
        orientationListener = null
        activePreview = null
        for (viewerId in peers.keys.toList()) {
            removeViewer(viewerId)
        }
        val cleanupWebRtc = {
            attachedRenderer?.let { localVideoTrack?.removeSink(it) }
            attachedRenderer = null

            try {
                surfaceTextureHelper?.stopListening()
                surfaceTextureHelper?.dispose()
            } catch (_: Exception) {
            }
            surfaceTextureHelper = null

            localVideoTrack?.dispose()
            localVideoTrack = null
            localAudioTrack?.dispose()
            localAudioTrack = null
            videoSource?.dispose()
            videoSource = null
            audioSource?.dispose()
            audioSource = null
            peerConnectionFactory?.dispose()
            peerConnectionFactory = null
            try {
                eglBase.release()
            } catch (_: Exception) {
            }
            cameraExecutor.shutdown()
        }

        runOnMain {
            try {
                cameraProvider?.unbindAll()
            } catch (_: Exception) {
            }
            activeCamera = null
            cleanupWebRtc()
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

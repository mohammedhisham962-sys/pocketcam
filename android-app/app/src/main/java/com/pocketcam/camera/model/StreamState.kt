package com.pocketcam.camera.model

enum class ConnectionStatus {
    OFFLINE,
    CONNECTING,
    LIVE,
    ERROR
}

enum class CameraLens {
    BACK,
    FRONT
}

enum class StreamSource {
    CAMERA,
    SCREEN
}

data class StreamState(
    val status: ConnectionStatus = ConnectionStatus.OFFLINE,
    val source: StreamSource = StreamSource.CAMERA,
    val serverUrl: String = "",
    val roomId: String = "",
    val viewerUrl: String = "",
    val pinEnabled: Boolean = true,
    val lens: CameraLens = CameraLens.BACK,
    val torchEnabled: Boolean = false,
    val hasFlash: Boolean = false,
    val zoomRatio: Float = 1.0f,
    val minZoom: Float = 1.0f,
    val maxZoom: Float = 4.0f,
    val micEnabled: Boolean = true,
    val remoteControlEnabled: Boolean = false,
    val viewerCount: Int = 0,
    val batteryLevel: Int = -1,
    val isCharging: Boolean = false,
    val errorMessage: String? = null
)

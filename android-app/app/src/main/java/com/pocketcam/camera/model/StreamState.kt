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

enum class OrientationMode(val id: String, val displayName: String) {
    AUTO("auto", "Auto"),
    PORTRAIT("portrait", "Portrait"),
    LANDSCAPE("landscape", "Landscape");

    companion object {
        fun fromId(id: String?): OrientationMode =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: AUTO
    }
}

enum class VideoQualityPreset(
    val id: String,
    val displayName: String,
    val shortLabel: String,
    val targetWidth: Int,
    val targetHeight: Int,
    val targetFps: Int,
    val minBitrateBps: Int,
    val startBitrateBps: Int,
    val maxBitrateBps: Int,
    val maintainFramerate: Boolean
) {
    FHD_1080(
        id = "fhd_1080",
        displayName = "Full HD 1080p (Recommended)",
        shortLabel = "Full HD 1080p",
        targetWidth = 1920,
        targetHeight = 1080,
        targetFps = 30,
        minBitrateBps = 350_000,
        startBitrateBps = 2_400_000,
        maxBitrateBps = 5_000_000,
        maintainFramerate = false
    ),
    HD_720(
        id = "hd_720",
        displayName = "HD 720p (Call Quality)",
        shortLabel = "HD 720p",
        targetWidth = 1280,
        targetHeight = 720,
        targetFps = 30,
        minBitrateBps = 250_000,
        startBitrateBps = 1_500_000,
        maxBitrateBps = 2_800_000,
        maintainFramerate = false
    ),
    SMOOTH_60(
        id = "smooth_60",
        displayName = "Smooth 60fps (720p)",
        shortLabel = "Smooth 60fps",
        targetWidth = 1280,
        targetHeight = 720,
        targetFps = 60,
        minBitrateBps = 350_000,
        startBitrateBps = 2_200_000,
        maxBitrateBps = 4_200_000,
        maintainFramerate = true
    ),
    SAVER_480(
        id = "saver_480",
        displayName = "Data Saver 480p",
        shortLabel = "Saver 480p",
        targetWidth = 848,
        targetHeight = 480,
        targetFps = 24,
        minBitrateBps = 120_000,
        startBitrateBps = 500_000,
        maxBitrateBps = 950_000,
        maintainFramerate = false
    );

    companion object {
        fun fromId(id: String?): VideoQualityPreset =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: FHD_1080
    }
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
    val videoQuality: VideoQualityPreset = VideoQualityPreset.FHD_1080,
    val orientationMode: OrientationMode = OrientationMode.AUTO,
    val exposureIndex: Int = 0,
    val minExposure: Int = 0,
    val maxExposure: Int = 0,
    val talkbackActive: Boolean = false,
    val remoteControlEnabled: Boolean = false,
    val viewerCount: Int = 0,
    val batteryLevel: Int = -1,
    val isCharging: Boolean = false,
    val errorMessage: String? = null
)

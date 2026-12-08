package com.pocketcam.camera

import com.pocketcam.camera.model.OrientationMode
import com.pocketcam.camera.model.VideoQualityPreset
import com.pocketcam.camera.webrtc.SdpMediaOptimizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SdpMediaOptimizerTest {

    @Test
    fun optimizeOfferSdp_prioritizesCodecsAndSetsBitratesAndOpus() {
        val sampleSdp = listOf(
            "v=0",
            "o=- 12345 2 IN IP4 127.0.0.1",
            "s=-",
            "t=0 0",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111",
            "c=IN IP4 0.0.0.0",
            "a=rtpmap:111 opus/48000/2",
            "a=fmtp:111 minptime=10;useinbandfec=1",
            "m=video 9 UDP/TLS/RTP/SAVPF 96 97 98 99 100 101 102 103",
            "c=IN IP4 0.0.0.0",
            "b=AS:1200",
            "a=rtpmap:96 VP8/90000",
            "a=rtpmap:97 rtx/90000",
            "a=fmtp:97 apt=96",
            "a=rtpmap:98 VP9/90000",
            "a=fmtp:98 profile-id=0",
            "a=rtpmap:99 rtx/90000",
            "a=fmtp:99 apt=98",
            "a=rtpmap:100 H264/90000",
            "a=fmtp:100 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f",
            "a=rtpmap:101 rtx/90000",
            "a=fmtp:101 apt=100",
            "a=rtpmap:102 H264/90000",
            "a=fmtp:102 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=640c1f",
            "a=rtpmap:103 rtx/90000",
            "a=fmtp:103 apt=102"
        ).joinToString("\r\n") + "\r\n"

        val optimized = SdpMediaOptimizer.optimizeOfferSdp(sampleSdp, VideoQualityPreset.FHD_1080)
        val lines = optimized.split("\r\n")

        assertTrue(lines.contains("m=video 9 UDP/TLS/RTP/SAVPF 102 103 100 101 98 99 96 97"))
        assertTrue(lines.contains("b=AS:5000"))
        assertTrue(!lines.contains("b=AS:1200"))

        val h264HighFmtp = lines.first { it.startsWith("a=fmtp:102 ") }
        assertTrue(h264HighFmtp.contains("profile-level-id=640c1f"))
        assertTrue(h264HighFmtp.contains("x-google-min-bitrate=350"))
        assertTrue(h264HighFmtp.contains("x-google-start-bitrate=2400"))
        assertTrue(h264HighFmtp.contains("x-google-max-bitrate=5000"))

        val vp8Fmtp = lines.first { it.startsWith("a=fmtp:96 ") }
        assertTrue(vp8Fmtp.contains("x-google-start-bitrate=2400"))
        assertTrue(vp8Fmtp.contains("x-google-max-bitrate=5000"))

        val opusFmtp = lines.first { it.startsWith("a=fmtp:111 ") }
        assertTrue(opusFmtp.contains("maxaveragebitrate=64000"))
        assertTrue(opusFmtp.contains("useinbandfec=1"))
        assertTrue(opusFmtp.contains("usedtx=0"))
    }

    @Test
    fun videoQualityPreset_fromId_resolvesAndFallsBackSafely() {
        assertEquals(VideoQualityPreset.FHD_1080, VideoQualityPreset.fromId(null))
        assertEquals(VideoQualityPreset.FHD_1080, VideoQualityPreset.fromId("unknown"))
        assertEquals(VideoQualityPreset.HD_720, VideoQualityPreset.fromId("hd_720"))
        assertEquals(VideoQualityPreset.SMOOTH_60, VideoQualityPreset.fromId("SMOOTH_60"))
        assertEquals(VideoQualityPreset.SAVER_480, VideoQualityPreset.fromId("saver_480"))
    }

    @Test
    fun orientationMode_fromId_resolvesAndFallsBackSafely() {
        assertEquals(OrientationMode.AUTO, OrientationMode.fromId(null))
        assertEquals(OrientationMode.AUTO, OrientationMode.fromId("invalid"))
        assertEquals(OrientationMode.PORTRAIT, OrientationMode.fromId("portrait"))
        assertEquals(OrientationMode.LANDSCAPE, OrientationMode.fromId("LANDSCAPE"))
    }
}

package com.pocketcam.camera.webrtc

import com.pocketcam.camera.model.VideoQualityPreset

/**
 * Tunes WebRTC SDP offers for HD video call quality:
 * - Prioritizes hardware-friendly video codecs (H.264 High/Baseline, VP9, AV1, VP8)
 *   while preserving RTX retransmission associations.
 * - Sets initial/min/max video bitrate hints and section bandwidth (`b=AS:`) so BWE ramps immediately.
 * - Tunes Opus audio bitrate and forward error correction for clear voice audio.
 */
object SdpMediaOptimizer {

    private val PRIMARY_VIDEO_CODECS = setOf("H264", "VP9", "AV1", "VP8")
    private val AUXILIARY_VIDEO_CODECS = setOf("RTX", "RED", "ULPFEC", "FLEXFEC", "FLEXFEC-03")

    fun optimizeOfferSdp(sdp: String, preset: VideoQualityPreset): String {
        if (sdp.isBlank()) return sdp
        val lineEnding = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val endsWithNewline = sdp.endsWith("\n")
        val lines = sdp.replace("\r\n", "\n").split("\n").toMutableList()
        if (lines.isNotEmpty() && lines.last().isEmpty()) {
            lines.removeAt(lines.lastIndex)
        }

        val minKbps = (preset.minBitrateBps / 1000).coerceAtLeast(100)
        val startKbps = (preset.startBitrateBps / 1000).coerceAtLeast(minKbps)
        val maxKbps = (preset.maxBitrateBps / 1000).coerceAtLeast(startKbps)

        var output = tuneMediaSection(lines, "video") { section ->
            optimizeVideoSection(section, minKbps, startKbps, maxKbps)
        }
        output = tuneMediaSection(output, "audio") { section ->
            optimizeAudioSection(section)
        }

        val joined = output.joinToString(lineEnding)
        return if (endsWithNewline) joined + lineEnding else joined
    }

    private fun tuneMediaSection(
        lines: List<String>,
        mediaKind: String,
        transform: (List<String>) -> List<String>
    ): List<String> {
        val mPrefix = "m=$mediaKind "
        val start = lines.indexOfFirst { it.startsWith(mPrefix) }
        if (start < 0) return lines

        var end = lines.size
        for (i in (start + 1) until lines.size) {
            if (lines[i].startsWith("m=")) {
                end = i
                break
            }
        }

        val before = lines.subList(0, start)
        val section = lines.subList(start, end)
        val after = lines.subList(end, lines.size)
        return ArrayList<String>(lines.size + 8).apply {
            addAll(before)
            addAll(transform(section))
            addAll(after)
        }
    }

    private fun optimizeVideoSection(
        section: List<String>,
        minKbps: Int,
        startKbps: Int,
        maxKbps: Int
    ): List<String> {
        val mParts = section.first().trim().split(Regex("\\s+"))
        if (mParts.size <= 4) return section
        val headerPrefix = mParts.take(3).joinToString(" ")
        val originalPts = mParts.drop(3)

        val ptToCodec = mutableMapOf<String, String>()
        val ptToFmtp = mutableMapOf<String, MutableMap<String, String>>()
        val ptToRtxApt = mutableMapOf<String, String>()

        val rtpmapRegex = Regex("^a=rtpmap:(\\d+)\\s+([^/\\s]+)(?:/.*)?$", RegexOption.IGNORE_CASE)
        val fmtpRegex = Regex("^a=fmtp:(\\d+)\\s+(.+)$", RegexOption.IGNORE_CASE)

        for (line in section) {
            rtpmapRegex.matchEntire(line.trim())?.let { m ->
                ptToCodec[m.groupValues[1]] = m.groupValues[2].uppercase()
            }
            fmtpRegex.matchEntire(line.trim())?.let { m ->
                val pt = m.groupValues[1]
                val parsed = parseFmtpParams(m.groupValues[2])
                ptToFmtp[pt] = parsed
                val apt = parsed["apt"]
                if (!apt.isNullOrBlank()) {
                    ptToRtxApt[pt] = apt
                }
            }
        }

        // Map primary payload type -> paired RTX payload type(s)
        val aptToRtx = mutableMapOf<String, MutableList<String>>()
        for ((rtxPt, apt) in ptToRtxApt) {
            aptToRtx.getOrPut(apt) { mutableListOf() }.add(rtxPt)
        }

        val primaryPts = mutableListOf<String>()
        for (pt in originalPts) {
            val codec = ptToCodec[pt]
            if (codec != null && codec !in AUXILIARY_VIDEO_CODECS) {
                primaryPts.add(pt)
            }
        }

        val sortedPrimary = primaryPts
            .withIndex()
            .sortedWith(compareBy({ codecRank(ptToCodec[it.value], ptToFmtp[it.value]) }, { it.index }))
            .map { it.value }

        val emitted = mutableSetOf<String>()
        val reorderedPts = mutableListOf<String>()
        for (pt in sortedPrimary) {
            if (emitted.add(pt)) {
                reorderedPts.add(pt)
            }
            aptToRtx[pt]?.forEach { rtxPt ->
                if (emitted.add(rtxPt)) {
                    reorderedPts.add(rtxPt)
                }
            }
        }
        for (pt in originalPts) {
            if (emitted.add(pt)) {
                reorderedPts.add(pt)
            }
        }

        val targetPrimaryPts = originalPts.filterTo(mutableSetOf()) { pt ->
            val codec = ptToCodec[pt]
            codec != null && codec in PRIMARY_VIDEO_CODECS
        }

        val updatedFmtpByPt = mutableMapOf<String, String>()
        for (pt in targetPrimaryPts) {
            val params = LinkedHashMap<String, String>(ptToFmtp[pt] ?: emptyMap())
            params["x-google-min-bitrate"] = minKbps.toString()
            params["x-google-start-bitrate"] = startKbps.toString()
            params["x-google-max-bitrate"] = maxKbps.toString()
            updatedFmtpByPt[pt] = "a=fmtp:$pt ${formatFmtpParams(params)}"
        }

        val rewrittenFmtp = mutableSetOf<String>()
        val result = mutableListOf<String>()
        var bandwidthInserted = false

        for ((idx, rawLine) in section.withIndex()) {
            if (idx == 0) {
                result.add("$headerPrefix ${reorderedPts.joinToString(" ")}")
                continue
            }
            if (rawLine.startsWith("b=AS:") || rawLine.startsWith("b=TIAS:")) {
                continue
            }
            val fmtpMatch = fmtpRegex.matchEntire(rawLine.trim())
            if (fmtpMatch != null && fmtpMatch.groupValues[1] in updatedFmtpByPt) {
                val pt = fmtpMatch.groupValues[1]
                result.add(updatedFmtpByPt.getValue(pt))
                rewrittenFmtp.add(pt)
                continue
            }

            result.add(rawLine)

            if (!bandwidthInserted && rawLine.startsWith("c=")) {
                result.add("b=AS:$maxKbps")
                bandwidthInserted = true
            }

            val rtpmapMatch = rtpmapRegex.matchEntire(rawLine.trim())
            if (rtpmapMatch != null) {
                val pt = rtpmapMatch.groupValues[1]
                if (pt in updatedFmtpByPt && pt !in rewrittenFmtp) {
                    // Only inject here if there is no existing fmtp line for this pt later in the section
                    val hasExistingFmtp = section.any { it.trim().startsWith("a=fmtp:$pt ") }
                    if (!hasExistingFmtp) {
                        result.add(updatedFmtpByPt.getValue(pt))
                        rewrittenFmtp.add(pt)
                    }
                }
            }
        }

        if (!bandwidthInserted && result.isNotEmpty()) {
            result.add(1, "b=AS:$maxKbps")
        }

        return result
    }

    private fun optimizeAudioSection(section: List<String>): List<String> {
        val rtpmapRegex = Regex("^a=rtpmap:(\\d+)\\s+opus/\\d+.*$", RegexOption.IGNORE_CASE)
        val fmtpRegex = Regex("^a=fmtp:(\\d+)\\s+(.+)$", RegexOption.IGNORE_CASE)

        val opusPts = mutableSetOf<String>()
        for (line in section) {
            rtpmapRegex.matchEntire(line.trim())?.let { opusPts.add(it.groupValues[1]) }
        }
        if (opusPts.isEmpty()) return section

        val rewritten = mutableSetOf<String>()
        val result = mutableListOf<String>()
        for (line in section) {
            val fmtpMatch = fmtpRegex.matchEntire(line.trim())
            if (fmtpMatch != null && fmtpMatch.groupValues[1] in opusPts) {
                val pt = fmtpMatch.groupValues[1]
                val params = parseFmtpParams(fmtpMatch.groupValues[2])
                params["maxaveragebitrate"] = "64000"
                params["useinbandfec"] = "1"
                params["usedtx"] = "0"
                result.add("a=fmtp:$pt ${formatFmtpParams(params)}")
                rewritten.add(pt)
                continue
            }

            result.add(line)

            val rtpmapMatch = rtpmapRegex.matchEntire(line.trim())
            if (rtpmapMatch != null) {
                val pt = rtpmapMatch.groupValues[1]
                if (pt !in rewritten) {
                    val hasExistingFmtp = section.any { it.trim().startsWith("a=fmtp:$pt ") }
                    if (!hasExistingFmtp) {
                        result.add("a=fmtp:$pt minptime=10;useinbandfec=1;usedtx=0;maxaveragebitrate=64000")
                        rewritten.add(pt)
                    }
                }
            }
        }
        return result
    }

    private fun codecRank(codec: String?, fmtp: Map<String, String>?): Int {
        return when (codec) {
            "H264" -> {
                val profileId = fmtp?.get("profile-level-id")?.lowercase().orEmpty()
                if (profileId.startsWith("64") || profileId.startsWith("4d")) 0 else 1
            }
            "VP9" -> 2
            "AV1" -> 3
            "VP8" -> 4
            else -> 5
        }
    }

    private fun parseFmtpParams(raw: String): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        for (part in raw.split(';')) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx > 0) {
                map[trimmed.substring(0, eqIdx).trim()] = trimmed.substring(eqIdx + 1).trim()
            } else {
                map[trimmed] = ""
            }
        }
        return map
    }

    private fun formatFmtpParams(params: Map<String, String>): String =
        params.entries.joinToString(";") { (k, v) ->
            if (v.isEmpty()) k else "$k=$v"
        }
}

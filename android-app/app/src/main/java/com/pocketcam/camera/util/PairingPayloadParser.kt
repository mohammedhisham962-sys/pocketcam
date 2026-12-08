package com.pocketcam.camera.util

import java.net.URI
import java.net.URLDecoder

data class ParsedPairingInput(
    val serverUrl: String?,
    val code: String
)

object PairingPayloadParser {
    private val SIX_DIGITS = Regex("^\\d{6}$")
    private val PATH_CODE = Regex(".*/pair/(\\d{6})(?:[/?#].*)?$")

    fun parse(rawInput: String?): ParsedPairingInput? {
        val text = rawInput?.trim().orEmpty()
        if (text.isEmpty()) return null

        if (SIX_DIGITS.matches(text)) {
            return ParsedPairingInput(serverUrl = null, code = text)
        }

        return try {
            val uri = URI(text)
            val scheme = uri.scheme?.lowercase().orEmpty()
            val queryParams = parseQueryParams(uri.rawQuery)

            val queryCode = queryParams["code"]?.trim().orEmpty()
            val pathMatch = PATH_CODE.matchEntire(uri.rawPath ?: "")
            val code = when {
                SIX_DIGITS.matches(queryCode) -> queryCode
                pathMatch != null -> pathMatch.groupValues[1]
                else -> return null
            }

            val serverUrl = when {
                scheme == "pocketcam" -> {
                    val paramServer = queryParams["server"]?.trim()?.trimEnd('/')
                    if (!paramServer.isNullOrBlank()) paramServer else null
                }
                (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank() -> {
                    val portPart = if (uri.port > 0) ":${uri.port}" else ""
                    "$scheme://${uri.host}$portPart"
                }
                else -> null
            }

            ParsedPairingInput(serverUrl = serverUrl, code = code)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = decodeUtf8(pair.substring(0, eq))
            val value = decodeUtf8(pair.substring(eq + 1))
            result[key] = value
        }
        return result
    }

    private fun decodeUtf8(raw: String): String =
        try {
            URLDecoder.decode(raw, "UTF-8")
        } catch (_: Exception) {
            raw
        }
}

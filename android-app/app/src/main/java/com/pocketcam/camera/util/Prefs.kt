package com.pocketcam.camera.util

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

object Prefs {
    private const val PREFS_NAME = "pocketcam_prefs"
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_ROOM_ID = "room_id"
    private const val KEY_PIN = "pin"
    private const val KEY_PIN_ENABLED = "pin_enabled"
    private const val KEY_INCLUDE_PIN_QR = "include_pin_qr"
    private const val KEY_CAMERA_SECRET = "camera_secret"

    private val random = SecureRandom()

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getServerUrl(context: Context): String =
        prefs(context).getString(KEY_SERVER_URL, "") ?: ""

    fun setServerUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_SERVER_URL, url.trim()).apply()
    }

    fun getOrCreateRoomId(context: Context): String {
        val existing = prefs(context).getString(KEY_ROOM_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = generateRoomId()
        prefs(context).edit().putString(KEY_ROOM_ID, generated).apply()
        return generated
    }

    fun setRoomId(context: Context, roomId: String) {
        prefs(context).edit().putString(KEY_ROOM_ID, roomId.trim()).apply()
    }

    fun generateRoomId(): String {
        val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
        val sb = StringBuilder("cam-")
        repeat(6) {
            sb.append(alphabet[random.nextInt(alphabet.length)])
        }
        return sb.toString()
    }

    fun getOrCreatePin(context: Context): String {
        val existing = prefs(context).getString(KEY_PIN, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = (1000 + random.nextInt(9000)).toString()
        prefs(context).edit().putString(KEY_PIN, generated).apply()
        return generated
    }

    fun setPin(context: Context, pin: String) {
        prefs(context).edit().putString(KEY_PIN, pin.trim()).apply()
    }

    fun isPinEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PIN_ENABLED, true)

    fun setPinEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PIN_ENABLED, enabled).apply()
    }

    fun isIncludePinInQr(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INCLUDE_PIN_QR, false)

    fun setIncludePinInQr(context: Context, include: Boolean) {
        prefs(context).edit().putBoolean(KEY_INCLUDE_PIN_QR, include).apply()
    }

    fun getOrCreateCameraSecret(context: Context): String {
        val existing = prefs(context).getString(KEY_CAMERA_SECRET, null)
        if (!existing.isNullOrBlank()) return existing
        val secret = UUID.randomUUID().toString().replace("-", "")
        prefs(context).edit().putString(KEY_CAMERA_SECRET, secret).apply()
        return secret
    }

    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun normalizeHttpBaseUrl(rawInput: String): String {
        var cleaned = rawInput.trim().trimEnd('/')
        if (cleaned.endsWith("/ws")) {
            cleaned = cleaned.removeSuffix("/ws")
        }
        return when {
            cleaned.startsWith("https://", ignoreCase = true) -> "https://" + cleaned.substring(8)
            cleaned.startsWith("http://", ignoreCase = true) -> "http://" + cleaned.substring(7)
            cleaned.startsWith("wss://", ignoreCase = true) -> "https://" + cleaned.substring(6)
            cleaned.startsWith("ws://", ignoreCase = true) -> "http://" + cleaned.substring(5)
            else -> "https://$cleaned"
        }
    }

    fun toWebSocketUrl(rawInput: String): String {
        val httpBase = normalizeHttpBaseUrl(rawInput)
        val wsBase = when {
            httpBase.startsWith("https://") -> "wss://" + httpBase.substring(8)
            httpBase.startsWith("http://") -> "ws://" + httpBase.substring(7)
            else -> httpBase
        }
        return "$wsBase/ws"
    }
}

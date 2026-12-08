package com.pocketcam.camera.util

import android.content.Context
import android.os.Build
import com.pocketcam.camera.model.OrientationMode
import com.pocketcam.camera.model.VideoQualityPreset
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

object Prefs {
    const val DEFAULT_SERVER_URL = "https://pocketcam.onrender.com"

    private const val PREFS_NAME = "pocketcam_prefs"
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_ROOM_ID = "room_id"
    private const val KEY_PIN = "pin"
    private const val KEY_PIN_ENABLED = "pin_enabled"
    private const val KEY_INCLUDE_PIN_QR = "include_pin_qr"
    private const val KEY_CAMERA_SECRET = "camera_secret"
    private const val KEY_AUTH_TOKEN = "auth_token"
    private const val KEY_AUTH_USERNAME = "auth_username"
    private const val KEY_AUTH_SCOPE = "auth_scope"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_ACCOUNT = "device_account"
    private const val KEY_DEVICE_LABEL = "device_label"
    private const val KEY_AUTO_START = "auto_start"
    private const val KEY_VIDEO_QUALITY = "video_quality"
    private const val KEY_ORIENTATION_MODE = "orientation_mode"
    private const val KEY_TURN_URL = "custom_turn_url"
    private const val KEY_TURN_USER = "custom_turn_user"
    private const val KEY_TURN_PASS = "custom_turn_pass"

    private val random = SecureRandom()

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getServerUrl(context: Context): String {
        val saved = prefs(context).getString(KEY_SERVER_URL, null)
        return if (saved.isNullOrBlank()) DEFAULT_SERVER_URL else saved
    }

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

    fun getOrCreateDeviceId(context: Context): String {
        val existing = prefs(context).getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val id = "dev_" + UUID.randomUUID().toString().replace("-", "").take(12)
        prefs(context).edit().putString(KEY_DEVICE_ID, id).apply()
        return id
    }

    private fun rotateIdentityForNewAccount(context: Context, cleanUsername: String) {
        val sp = prefs(context)
        val prevOwner = sp.getString(KEY_DEVICE_ACCOUNT, "")?.trim().orEmpty()
        if (prevOwner.isNotBlank() && !prevOwner.equals(cleanUsername, ignoreCase = true)) {
            val newDeviceId = "dev_" + UUID.randomUUID().toString().replace("-", "").take(12)
            val newRoomId = generateRoomId()
            sp.edit()
                .putString(KEY_DEVICE_ID, newDeviceId)
                .putString(KEY_ROOM_ID, newRoomId)
                .putString(KEY_DEVICE_ACCOUNT, cleanUsername)
                .apply()
        } else if (prevOwner.isBlank()) {
            sp.edit().putString(KEY_DEVICE_ACCOUNT, cleanUsername).apply()
        }
    }

    fun getDeviceLabel(context: Context): String {
        val saved = prefs(context).getString(KEY_DEVICE_LABEL, null)
        if (!saved.isNullOrBlank()) return saved
        return "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android Camera" }
    }

    fun setDeviceLabel(context: Context, label: String) {
        prefs(context).edit().putString(KEY_DEVICE_LABEL, label.trim()).apply()
    }

    fun getAuthToken(context: Context): String =
        prefs(context).getString(KEY_AUTH_TOKEN, "") ?: ""

    fun getAuthUsername(context: Context): String =
        prefs(context).getString(KEY_AUTH_USERNAME, "") ?: ""

    fun getAuthScope(context: Context): String =
        prefs(context).getString(KEY_AUTH_SCOPE, "account") ?: "account"

    fun saveAuthSession(context: Context, token: String, username: String) {
        val cleanUser = username.trim()
        rotateIdentityForNewAccount(context, cleanUser)
        prefs(context).edit()
            .putString(KEY_AUTH_TOKEN, token.trim())
            .putString(KEY_AUTH_USERNAME, cleanUser)
            .putString(KEY_AUTH_SCOPE, "account")
            .apply()
    }

    fun savePairedDeviceSession(
        context: Context,
        token: String,
        ownerUsername: String,
        deviceId: String,
        roomId: String,
        deviceName: String
    ) {
        prefs(context).edit()
            .putString(KEY_AUTH_TOKEN, token.trim())
            .putString(KEY_AUTH_USERNAME, ownerUsername.trim())
            .putString(KEY_AUTH_SCOPE, "device")
            .putString(KEY_DEVICE_ID, deviceId.trim())
            .putString(KEY_ROOM_ID, roomId.trim())
            .putString(KEY_DEVICE_LABEL, deviceName.trim())
            .putString(KEY_DEVICE_ACCOUNT, ownerUsername.trim())
            .putBoolean(KEY_PIN_ENABLED, false)
            .putBoolean(KEY_AUTO_START, true)
            .apply()
    }

    fun clearAuthSession(context: Context) {
        prefs(context).edit()
            .remove(KEY_AUTH_TOKEN)
            .remove(KEY_AUTH_USERNAME)
            .remove(KEY_AUTH_SCOPE)
            .apply()
    }

    fun isAutoStartEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_START, false)

    fun setAutoStartEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_START, enabled).apply()
    }

    fun getVideoQuality(context: Context): VideoQualityPreset =
        VideoQualityPreset.fromId(prefs(context).getString(KEY_VIDEO_QUALITY, null))

    fun setVideoQuality(context: Context, preset: VideoQualityPreset) {
        prefs(context).edit().putString(KEY_VIDEO_QUALITY, preset.id).apply()
    }

    fun getOrientationMode(context: Context): OrientationMode =
        OrientationMode.fromId(prefs(context).getString(KEY_ORIENTATION_MODE, null))

    fun setOrientationMode(context: Context, mode: OrientationMode) {
        prefs(context).edit().putString(KEY_ORIENTATION_MODE, mode.id).apply()
    }

    fun getCustomTurnUrl(context: Context): String =
        prefs(context).getString(KEY_TURN_URL, "") ?: ""

    fun getCustomTurnUsername(context: Context): String =
        prefs(context).getString(KEY_TURN_USER, "") ?: ""

    fun getCustomTurnPassword(context: Context): String =
        prefs(context).getString(KEY_TURN_PASS, "") ?: ""

    fun setCustomTurnConfig(context: Context, url: String, username: String, password: String) {
        prefs(context).edit()
            .putString(KEY_TURN_URL, url.trim())
            .putString(KEY_TURN_USER, username.trim())
            .putString(KEY_TURN_PASS, password.trim())
            .apply()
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

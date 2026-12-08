package com.pocketcam.camera.signaling

import android.os.Handler
import android.os.Looper
import com.pocketcam.camera.util.Prefs
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object AuthClient {
    data class ClaimResult(
        val token: String,
        val deviceId: String,
        val roomId: String,
        val deviceName: String,
        val ownerUsername: String
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(35, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun executeJsonWithRetry(
        request: Request,
        onSuccess: (JSONObject) -> Unit,
        onFailure: (String) -> Unit
    ) {
        executor.execute {
            var lastError = "Unable to reach server"
            for (attempt in 0..1) {
                try {
                    client.newCall(request).execute().use { response ->
                        val raw = response.body?.string().orEmpty()
                        val parsed = try {
                            JSONObject(raw)
                        } catch (_: Exception) {
                            null
                        }

                        if (!response.isSuccessful) {
                            val isColdWake = response.code in listOf(502, 503, 504)
                            if (isColdWake && attempt == 0) {
                                Thread.sleep(2500)
                                return@use
                            }
                            val errMsg = parsed?.optString("error")?.takeIf { it.isNotBlank() }
                                ?: if (isColdWake) {
                                    "Server is still waking up (${response.code}). Please try again in a few seconds."
                                } else {
                                    "Request failed (${response.code})"
                                }
                            mainHandler.post { onFailure(errMsg) }
                            return@execute
                        }

                        mainHandler.post { onSuccess(parsed ?: JSONObject()) }
                        return@execute
                    }
                } catch (e: Exception) {
                    lastError = "Connection error: ${e.message ?: "Unable to reach server"}"
                    if (attempt == 0) {
                        try {
                            Thread.sleep(2000)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            }
            mainHandler.post { onFailure(lastError) }
        }
    }

    fun authenticate(
        rawServerUrl: String,
        username: String,
        password: String,
        register: Boolean,
        onResult: (token: String?, username: String?, error: String?) -> Unit
    ) {
        val baseUrl = Prefs.normalizeHttpBaseUrl(rawServerUrl)
        val path = if (register) "/api/auth/register" else "/api/auth/login"
        val bodyJson = JSONObject()
            .put("username", username.trim())
            .put("password", password)
            .toString()

        val request = Request.Builder()
            .url("$baseUrl$path")
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()

        executeJsonWithRetry(
            request = request,
            onSuccess = { parsed ->
                val token = parsed.optString("token")
                val userObj = parsed.optJSONObject("user")
                val cleanUsername = userObj?.optString("username", username.trim()).orEmpty()
                if (token.isBlank()) {
                    onResult(null, null, "Server did not return a session token.")
                } else {
                    onResult(token, cleanUsername, null)
                }
            },
            onFailure = { err -> onResult(null, null, err) }
        )
    }

    fun previewPairingCode(
        rawServerUrl: String,
        code: String,
        onResult: (ownerUsername: String?, error: String?) -> Unit
    ) {
        val baseUrl = Prefs.normalizeHttpBaseUrl(rawServerUrl)
        val encodedCode = URLEncoder.encode(code.trim(), "UTF-8")
        val request = Request.Builder()
            .url("$baseUrl/api/pairing/preview?code=$encodedCode")
            .get()
            .build()

        executeJsonWithRetry(
            request = request,
            onSuccess = { parsed ->
                val owner = parsed.optString("ownerUsername")
                if (owner.isBlank()) {
                    onResult(null, "Invalid pairing response.")
                } else {
                    onResult(owner, null)
                }
            },
            onFailure = { err -> onResult(null, err) }
        )
    }

    fun claimPairingCode(
        rawServerUrl: String,
        code: String,
        deviceName: String,
        onResult: (ClaimResult?, error: String?) -> Unit
    ) {
        val baseUrl = Prefs.normalizeHttpBaseUrl(rawServerUrl)
        val bodyJson = JSONObject()
            .put("code", code.trim())
            .put("deviceName", deviceName.trim())
            .toString()

        val request = Request.Builder()
            .url("$baseUrl/api/pairing/claim")
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()

        executeJsonWithRetry(
            request = request,
            onSuccess = { parsed ->
                val token = parsed.optString("token")
                val deviceId = parsed.optString("deviceId")
                val roomId = parsed.optString("roomId")
                val cleanName = parsed.optString("deviceName", deviceName.trim())
                val ownerUsername = parsed.optString("ownerUsername")
                if (token.isBlank() || deviceId.isBlank() || roomId.isBlank()) {
                    onResult(null, "Server did not return pairing credentials.")
                } else {
                    onResult(
                        ClaimResult(
                            token = token,
                            deviceId = deviceId,
                            roomId = roomId,
                            deviceName = cleanName,
                            ownerUsername = ownerUsername
                        ),
                        null
                    )
                }
            },
            onFailure = { err -> onResult(null, err) }
        )
    }

    fun registerDevice(
        rawServerUrl: String,
        authToken: String,
        deviceId: String,
        roomId: String,
        deviceName: String,
        onResult: (assignedRoomId: String?, error: String?) -> Unit
    ) {
        val baseUrl = Prefs.normalizeHttpBaseUrl(rawServerUrl)
        val bodyJson = JSONObject()
            .put("deviceId", deviceId.trim())
            .put("roomId", roomId.trim())
            .put("deviceName", deviceName.trim())
            .toString()

        val request = Request.Builder()
            .url("$baseUrl/api/devices/register")
            .header("Authorization", "Bearer $authToken")
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()

        executeJsonWithRetry(
            request = request,
            onSuccess = { parsed ->
                val dev = parsed.optJSONObject("device")
                val resolvedRoom = dev?.optString("roomId").orEmpty()
                onResult(resolvedRoom.ifBlank { roomId }, null)
            },
            onFailure = { err -> onResult(null, err) }
        )
    }
}

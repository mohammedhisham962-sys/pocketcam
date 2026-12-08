package com.pocketcam.camera.signaling

import android.os.Handler
import android.os.Looper
import com.pocketcam.camera.util.Prefs
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object AuthClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(35, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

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

        executor.execute {
            var lastError = "Unable to reach server"
            for (attempt in 0..1) {
                try {
                    val request = Request.Builder()
                        .url("$baseUrl$path")
                        .post(bodyJson.toRequestBody(jsonMediaType))
                        .build()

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
                            mainHandler.post { onResult(null, null, errMsg) }
                            return@execute
                        }

                        val token = parsed?.optString("token").orEmpty()
                        val userObj = parsed?.optJSONObject("user")
                        val cleanUsername = userObj?.optString("username", username.trim()).orEmpty()
                        if (token.isBlank()) {
                            mainHandler.post { onResult(null, null, "Server did not return a session token.") }
                        } else {
                            mainHandler.post { onResult(token, cleanUsername, null) }
                        }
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
            mainHandler.post { onResult(null, null, lastError) }
        }
    }
}

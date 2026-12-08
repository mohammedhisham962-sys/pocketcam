package com.pocketcam.camera.signaling

import android.os.Handler
import android.os.Looper
import com.pocketcam.camera.model.ChatMessage
import com.pocketcam.camera.util.Prefs
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.min

class ChatClient(private val listener: Listener) {

    interface Listener {
        fun onChatHistory(
            deviceId: String,
            roomId: String,
            deviceName: String,
            ownerUsername: String,
            messages: List<ChatMessage>
        )
        fun onChatMessage(message: ChatMessage)
        fun onChatAuthRevoked(message: String)
        fun onChatConnectionChanged(connected: Boolean)
    }

    private val wsClient = OkHttpClient.Builder()
        .pingInterval(18, TimeUnit.SECONDS)
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()

    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val sendExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private var webSocket: WebSocket? = null
    private var pingFuture: ScheduledFuture<*>? = null
    private var reconnectFuture: ScheduledFuture<*>? = null

    @Volatile
    private var activeServerUrl = ""
    @Volatile
    private var activeToken = ""
    @Volatile
    private var activeDeviceId = ""
    @Volatile
    private var activeRoomId = ""
    @Volatile
    private var activeDeviceName = ""
    @Volatile
    private var stopped = true
    private var reconnectAttempt = 0

    fun connect(
        serverUrl: String,
        authToken: String,
        deviceId: String,
        roomId: String,
        deviceName: String
    ) {
        if (serverUrl.isBlank() || authToken.isBlank() || deviceId.isBlank()) {
            disconnect()
            return
        }
        val unchanged = !stopped &&
            activeServerUrl == serverUrl &&
            activeToken == authToken &&
            activeDeviceId == deviceId &&
            webSocket != null
        if (unchanged) return

        activeServerUrl = serverUrl
        activeToken = authToken
        activeDeviceId = deviceId
        activeRoomId = roomId
        activeDeviceName = deviceName
        stopped = false
        reconnectAttempt = 0

        if (!scheduler.isShutdown) {
            scheduler.execute { openSocket() }
        }
    }

    fun disconnect() {
        stopped = true
        pingFuture?.cancel(false)
        pingFuture = null
        reconnectFuture?.cancel(false)
        reconnectFuture = null
        val old = webSocket
        webSocket = null
        old?.close(1000, "Chat paused")
        mainHandler.post { listener.onChatConnectionChanged(false) }
    }

    private fun openSocket() {
        if (stopped) return
        webSocket?.cancel()
        val wsUrl = Prefs.toWebSocketUrl(activeServerUrl)
        val request = Request.Builder().url(wsUrl).build()

        webSocket = wsClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (this@ChatClient.webSocket !== webSocket || stopped) {
                    webSocket.close(1000, null)
                    return
                }
                reconnectAttempt = 0
                val sub = JSONObject()
                    .put("type", "subscribe_device_chat")
                    .put("authToken", activeToken)
                    .put("deviceId", activeDeviceId)
                    .put("roomId", activeRoomId)
                    .put("deviceName", activeDeviceName)
                webSocket.send(sub.toString())

                pingFuture?.cancel(false)
                pingFuture = scheduler.scheduleAtFixedRate({
                    if (!stopped && this@ChatClient.webSocket === webSocket) {
                        try {
                            webSocket.send(JSONObject().put("type", "ping").toString())
                        } catch (_: Exception) {
                        }
                    }
                }, 18, 18, TimeUnit.SECONDS)

                mainHandler.post { listener.onChatConnectionChanged(true) }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    return
                }
                when (msg.optString("type")) {
                    "chat_history" -> {
                        val list = ChatMessage.fromJsonArray(msg.optJSONArray("messages"))
                        val dId = msg.optString("deviceId", activeDeviceId)
                        val rId = msg.optString("roomId", activeRoomId)
                        val dName = msg.optString("deviceName", activeDeviceName)
                        val owner = msg.optString("ownerUsername", "")
                        mainHandler.post {
                            listener.onChatHistory(dId, rId, dName, owner, list)
                        }
                    }
                    "chat_message", "chat_sent" -> {
                        val parsed = ChatMessage.fromJson(msg.optJSONObject("message")) ?: return
                        mainHandler.post { listener.onChatMessage(parsed) }
                    }
                    "chat_auth_error" -> {
                        val code = msg.optString("code")
                        val errMsg = msg.optString("message", "Session expired or device unlinked.")
                        if (code == "AUTH_INVALID" || code == "DEVICE_OWNED_BY_OTHER") {
                            stopped = true
                            mainHandler.post { listener.onChatAuthRevoked(errMsg) }
                        }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleClosed(webSocket)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handleClosed(webSocket)
            }
        })
    }

    private fun handleClosed(closed: WebSocket) {
        if (webSocket !== closed) return
        webSocket = null
        pingFuture?.cancel(false)
        pingFuture = null
        mainHandler.post { listener.onChatConnectionChanged(false) }

        if (stopped) return
        val delayMs = min(12_000L, 1_500L * (1L shl min(reconnectAttempt, 3)))
        reconnectAttempt++
        reconnectFuture?.cancel(false)
        if (!scheduler.isShutdown) {
            reconnectFuture = scheduler.schedule({ openSocket() }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    fun sendMessage(
        serverUrl: String,
        authToken: String,
        deviceId: String,
        kind: String,
        text: String,
        imageDataUrl: String = "",
        onResult: (ChatMessage?, error: String?) -> Unit
    ) {
        val baseUrl = Prefs.normalizeHttpBaseUrl(serverUrl)
        val payload = JSONObject()
            .put("kind", kind)
            .put("text", text)
            .put("imageDataUrl", imageDataUrl)
            .put("senderRole", "device")
            .toString()

        val request = Request.Builder()
            .url("$baseUrl/api/chat/$deviceId")
            .header("Authorization", "Bearer $authToken")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        sendExecutor.execute {
            var lastError = "Failed to send message."
            for (attempt in 0..1) {
                try {
                    httpClient.newCall(request).execute().use { response ->
                        val raw = response.body?.string().orEmpty()
                        val parsed = try {
                            JSONObject(raw)
                        } catch (_: Exception) {
                            null
                        }
                        if (!response.isSuccessful) {
                            if (response.code in listOf(502, 503, 504) && attempt == 0) {
                                Thread.sleep(2000)
                                return@use
                            }
                            val msg = parsed?.optString("error")?.takeIf { it.isNotBlank() }
                                ?: "Failed (${response.code})"
                            mainHandler.post { onResult(null, msg) }
                            return@execute
                        }
                        val chatMsg = ChatMessage.fromJson(parsed?.optJSONObject("message"))
                        mainHandler.post { onResult(chatMsg, null) }
                        return@execute
                    }
                } catch (e: Exception) {
                    lastError = e.message ?: "Network error"
                    if (attempt == 0) {
                        try {
                            Thread.sleep(1500)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            }
            mainHandler.post { onResult(null, lastError) }
        }
    }

    fun release() {
        disconnect()
        scheduler.shutdownNow()
        sendExecutor.shutdownNow()
    }
}

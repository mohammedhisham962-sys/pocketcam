package com.pocketcam.camera.signaling

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.min

class SignalingClient(
    private val wsUrl: String,
    private val roomId: String,
    private val pinHash: String,
    private val deviceName: String,
    private val cameraSecret: String,
    private val authToken: String = "",
    private val deviceId: String = "",
    private val listener: Listener
) {
    interface Listener {
        fun onConnectedAndRegistered(iceServersJson: JSONArray, viewerCount: Int)
        fun onViewerJoined(viewerId: String, viewerCount: Int)
        fun onViewerLeft(viewerId: String, viewerCount: Int)
        fun onSignal(fromId: String, payload: JSONObject)
        fun onControl(fromId: String, payload: JSONObject)
        fun onFatalError(message: String)
        fun onDisconnected(willRetry: Boolean)
    }

    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var pingFuture: ScheduledFuture<*>? = null
    private var reconnectFuture: ScheduledFuture<*>? = null
    private var webSocket: WebSocket? = null

    @Volatile
    private var stopped = false
    @Volatile
    private var connected = false
    private var reconnectAttempt = 0

    fun connect() {
        stopped = false
        if (!scheduler.isShutdown) {
            scheduler.execute { openSocket() }
        }
    }

    fun reconnectNow() {
        if (stopped || connected || scheduler.isShutdown) return
        scheduler.execute {
            if (!stopped && !connected) {
                reconnectFuture?.cancel(false)
                reconnectAttempt = 0
                openSocket()
            }
        }
    }

    private fun openSocket() {
        if (stopped) return
        webSocket?.cancel()
        val request = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connected = true
                reconnectAttempt = 0
                val register = JSONObject()
                    .put("type", "register_camera")
                    .put("roomId", roomId)
                    .put("pinHash", pinHash)
                    .put("deviceName", deviceName)
                    .put("cameraSecret", cameraSecret)
                if (authToken.isNotBlank() && deviceId.isNotBlank()) {
                    register.put("authToken", authToken)
                    register.put("deviceId", deviceId)
                }
                webSocket.send(register.toString())

                pingFuture?.cancel(false)
                pingFuture = scheduler.scheduleAtFixedRate({
                    if (!stopped && connected) {
                        sendJson(JSONObject().put("type", "ping"))
                    }
                }, 15, 15, TimeUnit.SECONDS)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    return
                }
                when (msg.optString("type")) {
                    "registered" -> {
                        val ice = msg.optJSONArray("iceServers") ?: JSONArray()
                        val count = msg.optInt("viewerCount", 0)
                        listener.onConnectedAndRegistered(ice, count)
                    }
                    "viewer_joined" -> {
                        val viewerId = msg.optString("viewerId")
                        val count = msg.optInt("viewerCount", 0)
                        if (viewerId.isNotEmpty()) {
                            listener.onViewerJoined(viewerId, count)
                        }
                    }
                    "viewer_left" -> {
                        val viewerId = msg.optString("viewerId")
                        val count = msg.optInt("viewerCount", 0)
                        if (viewerId.isNotEmpty()) {
                            listener.onViewerLeft(viewerId, count)
                        }
                    }
                    "signal" -> {
                        val fromId = msg.optString("fromId")
                        val payload = msg.optJSONObject("payload") ?: return
                        listener.onSignal(fromId, payload)
                    }
                    "control" -> {
                        val fromId = msg.optString("fromId")
                        val payload = msg.optJSONObject("payload") ?: return
                        listener.onControl(fromId, payload)
                    }
                    "error" -> {
                        val code = msg.optString("code")
                        val message = msg.optString("message", "Signaling error")
                        if (code == "ROOM_IN_USE" ||
                            code == "INVALID_ROOM_ID" ||
                            code == "INVALID_SECRET" ||
                            code == "AUTH_INVALID" ||
                            code == "DEVICE_OWNED_BY_OTHER"
                        ) {
                            stopped = true
                            listener.onFatalError(message)
                        }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleSocketClosed(webSocket)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handleSocketClosed(webSocket)
            }
        })
    }

    private fun handleSocketClosed(closedSocket: WebSocket) {
        if (webSocket !== closedSocket) return
        connected = false
        pingFuture?.cancel(false)
        pingFuture = null

        if (stopped) {
            listener.onDisconnected(false)
            return
        }
        listener.onDisconnected(true)
        val delayMs = min(10_000L, 1_500L * (1L shl min(reconnectAttempt, 3)))
        reconnectAttempt++
        reconnectFuture?.cancel(false)
        if (!scheduler.isShutdown) {
            reconnectFuture = scheduler.schedule({ openSocket() }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    fun sendSignal(targetId: String, payload: JSONObject) {
        sendJson(
            JSONObject()
                .put("type", "signal")
                .put("targetId", targetId)
                .put("payload", payload)
        )
    }

    fun sendControlStatus(statusPayload: JSONObject, targetId: String? = null) {
        val msg = JSONObject()
            .put("type", "control")
            .put("payload", statusPayload)
        if (!targetId.isNullOrEmpty()) {
            msg.put("targetId", targetId)
        }
        sendJson(msg)
    }

    private fun sendJson(obj: JSONObject) {
        try {
            webSocket?.send(obj.toString())
        } catch (_: Exception) {
        }
    }

    fun close() {
        stopped = true
        connected = false
        pingFuture?.cancel(false)
        reconnectFuture?.cancel(false)
        webSocket?.close(1000, "Camera stopped")
        webSocket = null
        scheduler.shutdownNow()
        client.dispatcher.executorService.shutdown()
    }
}

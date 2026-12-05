package com.pocketcam.camera.signaling

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.min

class SignalingClient(
    private val wsUrl: String,
    private val roomId: String,
    private val pinHash: String,
    private val deviceName: String,
    private val cameraSecret: String,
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
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webSocket: WebSocket? = null
    private var stopped = false
    private var reconnectAttempt = 0

    private val pingRunnable = object : Runnable {
        override fun run() {
            if (!stopped) {
                sendJson(JSONObject().put("type", "ping"))
                mainHandler.postDelayed(this, 20_000L)
            }
        }
    }

    fun connect() {
        stopped = false
        openSocket()
    }

    private fun openSocket() {
        if (stopped) return
        val request = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectAttempt = 0
                val register = JSONObject()
                    .put("type", "register_camera")
                    .put("roomId", roomId)
                    .put("pinHash", pinHash)
                    .put("deviceName", deviceName)
                    .put("cameraSecret", cameraSecret)
                webSocket.send(register.toString())

                mainHandler.removeCallbacks(pingRunnable)
                mainHandler.postDelayed(pingRunnable, 20_000L)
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
                        if (code == "ROOM_IN_USE" || code == "INVALID_ROOM_ID" || code == "INVALID_SECRET") {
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
                handleSocketClosed()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handleSocketClosed()
            }
        })
    }

    private fun handleSocketClosed() {
        mainHandler.removeCallbacks(pingRunnable)
        if (stopped) {
            listener.onDisconnected(false)
            return
        }
        listener.onDisconnected(true)
        val delayMs = min(15_000L, 2_000L * (1L shl min(reconnectAttempt, 3)))
        reconnectAttempt++
        mainHandler.postDelayed({ openSocket() }, delayMs)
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
        webSocket?.send(obj.toString())
    }

    fun close() {
        stopped = true
        mainHandler.removeCallbacksAndMessages(null)
        webSocket?.close(1000, "Camera stopped")
        webSocket = null
        client.dispatcher.executorService.shutdown()
    }
}

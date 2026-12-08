package com.pocketcam.camera.model

import org.json.JSONArray
import org.json.JSONObject

data class ChatMessage(
    val id: String,
    val deviceId: String,
    val roomId: String,
    val senderRole: String,
    val senderName: String,
    val kind: String,
    val text: String,
    val imageDataUrl: String,
    val createdAt: Long
) {
    fun isFromDevice(): Boolean = senderRole == "device"

    fun previewSummary(): String {
        val prefix = if (senderRole == "owner") "Owner: " else "You: "
        return if (kind == "snapshot") {
            if (text.isNotBlank()) "${prefix}📸 $text" else "${prefix}📸 Snapshot"
        } else {
            "$prefix$text"
        }
    }

    companion object {
        fun fromMap(map: Map<String, Any?>?): ChatMessage? {
            map ?: return null
            val id = (map["id"] as? String)?.trim().orEmpty()
            if (id.isEmpty()) return null
            val createdRaw = map["createdAt"]
            val createdAt = when (createdRaw) {
                is Number -> createdRaw.toLong()
                is String -> createdRaw.toLongOrNull() ?: 0L
                else -> 0L
            }
            return ChatMessage(
                id = id,
                deviceId = (map["deviceId"] as? String)?.trim().orEmpty(),
                roomId = (map["roomId"] as? String)?.trim().orEmpty(),
                senderRole = (map["senderRole"] as? String)?.takeIf { it.isNotBlank() } ?: "device",
                senderName = (map["senderName"] as? String)?.takeIf { it.isNotBlank() } ?: "Device",
                kind = if (map["kind"] == "snapshot") "snapshot" else "text",
                text = (map["text"] as? String).orEmpty(),
                imageDataUrl = (map["imageDataUrl"] as? String).orEmpty(),
                createdAt = if (createdAt > 0L) createdAt else System.currentTimeMillis()
            )
        }

        fun mergeAndTrim(
            existing: List<ChatMessage>,
            incoming: List<ChatMessage>,
            maxCount: Int = 100
        ): List<ChatMessage> {
            val byId = LinkedHashMap<String, ChatMessage>()
            for (msg in existing) {
                if (msg.id.isNotBlank()) byId[msg.id] = msg
            }
            for (msg in incoming) {
                if (msg.id.isNotBlank()) byId[msg.id] = msg
            }
            val sorted = byId.values.sortedBy { it.createdAt }
            return if (sorted.size > maxCount) sorted.takeLast(maxCount) else sorted
        }

        fun fromJson(obj: JSONObject?): ChatMessage? {
            obj ?: return null
            val id = obj.optString("id").trim()
            if (id.isEmpty()) return null
            return ChatMessage(
                id = id,
                deviceId = obj.optString("deviceId").trim(),
                roomId = obj.optString("roomId").trim(),
                senderRole = obj.optString("senderRole", "device"),
                senderName = obj.optString("senderName", "Device"),
                kind = obj.optString("kind", "text"),
                text = obj.optString("text", ""),
                imageDataUrl = obj.optString("imageDataUrl", ""),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis())
            )
        }

        fun fromJsonArray(arr: JSONArray?): List<ChatMessage> {
            arr ?: return emptyList()
            val list = ArrayList<ChatMessage>(arr.length())
            for (i in 0 until arr.length()) {
                fromJson(arr.optJSONObject(i))?.let { list.add(it) }
            }
            return list
        }
    }
}

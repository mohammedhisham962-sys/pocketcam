package com.pocketcam.camera

import com.pocketcam.camera.model.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMessageTest {

    @Test
    fun fromMap_parsesTextAndSnapshotMessages() {
        val parsed = ChatMessage.fromMap(
            mapOf(
                "id" to "msg_01",
                "deviceId" to "dev_abc",
                "roomId" to "cam-123456",
                "senderRole" to "owner",
                "senderName" to "alice",
                "kind" to "text",
                "text" to "Hello from web",
                "imageDataUrl" to "",
                "createdAt" to 1700000000000L
            )
        )
        assertEquals("msg_01", parsed?.id)
        assertEquals("owner", parsed?.senderRole)
        assertEquals("Hello from web", parsed?.text)
        assertEquals(1700000000000L, parsed?.createdAt)
        assertFalse(parsed?.isFromDevice() ?: true)
        assertEquals("Owner: Hello from web", parsed?.previewSummary())

        assertNull(ChatMessage.fromMap(mapOf("id" to "", "text" to "missing")))
    }

    @Test
    fun mergeAndTrim_deduplicatesSortsAndFormatsSnapshotPreview() {
        val older = ChatMessage.fromMap(
            mapOf(
                "id" to "msg_a",
                "senderRole" to "device",
                "kind" to "snapshot",
                "text" to "",
                "imageDataUrl" to "data:image/jpeg;base64,abc=",
                "createdAt" to 200L
            )
        )!!
        val earliest = ChatMessage.fromMap(
            mapOf(
                "id" to "msg_b",
                "senderRole" to "owner",
                "kind" to "text",
                "text" to "First!",
                "createdAt" to 100L
            )
        )!!
        val updatedA = older.copy(text = "Door view")

        assertTrue(older.isFromDevice())
        assertEquals("You: 📸 Snapshot", older.previewSummary())
        assertEquals("You: 📸 Door view", updatedA.previewSummary())

        val merged = ChatMessage.mergeAndTrim(listOf(older), listOf(earliest, updatedA), maxCount = 2)
        assertEquals(listOf("msg_b", "msg_a"), merged.map { it.id })
        assertEquals("Door view", merged[1].text)
    }
}

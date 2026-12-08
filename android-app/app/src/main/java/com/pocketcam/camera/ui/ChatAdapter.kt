package com.pocketcam.camera.ui

import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.pocketcam.camera.R
import com.pocketcam.camera.model.ChatMessage
import com.pocketcam.camera.util.ImageCodec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatAdapter(
    private val onImageClick: (ChatMessage) -> Unit
) : RecyclerView.Adapter<ChatAdapter.MessageViewHolder>() {

    private val items = ArrayList<ChatMessage>()
    private val timeFormat = SimpleDateFormat("hh:mm a", Locale.getDefault())

    fun submitMessages(newMessages: List<ChatMessage>) {
        items.clear()
        items.addAll(newMessages)
        notifyDataSetChanged()
    }

    fun upsertMessage(message: ChatMessage): Boolean {
        val idx = items.indexOfFirst { it.id == message.id }
        if (idx >= 0) {
            items[idx] = message
            notifyItemChanged(idx)
            return false
        }
        items.add(message)
        if (items.size > 100) {
            items.removeAt(0)
            notifyDataSetChanged()
        } else {
            notifyItemInserted(items.size - 1)
        }
        return true
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MessageViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_chat_message, parent, false)
        return MessageViewHolder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: MessageViewHolder, position: Int) {
        val msg = items[position]
        val isDeviceOutgoing = msg.senderRole == "device"

        holder.root.gravity = if (isDeviceOutgoing) Gravity.END else Gravity.START
        holder.bubble.setBackgroundResource(
            if (isDeviceOutgoing) R.drawable.bg_bubble_outgoing else R.drawable.bg_bubble_incoming
        )

        if (msg.kind == "snapshot" && msg.imageDataUrl.isNotBlank()) {
            val bmp = ImageCodec.decodeDataUrlBitmap(msg.id, msg.imageDataUrl)
            if (bmp != null) {
                holder.ivSnapshot.visibility = View.VISIBLE
                holder.ivSnapshot.setImageBitmap(bmp)
                holder.ivSnapshot.setOnClickListener { onImageClick(msg) }
            } else {
                holder.ivSnapshot.visibility = View.GONE
                holder.ivSnapshot.setOnClickListener(null)
            }
        } else {
            holder.ivSnapshot.visibility = View.GONE
            holder.ivSnapshot.setImageDrawable(null)
            holder.ivSnapshot.setOnClickListener(null)
        }

        if (msg.text.isNotBlank()) {
            holder.tvText.visibility = View.VISIBLE
            holder.tvText.text = msg.text
        } else {
            holder.tvText.visibility = View.GONE
            holder.tvText.text = ""
        }

        val senderLabel = if (isDeviceOutgoing) "You" else msg.senderName.ifBlank { "Dashboard" }
        val formattedTime = timeFormat.format(Date(msg.createdAt))
        holder.tvMeta.text = "$senderLabel • $formattedTime"
    }

    class MessageViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val root: LinearLayout = itemView.findViewById(R.id.messageRowRoot)
        val bubble: LinearLayout = itemView.findViewById(R.id.bubbleContainer)
        val ivSnapshot: ImageView = itemView.findViewById(R.id.ivSnapshot)
        val tvText: TextView = itemView.findViewById(R.id.tvMessageText)
        val tvMeta: TextView = itemView.findViewById(R.id.tvMessageMeta)
    }
}

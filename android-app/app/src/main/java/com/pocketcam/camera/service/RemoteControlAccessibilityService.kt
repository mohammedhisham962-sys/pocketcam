package com.pocketcam.camera.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.lang.ref.WeakReference
import kotlin.math.max

class RemoteControlAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        private var instanceRef: WeakReference<RemoteControlAccessibilityService>? = null

        @Volatile
        var remoteControlAllowed: Boolean = false

        fun isServiceActive(): Boolean = instanceRef?.get() != null

        fun getInstance(): RemoteControlAccessibilityService? = instanceRef?.get()
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Window state is queried on-demand when input_text is requested.
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instanceRef?.get() === this) {
            instanceRef = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instanceRef?.get() === this) {
            instanceRef = null
        }
        super.onDestroy()
    }

    private fun getScreenDimensions(): Pair<Float, Float> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            return max(1, bounds.width()).toFloat() to max(1, bounds.height()).toFloat()
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        return max(1, metrics.widthPixels).toFloat() to max(1, metrics.heightPixels).toFloat()
    }

    fun performTap(nx: Float, ny: Float) {
        if (!remoteControlAllowed) return
        mainHandler.post {
            val (w, h) = getScreenDimensions()
            val x = (nx.coerceIn(0f, 1f) * w).coerceIn(1f, w - 1f)
            val y = (ny.coerceIn(0f, 1f) * h).coerceIn(1f, h - 1f)
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        }
    }

    fun performSwipe(nx1: Float, ny1: Float, nx2: Float, ny2: Float, durationMs: Long) {
        if (!remoteControlAllowed) return
        mainHandler.post {
            val (w, h) = getScreenDimensions()
            val x1 = (nx1.coerceIn(0f, 1f) * w).coerceIn(1f, w - 1f)
            val y1 = (ny1.coerceIn(0f, 1f) * h).coerceIn(1f, h - 1f)
            val x2 = (nx2.coerceIn(0f, 1f) * w).coerceIn(1f, w - 1f)
            val y2 = (ny2.coerceIn(0f, 1f) * h).coerceIn(1f, h - 1f)
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            val safeDuration = durationMs.coerceIn(80L, 1200L)
            val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        }
    }

    fun performSystemButton(button: String) {
        if (!remoteControlAllowed) return
        mainHandler.post {
            val action = when (button) {
                "back" -> GLOBAL_ACTION_BACK
                "home" -> GLOBAL_ACTION_HOME
                "recents" -> GLOBAL_ACTION_RECENTS
                "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
                else -> return@post
            }
            performGlobalAction(action)
        }
    }

    fun inputText(text: String) {
        if (!remoteControlAllowed) return
        mainHandler.post {
            val targetNode = findFocusedInputNode() ?: return@post
            try {
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        text
                    )
                }
                targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            } finally {
                @Suppress("DEPRECATION")
                targetNode.recycle()
            }
        }
    }

    private fun findFocusedInputNode(): AccessibilityNodeInfo? {
        val activeRoot = rootInActiveWindow
        if (activeRoot != null) {
            val focused = activeRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) {
                @Suppress("DEPRECATION")
                activeRoot.recycle()
                return focused
            }
            @Suppress("DEPRECATION")
            focused?.recycle()
            val editable = findFirstEditable(activeRoot)
            @Suppress("DEPRECATION")
            activeRoot.recycle()
            if (editable != null) return editable
        }

        for (window in windows) {
            val winRoot = window.root ?: continue
            val focused = winRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) {
                @Suppress("DEPRECATION")
                winRoot.recycle()
                return focused
            }
            @Suppress("DEPRECATION")
            focused?.recycle()
            @Suppress("DEPRECATION")
            winRoot.recycle()
        }
        return null
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isFocused) {
            return AccessibilityNodeInfo.obtain(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstEditable(child)
            @Suppress("DEPRECATION")
            child.recycle()
            if (found != null) return found
        }
        return null
    }
}

package com.pocketcam.camera.service

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast

object RemoteTouchBridge {
    fun isSupported(): Boolean = false

    fun isActive(): Boolean = false

    fun setAllowed(allowed: Boolean) {}

    fun performTap(nx: Float, ny: Float) {}

    fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {}

    fun performSystemButton(button: String) {}

    fun inputText(text: String) {}

    fun openRemoteTouchSetup(activity: Activity) {}

    fun openBatterySettings(activity: Activity) {
        Toast.makeText(
            activity,
            "Tap Battery → Unrestricted so background streaming stays stable",
            Toast.LENGTH_LONG
        ).show()
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${activity.packageName}")
            }
            activity.startActivity(intent)
        } catch (_: Exception) {
            try {
                activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }
}

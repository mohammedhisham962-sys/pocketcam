package com.pocketcam.camera.service

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder

object RemoteTouchBridge {
    fun isSupported(): Boolean = true

    fun isActive(): Boolean = RemoteControlAccessibilityService.isServiceActive()

    fun setAllowed(allowed: Boolean) {
        RemoteControlAccessibilityService.remoteControlAllowed = allowed
    }

    fun performTap(nx: Float, ny: Float) {
        RemoteControlAccessibilityService.getInstance()?.performTap(nx, ny)
    }

    fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        RemoteControlAccessibilityService.getInstance()?.performSwipe(x1, y1, x2, y2, durationMs)
    }

    fun performSystemButton(button: String) {
        RemoteControlAccessibilityService.getInstance()?.performSystemButton(button)
    }

    fun inputText(text: String) {
        RemoteControlAccessibilityService.getInstance()?.inputText(text)
    }

    fun openRemoteTouchSetup(activity: Activity) {
        if (RemoteControlAccessibilityService.isServiceActive()) {
            activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Enable Remote Touch Control")
            .setMessage(
                "To tap, swipe, and type from your laptop during Screen Share:\n\n" +
                    "1. On Android 13/14+, first open App Info → tap the 3 dots (⋮) top-right → tap \"Allow restricted settings\".\n\n" +
                    "2. Then open Accessibility → tap \"PocketCam Remote Touch\" → turn it ON."
            )
            .setPositiveButton("Open Accessibility") { _, _ ->
                activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNeutralButton("1. Open App Info") { _, _ ->
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${activity.packageName}")
                }
                activity.startActivity(intent)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun openBatterySettings(activity: Activity) {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${activity.packageName}")
            }
            activity.startActivity(intent)
        } catch (_: Exception) {
            try {
                activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(
                    activity,
                    "Open Settings -> Apps -> PocketCam -> Battery -> Unrestricted",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}

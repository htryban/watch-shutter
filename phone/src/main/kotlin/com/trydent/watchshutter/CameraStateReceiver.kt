package com.trydent.watchshutter

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Moto Camera Tweaks (LSPosed, inside the camera app) sends these the moment the camera pauses or resumes, so the
 * preview stops before the next app is shown. Spoofing them can only pause or re-check the preview.
 */
class CameraStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_PAUSED -> PreviewSession.onCameraPaused()
            ACTION_RESUMED -> PreviewSession.onCameraResumed()
        }
    }

    companion object {
        const val ACTION_PAUSED = "com.trydent.cameratweaks.CAMERA_PAUSED"
        const val ACTION_RESUMED = "com.trydent.cameratweaks.CAMERA_RESUMED"
    }
}

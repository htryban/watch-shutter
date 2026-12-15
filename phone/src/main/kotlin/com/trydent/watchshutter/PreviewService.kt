package com.trydent.watchshutter

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.IBinder

/**
 * Foreground service that only exists to keep the process alive while a preview session runs: without it the
 * phone's app freezer suspends this app a few seconds after it leaves the foreground and the stream stalls.
 */
class PreviewService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    // Camera pause/resume from Moto Camera Tweaks, only while a session runs (so the camera never wakes this app).
    private val cameraState = CameraStateReceiver()

    override fun onCreate() {
        super.onCreate()
        val f = IntentFilter().apply { addAction(CameraStateReceiver.ACTION_PAUSED); addAction(CameraStateReceiver.ACTION_RESUMED); addAction(CameraStateReceiver.ACTION_VIEWFINDER_CHANGED) }
        registerReceiver(cameraState, f, Context.RECEIVER_EXPORTED)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(cameraState) }
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Watch preview", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Streaming camera preview to the watch")
            .setOngoing(true)
            .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "preview"

        /** Starts it; from the background the system may refuse, in which case root's `am` is allowed to. */
        fun start(ctx: Context) {
            val i = Intent(ctx, PreviewService::class.java)
            try { ctx.startForegroundService(i) }
            catch (e: Exception) { Root.exec("am start-foreground-service --user 0 -n ${ctx.packageName}/.PreviewService") }
        }

        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, PreviewService::class.java)) }
    }
}

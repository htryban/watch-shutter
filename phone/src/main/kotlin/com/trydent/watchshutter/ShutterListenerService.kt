package com.trydent.watchshutter

import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService

/** Receives "/shutter" from the watch, fires the camera, and replies with the outcome. */
class ShutterListenerService : WearableListenerService() {
    override fun onMessageReceived(event: MessageEvent) {
        if (event.path != ShutterRequest.PATH) return
        val reply = when (val req = ShutterRequest.decode(event.data)) {
            null -> "error:bad request"
            else -> when (val r = CameraLauncher.launch(this, req)) {
                CameraLauncher.Result.Started -> "ok"
                is CameraLauncher.Result.Failed -> "error:${r.why}"
            }
        }
        Wearable.getMessageClient(this).sendMessage(event.sourceNodeId, ShutterRequest.PATH_RESULT, reply.toByteArray())
    }
}

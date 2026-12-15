package com.trydent.watchshutter

import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService

/** Receives "/shutter" from the watch, fires the camera, and replies with the outcome; also preview stop/cancel. */
class ShutterListenerService : WearableListenerService() {
    override fun onMessageReceived(event: MessageEvent) {
        when (event.path) {
            PreviewProtocol.PATH_STOP -> return PreviewSession.stop()
            PreviewProtocol.PATH_NOVIDEO -> { PreviewSession.noVideo(); return }
            PreviewProtocol.PATH_CANCEL -> return PreviewSession.cancel()
            PreviewProtocol.PATH_FACING -> {
                // "front" / "back", optionally followed by ",video" for video mode.
                val parts = String(event.data).split(',')
                CameraLauncher.setFacing(parts[0] == "front", parts.getOrNull(1) == "video"); return
            }
            PreviewProtocol.PATH_FLASH -> {
                val arg = String(event.data).toIntOrNull()
                val v = CameraLauncher.flash(arg?.coerceIn(0, 3))
                Wearable.getMessageClient(this).sendMessage(event.sourceNodeId, PreviewProtocol.PATH_FLASH_RESULT, (v?.toString() ?: "na").toByteArray())
                return
            }
            PreviewProtocol.PATH_ZOOM -> {
                val arg = String(event.data).toFloatOrNull()
                val v = CameraLauncher.zoom(arg)
                Wearable.getMessageClient(this).sendMessage(event.sourceNodeId, PreviewProtocol.PATH_ZOOM_RESULT, (v ?: "na").toByteArray())
                return
            }
            PreviewProtocol.PATH_LIVE -> {
                val r = ShutterRequest.decode(event.data).let { CameraLauncher.openForFraming(it?.front ?: false, it?.video ?: false) }
                val reply = if (r is CameraLauncher.Result.Failed) "error:${r.why}" else "ok"
                Wearable.getMessageClient(this).sendMessage(event.sourceNodeId, ShutterRequest.PATH_RESULT, reply.toByteArray())
                if (reply == "ok") PreviewSession.startForWatch(this, event.sourceNodeId, null)
                return
            }
            PreviewProtocol.PATH_FIRE -> {
                val r = ShutterRequest.decode(event.data)
                if (r != null && PreviewSession.fire(r)) return
                // No live session any more: behave like a normal request.
            }
            ShutterRequest.PATH -> {}
            else -> return
        }
        val req = ShutterRequest.decode(event.data)?.let { if (event.path == PreviewProtocol.PATH_FIRE) it.copy(preview = true) else it }
        val reply = when (req) {
            null -> "error:bad request"
            else -> when (val r = CameraLauncher.launch(this, req)) {
                CameraLauncher.Result.Started -> "ok"
                is CameraLauncher.Result.Failed -> "error:${r.why}"
            }
        }
        Wearable.getMessageClient(this).sendMessage(event.sourceNodeId, ShutterRequest.PATH_RESULT, reply.toByteArray())
        // The session runs on its own thread (a few seconds to ~40 s) and always ends by itself.
        if (req != null && req.preview && reply == "ok") PreviewSession.startForWatch(this, event.sourceNodeId, req)
    }
}

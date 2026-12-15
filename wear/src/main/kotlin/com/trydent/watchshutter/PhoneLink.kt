package com.trydent.watchshutter

import android.content.Context
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.CapabilityClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

object PhoneLink {
    sealed interface Outcome {
        data object Ok : Outcome
        /** Delivered, but the phone could only post a notification (overlay permission missing). */
        data class Notified(val why: String) : Outcome
        data class Error(val why: String) : Outcome
    }

    /** Fire-and-forget message (stop / cancel / fire) to the phone; false if it is not reachable. */
    suspend fun post(ctx: Context, path: String, data: ByteArray = ByteArray(0)): Boolean = try {
        val app = ctx.applicationContext
        val info = Wearable.getCapabilityClient(app).getCapability(ShutterRequest.CAPABILITY, CapabilityClient.FILTER_REACHABLE).await()
        val node = info.nodes.firstOrNull { it.isNearby } ?: info.nodes.firstOrNull()
        if (node == null) false else { Wearable.getMessageClient(app).sendMessage(node.id, path, data).await(); true }
    } catch (e: Exception) { false }

    /** Sends the request to the nearest phone running the app and waits for its reply. [path] is "/shutter" or "/shutter/live". */
    suspend fun send(ctx: Context, req: ShutterRequest, path: String = ShutterRequest.PATH): Outcome {
        val app = ctx.applicationContext
        val node = try {
            val info = Wearable.getCapabilityClient(app)
                .getCapability(ShutterRequest.CAPABILITY, CapabilityClient.FILTER_REACHABLE).await()
            info.nodes.firstOrNull { it.isNearby } ?: info.nodes.firstOrNull()
        } catch (e: Exception) {
            return Outcome.Error("Play services: ${e.message}")
        } ?: return Outcome.Error("Phone app not reachable")

        val client = Wearable.getMessageClient(app)
        val reply = CompletableDeferred<String>()
        val listener = MessageClient.OnMessageReceivedListener { e: MessageEvent ->
            if (e.path == ShutterRequest.PATH_RESULT && e.sourceNodeId == node.id) reply.complete(String(e.data))
        }
        client.addListener(listener)
        try {
            client.sendMessage(node.id, path, req.encode()).await()
            val text = withTimeoutOrNull(6000) { reply.await() } ?: return Outcome.Error("Phone did not answer")
            return when {
                text == "ok" -> Outcome.Ok
                text.startsWith("notified:") -> Outcome.Notified(text.removePrefix("notified:"))
                else -> Outcome.Error(text.removePrefix("error:"))
            }
        } catch (e: Exception) {
            return Outcome.Error("Send failed: ${e.message}")
        } finally {
            client.removeListener(listener)
        }
    }

    /** Flash: [payload] "get" or "0".."3". Returns what the camera reports (0 off, 1 on, 2 auto, 3 torch), or null when unavailable. */
    suspend fun flash(ctx: Context, payload: String): Int? {
        val app = ctx.applicationContext
        return try {
            val info = Wearable.getCapabilityClient(app).getCapability(ShutterRequest.CAPABILITY, CapabilityClient.FILTER_REACHABLE).await()
            val node = info.nodes.firstOrNull { it.isNearby } ?: info.nodes.firstOrNull() ?: return null
            val client = Wearable.getMessageClient(app)
            val reply = CompletableDeferred<String>()
            val l = MessageClient.OnMessageReceivedListener { e: MessageEvent ->
                if (e.path == PreviewProtocol.PATH_FLASH_RESULT && e.sourceNodeId == node.id) reply.complete(String(e.data))
            }
            client.addListener(l)
            try {
                client.sendMessage(node.id, PreviewProtocol.PATH_FLASH, payload.toByteArray()).await()
                withTimeoutOrNull(8000) { reply.await() }?.toIntOrNull()
            } finally { client.removeListener(l) }
        } catch (e: Exception) { null }
    }

    /** What the camera reports about its zoom. [presets] are the pill's buttons (e.g. 0.5, 1, 2, 3, 6). */
    data class Zoom(val current: Float, val presets: List<Float>) {
        /** Closest preset to the current zoom, as an index. */
        val index get() = presets.indices.minByOrNull { Math.abs(presets[it] - current) } ?: 0

        companion object {
            fun parse(s: String?): Zoom? {
                val p = s?.split(';') ?: return null
                if (p.size < 4) return null
                val presets = p[3].split(',').mapNotNull { it.toFloatOrNull() }
                val cur = p[0].toFloatOrNull() ?: return null
                return if (presets.isEmpty()) null else Zoom(cur, presets)
            }
            fun label(v: Float) = if (v < 1f) "." + Math.round(v * 10) else if (v == Math.floor(v.toDouble()).toFloat()) v.toInt().toString() + "x" else "%.1fx".format(v)
        }
    }

    /** Zoom: [payload] "get" or a zoom value ("2.0", snapped to a preset by the camera). Returns the camera's actual zoom, or null when unavailable. */
    suspend fun zoom(ctx: Context, payload: String): Zoom? {
        val app = ctx.applicationContext
        return try {
            val info = Wearable.getCapabilityClient(app).getCapability(ShutterRequest.CAPABILITY, CapabilityClient.FILTER_REACHABLE).await()
            val node = info.nodes.firstOrNull { it.isNearby } ?: info.nodes.firstOrNull() ?: return null
            val client = Wearable.getMessageClient(app)
            val reply = CompletableDeferred<String>()
            val l = MessageClient.OnMessageReceivedListener { e: MessageEvent ->
                if (e.path == PreviewProtocol.PATH_ZOOM_RESULT && e.sourceNodeId == node.id) reply.complete(String(e.data))
            }
            client.addListener(l)
            try {
                client.sendMessage(node.id, PreviewProtocol.PATH_ZOOM, payload.toByteArray()).await()
                Zoom.parse(withTimeoutOrNull(8000) { reply.await() })
            } finally { client.removeListener(l) }
        } catch (e: Exception) { null }
    }
}

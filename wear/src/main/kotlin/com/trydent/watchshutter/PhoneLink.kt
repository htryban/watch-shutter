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

    /** Sends the request to the nearest phone running the app and waits for its reply. */
    suspend fun send(ctx: Context, req: ShutterRequest): Outcome {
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
            client.sendMessage(node.id, ShutterRequest.PATH, req.encode()).await()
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
}

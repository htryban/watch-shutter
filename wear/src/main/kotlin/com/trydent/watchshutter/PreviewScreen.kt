package com.trydent.watchshutter

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.DataInputStream

/** What the preview screen was opened for: a timed shot right away, or live framing first (then a shutter button). */
sealed interface PreviewStart {
    data class Timed(val req: ShutterRequest) : PreviewStart
    data class Live(val front: Boolean, val video: Boolean) : PreviewStart
}

private enum class Phase { Connecting, Framing, Firing, Counting, Saving, Review, Ended }

/**
 * Full-screen viewfinder from the phone. The phone opens a channel to us and pushes frames (see [PreviewProtocol]);
 * leaving the screen closes the channel and tells the phone to stop streaming, so nothing keeps running.
 */
@Composable
fun PreviewScreen(start: PreviewStart, onDone: () -> Unit, onAgain: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var phase by remember { mutableStateOf(Phase.Connecting) }
    var frame by remember { mutableStateOf<Bitmap?>(null) }
    var photo by remember { mutableStateOf<Bitmap?>(null) }
    var message by remember { mutableStateOf("Connecting...") }
    var noCamera by remember { mutableStateOf(false) }
    var endAt by remember { mutableLongStateOf(0L) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var channel by remember { mutableStateOf<ChannelClient.Channel?>(null) }

    DisposableEffect(Unit) {
        val client = Wearable.getChannelClient(ctx)
        val cb = object : ChannelClient.ChannelCallback() {
            override fun onChannelOpened(ch: ChannelClient.Channel) {
                if (ch.path != PreviewProtocol.CHANNEL_PATH) return
                channel = ch
                scope.launch(Dispatchers.IO) {
                    try {
                        val inp = DataInputStream(client.getInputStream(ch).await().buffered(1 shl 16))
                        while (true) {
                            val (t, b) = PreviewProtocol.read(inp) ?: break
                            when (t) {
                                PreviewProtocol.START -> { endAt = System.currentTimeMillis() + String(b).toLong(); phase = Phase.Counting }
                                PreviewProtocol.NO_CAMERA -> noCamera = true
                                PreviewProtocol.FRAME -> {
                                    BitmapFactory.decodeByteArray(b, 0, b.size)?.let { frame = it; noCamera = false }
                                    if (phase == Phase.Connecting) phase = Phase.Framing
                                }
                                PreviewProtocol.PHOTO -> { photo = BitmapFactory.decodeByteArray(b, 0, b.size); phase = Phase.Review; buzz(ctx, true) }
                                PreviewProtocol.END -> {
                                    val why = String(b)
                                    if (why == "cancelled") withContext(Dispatchers.Main) { onDone() }
                                    else if (phase != Phase.Review) {
                                        message = when {
                                            why == "photo" -> "Photo taken"
                                            why == "video" -> "Recording started"
                                            why == "nophoto" -> "Photo taken (no preview)"
                                            why == "timeout" -> "Preview timed out"
                                            why.startsWith("error:") -> why.removePrefix("error:")
                                            else -> why
                                        }
                                        phase = Phase.Ended
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) { /* channel closed */ }
                    if (phase != Phase.Review && phase != Phase.Ended) { message = "Preview ended"; phase = Phase.Ended }
                }
            }
        }
        client.registerChannelCallback(cb)
        onDispose {
            client.unregisterChannelCallback(cb)
            channel?.let { client.close(it) }
            // Streaming only: a shot that is already counting down still happens (Cancel is the explicit abort).
            if (phase != Phase.Review && phase != Phase.Ended) scope.launch { PhoneLink.post(ctx, PreviewProtocol.PATH_STOP) }
        }
    }

    // Ask the phone. For a timed shot the phone answers with 'S' (countdown start) on the channel.
    LaunchedEffect(Unit) {
        val o = when (start) {
            is PreviewStart.Timed -> PhoneLink.send(ctx, start.req.copy(preview = true))
            is PreviewStart.Live -> PhoneLink.send(ctx, ShutterRequest(1, start.front, start.video), PreviewProtocol.PATH_LIVE)
        }
        if (o !is PhoneLink.Outcome.Ok) {
            message = when (o) { is PhoneLink.Outcome.Error -> o.why; else -> "Check the phone" }
            buzz(ctx, false); phase = Phase.Ended
        }
    }
    // The phone never opens a channel: give up after a while instead of staring at "Connecting".
    LaunchedEffect(phase) {
        if (phase == Phase.Connecting) { delay(15_000); if (phase == Phase.Connecting) { message = "No preview from phone"; phase = Phase.Ended } }
    }
    LaunchedEffect(phase) {
        while (phase == Phase.Counting) { now = System.currentTimeMillis(); delay(100) }
    }
    // After the countdown, wait for the photo ("Saving"). The phone stops sending frames about then.
    LaunchedEffect(phase, endAt) {
        if (phase == Phase.Counting) {
            delay((endAt - System.currentTimeMillis()).coerceAtLeast(0) + 700)
            if (phase == Phase.Counting) phase = Phase.Saving
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val shown = if (phase == Phase.Review) photo else frame
        if (shown != null && !(noCamera && phase != Phase.Review)) {
            Image(
                shown.asImageBitmap(), null, Modifier.fillMaxSize(),
                contentScale = if (phase == Phase.Review) ContentScale.Fit else ContentScale.Crop,
            )
        }
        val centered = when {
            phase == Phase.Connecting -> message
            noCamera && phase != Phase.Review && phase != Phase.Ended -> "Camera not open on the phone"
            phase == Phase.Ended -> message
            phase == Phase.Firing -> "Starting..."
            else -> null
        }
        if (centered != null) Text(centered, Modifier.align(Alignment.Center).padding(24.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)

        if (phase == Phase.Counting) {
            val left = ((endAt - now + 999) / 1000).coerceAtLeast(0)
            Text(
                if (left > 0) "$left" else "", Modifier.align(Alignment.Center).background(Color(0x66000000), androidx.compose.foundation.shape.CircleShape).padding(horizontal = 20.dp, vertical = 8.dp),
                style = MaterialTheme.typography.displayMedium,
            )
        }
        if (phase == Phase.Saving) Text("Saving...", Modifier.align(Alignment.BottomCenter).padding(bottom = 28.dp))

        Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            when (phase) {
                Phase.Framing -> {
                    for (s in listOf(3, 10)) CompactButton({
                        phase = Phase.Firing
                        val live = start as? PreviewStart.Live
                        scope.launch { PhoneLink.post(ctx, PreviewProtocol.PATH_FIRE, ShutterRequest(s, live?.front ?: false, live?.video ?: false, preview = true).encode()) }
                    }) { Text("$s s") }
                }
                Phase.Counting -> CompactButton({ scope.launch { PhoneLink.post(ctx, PreviewProtocol.PATH_CANCEL) } }) { Text("Cancel") }
                Phase.Review -> { CompactButton(onDone) { Text("Done") }; CompactButton(onAgain) { Text("Again") } }
                Phase.Ended -> CompactButton(onDone) { Text("Close") }
                else -> {}
            }
        }
    }
}

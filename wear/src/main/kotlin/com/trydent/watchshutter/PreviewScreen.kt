package com.trydent.watchshutter

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.Image
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.focus.FocusRequester
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Button
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.foundation.clickable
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
    var front by remember { mutableStateOf(when (start) { is PreviewStart.Live -> start.front; is PreviewStart.Timed -> start.req.front }) }
    var video by remember { mutableStateOf(when (start) { is PreviewStart.Live -> start.video; is PreviewStart.Timed -> start.req.video }) }
    var seconds by remember { mutableIntStateOf(Prefs.delay(ctx)) }
    var previewOn by remember { mutableStateOf(Prefs.preview(ctx)) }
    // Flash as the camera reports it: 0 off, 1 on, 2 auto, 3 torch; -2 not asked yet, -1 unavailable.
    var flash by remember { mutableIntStateOf(-2) }
    // H.264 mode: the phone announced a video size ('M'); null while it sends JPEG frames.
    var videoSize by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var zoom by remember { mutableIntStateOf(Prefs.zoom(ctx)) }
    // The viewfinder inside the video frame (l, t, r, b as 0..1); the whole frame until the phone says otherwise.
    var crop by remember { mutableStateOf(floatArrayOf(0f, 0f, 1f, 1f)) }
    // Camera zoom as it reports it; null = not known / camera module not answering.
    var camZoom by remember { mutableStateOf<PhoneLink.Zoom?>(null) }
    var zoomBusy by remember { mutableStateOf(false) }
    val decoder = remember {
        VideoDecoder(
            onFrame = { noCamera = false; if (phase == Phase.Connecting) phase = Phase.Framing },
            onFail = { why ->
                // Ask the phone for JPEG frames instead; they arrive as 'F' messages.
                videoSize = null
                scope.launch { PhoneLink.post(ctx, PreviewProtocol.PATH_NOVIDEO) }
            },
        )
    }
    val scroll = rememberScrollState()
    val focus = remember { FocusRequester() }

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
                                PreviewProtocol.MODE -> String(b).split('x').let { p ->
                                    val w = p[0].toInt(); val h = p[1].toInt()
                                    decoder.configure(w, h); videoSize = w to h
                                }
                                PreviewProtocol.CROP -> String(b).split(',').mapNotNull { it.toFloatOrNull() }.takeIf { it.size == 4 && it[2] > it[0] && it[3] > it[1] }?.let { crop = it.toFloatArray() }
                                PreviewProtocol.VIDEO -> decoder.feed(b)
                                PreviewProtocol.RESET -> decoder.reset()
                                PreviewProtocol.FRAME -> {
                                    videoSize = null
                                    BitmapFactory.decodeByteArray(b, 0, b.size)?.let { frame = it; noCamera = false }
                                    if (phase == Phase.Connecting) phase = Phase.Framing
                                }
                                PreviewProtocol.PHOTO -> { photo = BitmapFactory.decodeByteArray(b, 0, b.size); phase = Phase.Review; buzz(ctx, true) }
                                PreviewProtocol.END -> {
                                    val why = String(b)
                                    if (why == "cancelled") { photo = null; phase = Phase.Framing }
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
            decoder.release()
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
    fun fire(s: Int) {
        scope.launch { PhoneLink.post(ctx, PreviewProtocol.PATH_FIRE, ShutterRequest(s, front, video, preview = true).encode()) }
    }

    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    // The controls page only exists while framing; make sure we are back on the viewfinder otherwise.
    LaunchedEffect(phase) { if (phase != Phase.Framing) scroll.scrollTo(0) }
    // Ask the camera for its flash mode whenever we are (back) in framing.
    LaunchedEffect(phase == Phase.Framing) {
        if (phase == Phase.Framing) {
            flash = PhoneLink.flash(ctx, "get") ?: -1
            camZoom = PhoneLink.zoom(ctx, "get")
        }
    }
    // After the countdown, wait for the photo ("Saving"). The phone stops sending frames about then.
    LaunchedEffect(phase, endAt) {
        if (phase == Phase.Counting) {
            delay((endAt - System.currentTimeMillis()).coerceAtLeast(0) + 700)
            if (phase == Phase.Counting) phase = Phase.Saving
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
      val pageHeight = maxHeight
      Column(Modifier.fillMaxSize().verticalScroll(scroll, enabled = phase == Phase.Framing).rotaryScrollable(RotaryScrollableDefaults.behavior(scroll), focus)) {
    Box(Modifier.fillMaxWidth().height(pageHeight)) {
        // Hardware-decoded viewfinder, scaled by [zoom] (fill / medium / whole screen / inside the circle); tap the preview to cycle.
        BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()
            .clickable(enabled = phase != Phase.Review, indication = null, interactionSource = null) { zoom = (zoom + 1) % 4; Prefs.setZoom(ctx, zoom) }) {
            val density = LocalDensity.current
            val vs = videoSize
            val c = crop
            // The camera viewfinder is the part of the video frame (l,t,r,b) that the zoom levels work on; the rest of the
            // frame is cut away by the inner box, then the whole frame is shifted so the viewfinder sits in the centre.
            var cw = 1.dp; var ch = 1.dp; var fw = 1.dp; var fh = 1.dp; var ox = 0; var oy = 0
            if (vs != null) {
                val vw = vs.first.toFloat(); val vh = vs.second.toFloat()
                val rw = (c[2] - c[0]) * vw; val rh = (c[3] - c[1]) * vh
                val sc = zoomScale(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat(), rw, rh, zoom)
                with(density) { cw = (rw * sc).toDp(); ch = (rh * sc).toDp(); fw = (vw * sc).toDp(); fh = (vh * sc).toDp() }
                ox = ((0.5f - (c[0] + c[2]) / 2f) * vw * sc).toInt(); oy = ((0.5f - (c[1] + c[3]) / 2f) * vh * sc).toInt()
            }
            Box(Modifier.align(Alignment.Center).requiredSize(cw, ch).clipToBounds()) {
                AndroidView(
                    factory = { c2 ->
                        TextureView(c2).apply {
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                private var surface: Surface? = null
                                override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
                                    surface = Surface(st).also { decoder.setSurface(it) }
                                }
                                override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, w: Int, h: Int) {}
                                override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean {
                                    decoder.setSurface(null); surface?.release(); surface = null; return true
                                }
                                override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) {}
                            }
                        }
                    },
                    modifier = Modifier.align(Alignment.Center).offset { IntOffset(ox, oy) }.requiredSize(fw, fh),
                )
            }
        }
        if (phase == Phase.Review || noCamera) Box(Modifier.fillMaxSize().background(Color.Black))
        val shown = if (phase == Phase.Review) photo else frame
        if (shown != null && !(noCamera && phase != Phase.Review) && (videoSize == null || phase == Phase.Review)) {
            Image(
                shown.asImageBitmap(), null, Modifier.fillMaxSize(),
                contentScale = if (phase == Phase.Review) ContentScale.Fit else ZoomScale(zoom),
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
        if (phase == Phase.Saving) Text("Saving...", Modifier.align(Alignment.BottomCenter).padding(bottom = 52.dp))

        Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 38.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            when (phase) {
                Phase.Framing -> {
                    for (s in listOf(3, 10)) CompactButton({ phase = Phase.Firing; fire(s) }) { Text("$s s") }
                }
                Phase.Counting -> CompactButton({ scope.launch { PhoneLink.post(ctx, PreviewProtocol.PATH_CANCEL) } }) { Text("Cancel") }
                Phase.Review -> { CompactButton(onDone) { Text("Done") }; CompactButton(onAgain) { Text("Again") } }
                Phase.Ended -> CompactButton(onDone) { Text("Close") }
                else -> {}
            }
        }
    }
    if (phase == Phase.Framing) Column(
        Modifier.fillMaxWidth().padding(start = 26.dp, end = 26.dp, top = 30.dp, bottom = 44.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val rowMod = Modifier.fillMaxWidth().height(42.dp)
        FilledTonalButton({
            scope.launch {
                if (flash < 0) { flash = PhoneLink.flash(ctx, "get") ?: -1; return@launch }
                val next = when (flash) { 0 -> 2; 2 -> 1; 1 -> 3; else -> 0 }
                flash = PhoneLink.flash(ctx, next.toString()) ?: -1
            }
        }, rowMod) { Text(when (flash) { 0 -> "Flash: off"; 1 -> "Flash: on"; 2 -> "Flash: auto"; 3 -> "Flash: torch"; -2 -> "Flash..."; else -> "Flash: needs Camera Tweaks" }, maxLines = 1) }
        FilledTonalButton({
            front = !front; Prefs.setFront(ctx, front)
            scope.launch {
                PhoneLink.post(ctx, PreviewProtocol.PATH_FACING, ((if (front) "front" else "back") + if (video) ",video" else "").toByteArray())
                delay(2500); flash = PhoneLink.flash(ctx, "get") ?: -1; camZoom = PhoneLink.zoom(ctx, "get")
            }
        }, rowMod) { Text(if (front) "Front camera" else "Back camera", maxLines = 1) }
        FilledTonalButton({
            video = !video; Prefs.setVideo(ctx, video)
            // Switch the camera's mode now, so the preview shows what will be captured.
            scope.launch {
                PhoneLink.post(ctx, PreviewProtocol.PATH_FACING, ((if (front) "front" else "back") + if (video) ",video" else "").toByteArray())
                delay(2500); camZoom = PhoneLink.zoom(ctx, "get")
            }
        }, rowMod) { Text(if (video) "Video" else "Photo", maxLines = 1) }
        // Camera zoom: steps through the zoom pill's presets (the phone presses the pill's own button); the label is what the camera reports.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            val z = camZoom
            fun step(d: Int) {
                val cur = camZoom
                if (cur == null) { scope.launch { camZoom = PhoneLink.zoom(ctx, "get") }; return }
                if (zoomBusy) return
                val i = (cur.index + d).coerceIn(0, cur.presets.lastIndex)
                zoomBusy = true
                scope.launch { camZoom = PhoneLink.zoom(ctx, cur.presets[i].toString()) ?: cur; zoomBusy = false }
            }
            CompactButton({ step(-1) }) { Text("-") }
            Text(if (z == null) "Zoom: ?" else "Zoom " + PhoneLink.Zoom.label(z.current), style = MaterialTheme.typography.titleMedium, maxLines = 1)
            CompactButton({ step(1) }) { Text("+") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            CompactButton({ seconds = (seconds - 1).coerceAtLeast(1) }) { Text("-") }
            Text("$seconds s", style = MaterialTheme.typography.titleMedium)
            CompactButton({ seconds = (seconds + 1).coerceAtMost(30) }) { Text("+") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (p in listOf(3, 10, 20)) CompactButton({ seconds = p }) { Text("$p") }
        }
        Button({ Prefs.setDelay(ctx, seconds); phase = Phase.Firing; fire(seconds) }, rowMod) { Text("Start") }
        FilledTonalButton({ previewOn = !previewOn; Prefs.setPreview(ctx, previewOn) }, rowMod) { Text(if (previewOn) "Preview: on" else "Preview: off", maxLines = 1) }
    }
      }
    }
}

/**
 * Scale for the viewfinder: 0 fills the screen (crop), 1 is halfway to 2, 2 fits the phone screen into the watch's
 * square (the round display still clips its corners), 3 fits it inside the circle so nothing at all is cut off.
 */
private fun zoomScale(boxW: Float, boxH: Float, w: Float, h: Float, zoom: Int): Float {
    val fill = maxOf(boxW / w, boxH / h)
    val fit = minOf(boxW / w, boxH / h)
    return when (zoom) {
        0 -> fill
        2 -> fit
        3 -> minOf(boxW, boxH) / kotlin.math.hypot(w, h)
        else -> kotlin.math.sqrt(fill * fit)
    }
}

/** The same zoom levels for the JPEG fallback frames. */
private class ZoomScale(val zoom: Int) : ContentScale {
    override fun computeScaleFactor(srcSize: androidx.compose.ui.geometry.Size, dstSize: androidx.compose.ui.geometry.Size): androidx.compose.ui.layout.ScaleFactor {
        val s = zoomScale(dstSize.width, dstSize.height, srcSize.width, srcSize.height, zoom)
        return androidx.compose.ui.layout.ScaleFactor(s, s)
    }
}

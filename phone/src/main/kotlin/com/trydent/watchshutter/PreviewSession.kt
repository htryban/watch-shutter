package com.trydent.watchshutter

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.Wearable
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * One live preview + photo review run, started right after the camera was launched. At most one at a time.
 *
 * Streams viewfinder frames to the watch until the shutter fires (delay + a margin), the watch goes away, the user
 * cancels, or [HARD_LIMIT_MS] passes. Then it looks for the new photo, sends a small copy, and closes. The capture
 * loop is a plain thread that always ends; it is never left running.
 */
class PreviewSession private constructor(
    initial: ShutterRequest?,
    private val openSink: () -> Sink,
) {
    /** Where frames go: the watch channel, or a directory for the on-phone test. */
    interface Sink : java.io.Closeable {
        val out: DataOutputStream
    }

    @Volatile private var stopped = false
    @Volatile private var cancelRequested = false
    @Volatile private var liveT0 = 0L
    /** The shot being counted down; null while only framing (live mode). */
    @Volatile private var req: ShutterRequest? = initial
    /** H.264 via screenrecord; falls back to JPEG screencap frames when it cannot start or the watch cannot decode it. */
    @Volatile private var useVideo = true
    @Volatile private var pendingFire: ShutterRequest? = null
    /** Set by Moto Camera Tweaks' pause broadcast: the camera is leaving the screen, stop streaming right now. */
    @Volatile private var cameraLeft = false
    /** Set by its resume broadcast: re-check the camera now instead of waiting for the next poll. */
    @Volatile private var recheck = false
    /** The camera's viewfinder rectangle (from Camera Tweaks: pushed on change, queried when the camera (re)appears); null = unknown, stream the whole panel. */
    @Volatile private var vf: Viewfinder? = null
    @Volatile private var vfQuery = true
    private val thread = Thread(::run, "ws-preview")

    private fun run() {
        val t0 = SystemClock.elapsedRealtime()
        var shotT0 = t0
        liveT0 = t0
        var sinceSec = System.currentTimeMillis() / 1000 - 2
        var sink: Sink? = null
        var grab: ScreenGrabber? = null
        var video: VideoStreamer? = null
        var videoPanel = ""
        var planned = 0 to 0          // size asked of the recorder (the encoder may have refused it and used a smaller one)
        var sentVf: Viewfinder? = null // the rectangle the watch was last told about
        var lastRestart = 0L
        var jpegCropSent = false
        var quickDeaths = 0
        var end = "timeout"
        try {
            sink = openSink()
            val out = sink.out
            req?.let { PreviewProtocol.write(out, PreviewProtocol.START, (it.delaySeconds * 1000).toString().toByteArray()) }
            grab = ScreenGrabber()
            Log.i(TAG, "streaming display ${grab.displayId}")
            var level = 0
            var fast = 0
            var frames = 0
            var bytes = 0L
            var cameraOpen = false
            var lastCheck = 0L
            var notified = false
            while (!stopped) {
                val t = SystemClock.elapsedRealtime()
                pendingFire?.let { f ->
                    pendingFire = null
                    val r = CameraLauncher.launch(appCtx, f)
                    if (r is CameraLauncher.Result.Failed) { end = "error:${r.why}"; break }
                    req = f; shotT0 = SystemClock.elapsedRealtime(); sinceSec = System.currentTimeMillis() / 1000 - 2
                    PreviewProtocol.write(out, PreviewProtocol.START, (f.delaySeconds * 1000).toString().toByteArray())
                }
                if (cancelRequested) {
                    cancelRequested = false
                    val c = req
                    // Back only while the camera is counting down: afterwards it would close the camera (or the shot is gone).
                    if (c != null && t - shotT0 < c.delaySeconds * 1000L) {
                        Root.exec("input keyevent KEYCODE_BACK")
                        req = null; liveT0 = SystemClock.elapsedRealtime()
                        PreviewProtocol.write(out, PreviewProtocol.END, "cancelled".toByteArray())
                        Log.i(TAG, "countdown cancelled, back to framing")
                        continue
                    }
                }
                val r = req
                val limit = if (r == null) LIVE_LIMIT_MS - (t - liveT0) else minOf(r.delaySeconds * 1000L + SHUTTER_MARGIN_MS, HARD_LIMIT_MS) - (t - shotT0)
                if (limit <= 0) break
                // Only the Moto camera in front is worth streaming. Camera Tweaks reports pause/resume at once; without
                // it, this falls back to polling about twice a second.
                if (cameraLeft) {
                    cameraLeft = false
                    if (cameraOpen) {
                        cameraOpen = false
                        video?.close(); video = null
                        PreviewProtocol.write(out, PreviewProtocol.NO_CAMERA, ByteArray(0))
                        PreviewProtocol.write(out, PreviewProtocol.RESET, ByteArray(0))
                        out.flush()
                        Log.i(TAG, "camera paused: stream stopped")
                    }
                    lastCheck = t
                }
                if (recheck) { recheck = false; lastCheck = 0; vfQuery = true }
                if (t - lastCheck > CAMERA_CHECK_MS) {
                    lastCheck = t
                    val open = grab.cameraOpen()
                    // Fold/unfold: the camera moves to the other panel, so the recorder has to follow.
                    if (open) {
                        val p = grab.activePanel()
                        if (p.id != grab.displayId) { grab.panel = p; vf = null; vfQuery = true; Log.i(TAG, "display changed to ${p.id}") }
                        if (video != null && p.id != videoPanel) { video.close(); video = null; PreviewProtocol.write(out, PreviewProtocol.RESET, ByteArray(0)) }
                    }
                    if (open != cameraOpen || !notified) {
                        cameraOpen = open; notified = true
                        if (!open) PreviewProtocol.write(out, PreviewProtocol.NO_CAMERA, ByteArray(0))
                        Log.i(TAG, "camera open=$open")
                    }
                }
                if (!cameraOpen) {
                    // Nothing to show: stop the recorder; a fresh one (SPS/PPS + keyframe) starts when the camera is back.
                    if (video != null) { video.close(); video = null; PreviewProtocol.write(out, PreviewProtocol.RESET, ByteArray(0)) }
                    Thread.sleep(250); continue
                }
                if (useVideo) {
                    var v = video
                    if (v == null) {
                        val p = grab.panel
                        if (vfQuery) { vfQuery = false; CameraLauncher.viewfinder()?.let { vf = it }; Log.i(TAG, "viewfinder: $vf") }
                        val f = vf?.takeIf { it.fitsPanel(p.w, p.h) }
                        // The rectangle is in the camera window's coordinates, which also give the recorded display's size (rotation).
                        val (dw, dh) = if (f != null) f.dw to f.dh else p.w to p.h
                        planned = Viewfinder.recordSize(dw, dh, f)
                        v = VideoStreamer.start(p.id, planned.first, planned.second)
                        if (v == null) { Log.w(TAG, "screenrecord unavailable, using JPEG frames"); useVideo = false; continue }
                        video = v; videoPanel = p.id; lastRestart = SystemClock.elapsedRealtime()
                        PreviewProtocol.write(out, PreviewProtocol.MODE, "${v.width}x${v.height}".toByteArray())
                        PreviewProtocol.write(out, PreviewProtocol.CROP, (f?.cropText() ?: Viewfinder.FULL).toByteArray())
                        sentVf = f
                        Log.i(TAG, "record ${v.width}x${v.height} for display ${dw}x$dh, viewfinder $f")
                    }
                    // The viewfinder moved (tent/fold/mode): tell the watch, or restart at a better size when it drifted too far.
                    val nf = vf?.takeIf { it.fitsPanel(grab.panel.w, grab.panel.h) }
                    if (nf != null && nf != sentVf) {
                        if (SystemClock.elapsedRealtime() - lastRestart > 1500 && Viewfinder.needsRestart(planned, nf.dw, nf.dh, nf)) {
                            Log.i(TAG, "viewfinder $nf needs another record size, restarting recorder")
                            v.close(); video = null
                            PreviewProtocol.write(out, PreviewProtocol.RESET, ByteArray(0))
                            continue
                        }
                        sentVf = nf
                        PreviewProtocol.write(out, PreviewProtocol.CROP, nf.cropText().toByteArray())
                        Log.i(TAG, "viewfinder -> $nf")
                    }
                    val chunk = v.poll(40)
                    if (chunk != null && !cameraLeft) {
                        val ts = SystemClock.elapsedRealtime()
                        PreviewProtocol.write(out, PreviewProtocol.VIDEO, chunk)
                        frames++; bytes += chunk.size
                        val sendMs = SystemClock.elapsedRealtime() - ts
                        if (frames % 30 == 1) Log.i(TAG, "video chunk $frames ${chunk.size}B send=${sendMs}ms")
                    }
                    if (v.overflow || v.ended) {
                        Log.i(TAG, if (v.overflow) "video backlog, restarting recorder" else "recorder ended, restarting")
                        if (SystemClock.elapsedRealtime() - v.startedAt < 1500 && ++quickDeaths >= 3) { useVideo = false }
                        v.close(); video = null
                        PreviewProtocol.write(out, PreviewProtocol.RESET, ByteArray(0))
                    }
                    continue
                }
                if (video != null) { video.close(); video = null; PreviewProtocol.write(out, PreviewProtocol.RESET, ByteArray(0)) }
                val (w, q) = LEVELS[level]
                val jf = vf?.takeIf { it.fitsPanel(grab.panel.w, grab.panel.h) }
                // JPEG frames are cropped here, so the watch shows them whole.
                if (!jpegCropSent) { jpegCropSent = true; PreviewProtocol.write(out, PreviewProtocol.CROP, Viewfinder.FULL.toByteArray()) }
                val jpg = grab.grab(w, q, jf?.norm()) ?: break
                val tSend = SystemClock.elapsedRealtime()
                PreviewProtocol.write(out, PreviewProtocol.FRAME, jpg)
                val now = SystemClock.elapsedRealtime()
                frames++; bytes += jpg.size
                // The Bluetooth link is slow: back off when a send is slow, creep back up when it is fast.
                val sendMs = now - tSend
                if (sendMs > 350 && level < LEVELS.lastIndex) { level++; fast = 0 }
                else if (sendMs < 100 && ++fast >= 6 && level > 0) { level--; fast = 0 }
                if (frames % 5 == 1) Log.i(TAG, "frame $frames ${w}px ${jpg.size}B cap=${tSend - t}ms send=${sendMs}ms level=$level")
                val rest = FRAME_INTERVAL_MS - (now - t)
                if (rest > 0) Thread.sleep(rest)
            }
            val secs = (SystemClock.elapsedRealtime() - t0) / 1000.0
            Log.i(TAG, "stream done: $frames frames, ${bytes / 1024} KB in ${"%.1f".format(secs)} s (%.1f fps)".format(frames / secs))
            video?.close(); video = null
            grab.close(); grab = null
            val r = req
            if (!end.startsWith("error")) end = when {
                stopped -> "stopped"
                r == null -> "timeout"
                r.video -> "video"
                else -> {
                    val photo = findPhoto(sinceSec)
                    if (photo != null) { PreviewProtocol.write(out, PreviewProtocol.PHOTO, photo); "photo" } else "nophoto"
                }
            }
            if (end != "stopped") PreviewProtocol.write(out, PreviewProtocol.END, end.toByteArray())
        } catch (e: Exception) {
            Log.w(TAG, "session ended: $e")
        } finally {
            Log.i(TAG, "end=$end")
            runCatching { video?.close() }
            runCatching { grab?.close() }
            runCatching { sink?.close() }
            if (current === this) { current = null; PreviewService.stop(appCtx) }
        }
    }

    /** (The Moto camera leaves a fresh photo as ".pending-*" for a long while, so those count too.)
     *  Polls DCIM/Camera for a photo newer than the request, waits until its size settles, returns a ~450 px JPEG. */
    /**
     * The photo to review: with Moto Camera Tweaks' timer burst the camera takes several, so wait for all of them (or
     * until none has appeared for [BURST_GAP_MS]) and show the last one.
     */
    private fun findPhoto(sinceSec: Long): ByteArray? {
        val expected = burstSize()
        val limit = SystemClock.elapsedRealtime() + PHOTO_WAIT_MS + (expected - 1) * BURST_GAP_MS
        var lastSeen = ""
        var lastNewAt = 0L
        while (!stopped && SystemClock.elapsedRealtime() < limit) {
            val out = Root.exec("ls -t $DCIM/*.jpg $DCIM/*.heic $DCIM/.pending-* 2>/dev/null | head -${expected + 2} | while read f; do stat -c '%Y %s %n' \"\$f\"; done").trim()
            val fresh = out.lines().map { it.split(' ', limit = 3) }.filter { it.size == 3 && (it[0].toLongOrNull() ?: 0) >= sinceSec }
            val newest = fresh.firstOrNull()
            if (newest != null) {
                val line = newest.joinToString(" ")
                val now = SystemClock.elapsedRealtime()
                if (newest[2] != lastSeen.split(' ', limit = 3).getOrNull(2)) lastNewAt = now
                // Same name and size twice in a row = fully written; then all expected shots, or a long enough pause.
                val settled = line == lastSeen
                val done = fresh.size >= expected || now - lastNewAt >= BURST_GAP_MS || expected <= 1
                if (settled && done) {
                    val bytes = Root.cat(newest[2])
                    val small = bytes?.let { shrink(it) }
                    if (small != null) { Log.i(TAG, "review photo ${newest[2]} (${fresh.size}/$expected) ${bytes.size}B -> ${small.size}B"); return small }
                }
                lastSeen = line
            }
            Thread.sleep(500)
        }
        Log.w(TAG, "no new photo found")
        return null
    }

    /** Photos per timed shot: Moto Camera Tweaks' camera_tweaks_timer_burst (default 5 when the module is installed). */
    private fun burstSize(): Int {
        val v = Settings.Global.getString(appCtx.contentResolver, "camera_tweaks_timer_burst")?.toIntOrNull()
        if (v != null) return v.coerceIn(1, 30)
        val installed = runCatching { appCtx.packageManager.getPackageInfo("com.trydent.cameratweaks", 0) }.isSuccess
        return if (installed) 5 else 1
    }

    private fun shrink(jpeg: ByteArray): ByteArray? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)
        if (o.outWidth <= 0) return null
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= REVIEW_PX) sample *= 2
        var bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val rot = when (ExifInterface(ByteArrayInputStream(jpeg)).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        val scale = REVIEW_PX.toFloat() / maxOf(bmp.width, bmp.height)
        val m = Matrix().apply { postRotate(rot); if (scale < 1f) postScale(scale, scale) }
        bmp = android.graphics.Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        return ByteArrayOutputStream().also { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
    }

    companion object {
        private const val TAG = "WS.Preview"
        private const val DCIM = "/sdcard/DCIM/Camera"
        const val HARD_LIMIT_MS = 30_000L
        private const val LIVE_LIMIT_MS = 120_000L
        private const val CAMERA_CHECK_MS = 500L
        private const val SHUTTER_MARGIN_MS = 1_200L
        private const val PHOTO_WAIT_MS = 35_000L   // HDR processing can keep the file in .pending for ~20 s
        private const val FRAME_INTERVAL_MS = 220L   // ~4.5 fps ceiling; screencap itself needs ~200 ms
        private const val REVIEW_PX = 450
        private const val BURST_GAP_MS = 6_000L   // dark scenes: ~5 s between burst shots (focus timeout)
        // (width px, JPEG quality), best first.
        private val LEVELS = listOf(320 to 60, 256 to 55, 192 to 50, 128 to 45)

        @Volatile private var current: PreviewSession? = null
        private lateinit var appCtx: Context

        /** Streams to the watch node [nodeId] over a ChannelClient channel. */
        fun startForWatch(ctx: Context, nodeId: String, req: ShutterRequest?) = begin(ctx, req) {
            val app = ctx.applicationContext
            val client = Wearable.getChannelClient(app)
            val ch = Tasks.await(client.openChannel(nodeId, PreviewProtocol.CHANNEL_PATH), 6, TimeUnit.SECONDS)
            val os = Tasks.await(client.getOutputStream(ch), 6, TimeUnit.SECONDS)
            object : Sink {
                override val out = DataOutputStream(os.buffered(1 shl 14))
                override fun close() { runCatching { out.flush() }; runCatching { os.close() }; client.close(ch) }
            }
        }

        /** Same stream, written to [dir] (frame_N.jpg, photo.jpg) so it can be tested without a watch. */
        fun startToDir(ctx: Context, dir: File, req: ShutterRequest?) = begin(ctx, req) {
            dir.mkdirs()
            val pipe = java.io.PipedOutputStream()
            val inp = java.io.PipedInputStream(pipe, 1 shl 20)
            val reader = Thread {
                runCatching {
                    val d = java.io.DataInputStream(inp)
                    var n = 0
                    while (true) {
                        val (t, b) = PreviewProtocol.read(d) ?: break
                        when (t) {
                            PreviewProtocol.FRAME -> File(dir, "frame_${n++}.jpg").writeBytes(b)
                            PreviewProtocol.PHOTO -> File(dir, "photo.jpg").writeBytes(b)
                            else -> Log.i(TAG, "test sink: ${t.toChar()} ${String(b).take(20)}")
                        }
                    }
                }
            }.apply { start() }
            object : Sink {
                override val out = DataOutputStream(pipe)
                override fun close() { runCatching { pipe.close() }; reader.join(2000) }
            }
        }

        private fun begin(ctx: Context, req: ShutterRequest?, open: () -> Sink): PreviewSession {
            appCtx = ctx.applicationContext
            current?.stop()
            PreviewService.start(appCtx)
            return PreviewSession(req, open).also { current = it; it.thread.start() }
        }

        /** Fires the timed shot into the running live session; false when there is none. */
        fun fire(req: ShutterRequest): Boolean {
            val s = current ?: return false
            if (s.req != null || s.stopped) return false
            s.pendingFire = req
            return true
        }

        /** The watch cannot decode H.264: switch the running session to JPEG frames. */
        fun noVideo() { current?.useVideo = false }

        /** Stop streaming (watch screen closed); the shot itself is left alone. */
        fun stop() { current?.stop() }

        /** Moto Camera Tweaks' broadcasts from inside the camera: it paused (leaving the screen) or resumed. */
        fun onCameraPaused() { current?.cameraLeft = true }
        fun onCameraResumed() { current?.recheck = true }

        /** Camera Tweaks pushed a new viewfinder rectangle ("l,t,r,b,displayW,displayH"). */
        fun onViewfinder(rect: String?) { Viewfinder.parse(rect)?.let { current?.vf = it } }

        /** Abort the running countdown (Back on the camera) and keep streaming as live framing. */
        fun cancel() { current?.cancelRequested = true }
    }

    private fun stop() { stopped = true }
}

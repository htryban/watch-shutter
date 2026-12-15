package com.trydent.watchshutter

import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hardware H.264 from root `screenrecord --output-format=h264 -` (Annex-B on stdout, no mp4 muxing).
 *
 * A pump thread reads the pipe and queues chunks; a chunk ends where the pipe went quiet for a moment, which is
 * where the encoder finished writing a frame, so the watch can decode it without waiting for the next start code.
 * If the consumer falls behind ([MAX_BACKLOG] bytes queued) [overflow] turns true and the owner restarts the recorder
 * (the new stream begins with SPS/PPS + a keyframe, so the watch resyncs cleanly).
 *
 * The recorder is started as `su -c "echo $$; exec screenrecord ..."`, so the first stdout line is its pid and we can
 * kill exactly that process. [close] always kills it (SIGINT, then SIGKILL) and `--time-limit` is a last-resort net.
 */
class VideoStreamer private constructor(private val proc: Process, private val pid: Int, val width: Int, val height: Int) : Closeable {
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val backlog = AtomicInteger()
    @Volatile var overflow = false; private set
    @Volatile var ended = false; private set
    val startedAt = SystemClock.elapsedRealtime()
    private var first: ByteArray? = null
    private var pump: Thread? = null

    /** Next chunk of H.264 bytes, or null after [waitMs] with nothing new. */
    fun poll(waitMs: Long): ByteArray? {
        val c = queue.poll(waitMs, TimeUnit.MILLISECONDS) ?: return null
        backlog.addAndGet(-c.size)
        return c
    }

    private fun startPump(inp: InputStream, head: ByteArray) {
        pump = Thread {
            val buf = ByteArray(32768)
            val acc = ByteArrayOutputStream()
            acc.write(head)
            try {
                while (true) {
                    if (inp.available() == 0 && acc.size() > 0) {
                        Thread.sleep(2)
                        if (inp.available() == 0) { emit(acc.toByteArray()); acc.reset() }
                    }
                    val n = inp.read(buf, 0, buf.size)
                    if (n < 0) break
                    acc.write(buf, 0, n)
                }
            } catch (e: Exception) { /* closed */ }
            if (acc.size() > 0) emit(acc.toByteArray())
            ended = true
        }.apply { name = "ws-video-pump"; isDaemon = true; start() }
    }

    private fun emit(c: ByteArray) {
        if (backlog.addAndGet(c.size) > MAX_BACKLOG) overflow = true
        queue.add(c)
    }

    override fun close() {
        runCatching { proc.outputStream.close() }
        // Kill the exact recorder (root-owned, so through su), wait until it is gone.
        Root.exec("kill -2 $pid 2>/dev/null; i=0; while [ \$i -lt 10 ] && [ -d /proc/$pid ]; do sleep 0.05; i=\$((i+1)); done; kill -9 $pid 2>/dev/null; true")
        runCatching { proc.destroy() }
        pump?.let { runCatching { it.join(500) } }
        Log.i(TAG, "recorder $pid stopped")
    }

    companion object {
        private const val TAG = "WS.Video"
        private const val MAX_BACKLOG = 100_000
        private const val FIRST_BYTES_MS = 3000L

        /** Size for [w]x[h] with the short side about [short] px, both dimensions multiples of 8. */
        fun sizeFor(w: Int, h: Int, short: Int): Pair<Int, Int> {
            val s = short.toFloat() / minOf(w, h)
            fun r(v: Int) = (((v * s) / 8f).toInt() * 8).coerceAtLeast(16)
            return if (w <= h) short.let { (it / 8 * 8) } to r(h) else r(w) to (short / 8 * 8)
        }

        /** Starts a recorder of about [w]x[h] (a size from [Viewfinder.recordSize]), trying smaller sizes if the encoder refuses; null if none works. */
        fun start(displayId: String, w: Int, h: Int): VideoStreamer? {
            for (f in floatArrayOf(1f, 0.75f, 0.53f)) {
                val ww = (((w * f) / 8f).toInt() * 8).coerceAtLeast(16)
                val hh = (((h * f) / 8f).toInt() * 8).coerceAtLeast(16)
                val v = tryStart(displayId, ww, hh)
                if (v != null) return v
                Log.w(TAG, "screenrecord ${ww}x$hh failed, trying smaller")
            }
            return null
        }

        private fun tryStart(displayId: String, w: Int, h: Int): VideoStreamer? {
            val cmd = "echo \$\$; exec screenrecord --display-id $displayId --size ${w}x$h --bit-rate ${Viewfinder.bitrate(w, h)} " +
                "--time-limit 180 --output-format=h264 - 2>/dev/null"
            val p = try { ProcessBuilder("su", "-c", cmd).redirectErrorStream(false).start() } catch (e: Exception) { return null }
            val inp = p.inputStream
            // First line: the pid.
            val sb = StringBuilder()
            var pid = -1
            try {
                while (true) {
                    val c = inp.read()
                    if (c < 0 || c == '\n'.code) break
                    sb.append(c.toChar())
                }
                pid = sb.toString().trim().toIntOrNull() ?: -1
            } catch (e: Exception) {}
            if (pid <= 0) { p.destroy(); return null }
            val v = VideoStreamer(p, pid, w, h)
            // Wait for the first bytes (SPS/PPS + keyframe): an unsupported size exits without any.
            val deadline = SystemClock.elapsedRealtime() + FIRST_BYTES_MS
            val head = ByteArray(32768)
            var n = 0
            try {
                while (SystemClock.elapsedRealtime() < deadline) {
                    if (inp.available() > 0) { n = inp.read(head); break }
                    if (!p.isAlive) break
                    Thread.sleep(10)
                }
            } catch (e: Exception) {}
            if (n <= 0) { v.close(); return null }
            Log.i(TAG, "screenrecord pid $pid ${w}x$h started, first $n B after ${SystemClock.elapsedRealtime() - v.startedAt} ms")
            v.startPump(inp, head.copyOf(n))
            return v
        }
    }
}

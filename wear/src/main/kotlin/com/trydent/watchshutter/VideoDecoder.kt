package com.trydent.watchshutter

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import android.view.Surface

/**
 * Decodes the phone's Annex-B H.264 stream straight onto a [Surface] with MediaCodec.
 *
 * [feed] gets the bytes of 'V' messages. They are split into NAL units, each queued as its own input buffer. A NAL
 * normally ends at the next start code, but the phone ends every message on a frame boundary, so the last NAL of a
 * message is treated as complete too (no waiting for the next frame to arrive). Output buffers are rendered the
 * moment they come out, ignoring timestamps, to keep latency minimal. The codec is created at the first SPS once
 * both the surface and the size ('M' message) are known; SPS/PPS go in as CODEC_CONFIG buffers.
 */
class VideoDecoder(
    private val onFrame: () -> Unit,
    private val onFail: (String) -> Unit,
) {
    private val lock = Object()
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var width = 0
    private var height = 0
    private var failed = false
    @Volatile private var gotFrame = false
    private var tail = ByteArray(1 shl 16)
    private var tailLen = 0
    private var haveSps = false
    private var lastSps: ByteArray? = null

    // stats
    @Volatile private var decoded = 0
    @Volatile private var latSumMs = 0L
    @Volatile private var inBytes = 0L
    private var statT = SystemClock.elapsedRealtime()

    fun setSurface(s: Surface?): Unit = synchronized(lock) {
        if (s == null) stopCodec()
        surface = s
    }

    /** New stream of this size is coming (phone started a recorder). */
    fun configure(w: Int, h: Int): Unit = synchronized(lock) {
        if (w != width || h != height) { stopCodec(); width = w; height = h }
        reset()
    }

    /** The phone restarted the recorder: drop partial data; the next keyframe resyncs. */
    fun reset(): Unit = synchronized(lock) {
        tailLen = 0; haveSps = false; gotFrame = false
        stopCodec()   // flush() races with the output thread; a fresh codec at the next SPS is cheap and safe
    }

    fun release(): Unit = synchronized(lock) { stopCodec(); surface = null }

    private fun stopCodec() {
        val c = codec ?: return
        codec = null
        runCatching { c.stop() }
        runCatching { c.release() }
    }

    fun feed(data: ByteArray): Unit = synchronized(lock) {
        if (failed) return@synchronized
        inBytes += data.size
        if (tailLen + data.size > tail.size) tail = tail.copyOf(maxOf(tail.size * 2, tailLen + data.size))
        System.arraycopy(data, 0, tail, tailLen, data.size); tailLen += data.size
        // Split at start codes; the last NAL is complete because the message ended on a frame boundary.
        var start = findStart(tail, 0, tailLen)
        if (start < 0) { tailLen = 0; return@synchronized }
        while (start >= 0) {
            val next = findStart(tail, start + 3, tailLen)
            val end = if (next < 0) tailLen else next
            nal(tail, start, end)
            if (failed) return@synchronized
            start = next
        }
        tailLen = 0
    }

    /** Index of the next 00 00 01 at or after [from], or -1. */
    private fun findStart(b: ByteArray, from: Int, to: Int): Int {
        var i = from
        while (i + 2 < to) {
            if (b[i + 2] > 1) { i += 3; continue }
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) return if (i > from && b[i - 1].toInt() == 0 && i - 1 >= 0) i - 1 else i
            i++
        }
        return -1
    }

    private fun nal(b: ByteArray, from: Int, to: Int) {
        var p = from
        while (p < to && b[p].toInt() == 0) p++   // skip the zeros of the start code
        p++                                        // the 01
        if (p >= to) return
        val type = b[p].toInt() and 0x1f
        if (type == 7) haveSps = true
        if (codec == null) {
            if (type != 7 || surface == null || width == 0) return
            try { startCodec() } catch (e: Exception) { fail("decoder: ${e.message}"); return }
        }
        if (!haveSps) return   // join only at a keyframe's SPS
        val c = codec ?: return
        try {
            val i = c.dequeueInputBuffer(100_000)
            if (i < 0) { Log.w(TAG, "no input buffer, dropping NAL type $type"); return }
            val buf = c.getInputBuffer(i)!!
            buf.clear(); buf.put(b, from, to - from)
            val flags = if (type == 7 || type == 8) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
            c.queueInputBuffer(i, 0, to - from, SystemClock.elapsedRealtimeNanos() / 1000, flags)
        } catch (e: Exception) { fail("decoder: ${e.message}") }
    }

    private fun startCodec() {
        val fmt = MediaFormat.createVideoFormat("video/avc", width, height).apply {
            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, 60)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 256 * 1024)
        }
        val c = MediaCodec.createDecoderByType("video/avc")
        try {
            c.configure(fmt, surface, null, 0)
            c.start()
        } catch (e: Exception) { runCatching { c.release() }; throw e }
        codec = c
        Log.i(TAG, "decoder ${c.name} ${width}x$height started")
        Thread({ drain(c) }, "ws-decode-out").apply { isDaemon = true; start() }
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val i = c.dequeueOutputBuffer(info, 20_000)
                if (i >= 0) {
                    val lat = (SystemClock.elapsedRealtimeNanos() / 1000 - info.presentationTimeUs) / 1000
                    c.releaseOutputBuffer(i, true)   // render now
                    decoded++; latSumMs += lat
                    if (!gotFrame) { gotFrame = true; onFrame() }
                }
                val now = SystemClock.elapsedRealtime()
                if (now - statT >= 2000) {
                    val n = decoded; val avg = if (n > 0) latSumMs / n else 0
                    Log.i(TAG, "decoded %.1f fps, in-to-render avg %d ms, %d KB/s".format(n * 1000.0 / (now - statT), avg, inBytes / 2 / 1024))
                    decoded = 0; latSumMs = 0; inBytes = 0; statT = now
                }
            }
        } catch (e: Exception) {
            // released/stopped, or a real error
            synchronized(lock) { if (codec === c) fail("decoder: ${e.message}") }
        }
    }

    private fun fail(why: String) {
        if (failed) return
        failed = true
        Log.w(TAG, why)
        stopCodec()
        onFail(why)
    }

    companion object { private const val TAG = "WS.Decode" }
}

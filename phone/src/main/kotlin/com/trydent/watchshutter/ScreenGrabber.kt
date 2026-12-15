package com.trydent.watchshutter

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Grabs the camera screen through ONE long-lived `su` shell: each frame is requested by writing a line, and the
 * shell runs `screencap -d <id>` (raw RGBA, ~200 ms at full res, no PNG encode). Because a frame is only requested
 * after the previous one was sent, frames can never queue up.
 *
 * The foldable has two panels; the one that is ON is the one the camera is showing on.
 */
class ScreenGrabber : Closeable {
    private val proc = ProcessBuilder("su").redirectErrorStream(false).start()
    private val cmd = proc.outputStream
    private val inp = DataInputStream(proc.inputStream.buffered(1 shl 16))
    private var raw = ByteArray(0)
    private var src: Bitmap? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    @Volatile var panel: Panel = activePanel()
    val displayId: String get() = panel.id

    /** A physical panel: SurfaceFlinger id and native size. */
    data class Panel(val id: String, val w: Int, val h: Int)

    /** Re-reads which panel is ON (fold/unfold changes it). */
    fun activePanel(): Panel {
        val dump = run("dumpsys display | grep DisplayDeviceInfo")
        val on = DEVICE_INFO.findAll(dump).filter { it.groupValues[4] == "ON" }
            .map { Panel(it.groupValues[1], it.groupValues[2].toInt(), it.groupValues[3].toInt()) }.toList()
        Log.i(TAG, "display ON: $on")
        return on.firstOrNull() ?: Panel(OUTER, 1080, 2520)
    }

    /**
     * One frame, scaled to [width] px wide, JPEG quality [quality]. [crop] (l,t,r,b as fractions of the screen, the
     * camera viewfinder) is cut out first; [cropRatio] then caps height/width (centre crop).
     */
    fun grab(width: Int, quality: Int, crop: FloatArray? = null, cropRatio: Float = 4f / 3f): ByteArray? {
        cmd.write("screencap -d $displayId\n".toByteArray()); cmd.flush()
        val h = ByteArray(16)
        inp.readFully(h)
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val w = b.int; val hh = b.int; val fmt = b.int
        if (w <= 0 || hh <= 0 || w > 8000 || hh > 8000 || fmt != 1) { Log.w(TAG, "bad header w=$w h=$hh fmt=$fmt"); return null }
        val n = w * hh * 4
        if (raw.size != n) raw = ByteArray(n)
        inp.readFully(raw)
        var bmp = src
        if (bmp == null || bmp.width != w || bmp.height != hh) { bmp?.recycle(); bmp = Bitmap.createBitmap(w, hh, Bitmap.Config.ARGB_8888); src = bmp }
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(raw))

        val area = if (crop != null) Rect(
            (crop[0] * w).toInt().coerceIn(0, w - 1), (crop[1] * hh).toInt().coerceIn(0, hh - 1),
            (crop[2] * w).toInt().coerceIn(1, w), (crop[3] * hh).toInt().coerceIn(1, hh),
        ).takeIf { it.width() >= 16 && it.height() >= 16 } else null
        val a = area ?: Rect(0, 0, w, hh)
        val cropH = minOf(a.height(), (a.width() * cropRatio).toInt())
        val top = a.top + (a.height() - cropH) / 2
        val src = Rect(a.left, top, a.right, top + cropH)
        val outW = minOf(width, a.width())
        val outH = (outW.toLong() * cropH / a.width()).toInt().coerceAtLeast(1)
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(bmp, src, Rect(0, 0, outW, outH), paint)
        val jpg = ByteArrayOutputStream(outW * outH / 8)
        out.compress(Bitmap.CompressFormat.JPEG, quality, jpg)
        out.recycle()
        return jpg.toByteArray()
    }

    /** True when the Moto camera is the resumed activity (the only case the preview is for). */
    fun cameraOpen(): Boolean = run("dumpsys activity activities | grep -m1 topResumedActivity").contains(CameraLauncher.CAMERA_PKG)

    /** Runs one command in the shell and returns its stdout up to the end marker. */
    private fun run(command: String): String {
        val marker = "__WS_END__"
        cmd.write("$command; echo $marker\n".toByteArray()); cmd.flush()
        val sb = StringBuilder()
        while (true) {
            val line = readLine() ?: break
            if (line == marker) break
            sb.appendLine(line)
        }
        return sb.toString()
    }

    private fun readLine(): String? {
        val sb = StringBuilder()
        while (true) {
            val c = inp.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString()
            sb.append(c.toChar())
        }
    }

    override fun close() {
        runCatching { cmd.write("exit\n".toByteArray()); cmd.flush() }
        runCatching { proc.destroy() }
        src?.recycle(); src = null
    }

    companion object {
        private const val TAG = "WS.Grab"
        private const val OUTER = "4630947043778501780"
        private val DEVICE_INFO = Regex("""DisplayDeviceInfo\{.*?uniqueId="local:(\d+)", (\d+) x (\d+),.*?, state (\w+),""")
    }
}

package com.trydent.watchshutter

import java.util.Locale

/**
 * Where the camera draws its viewfinder, in pixels of the display (dw x dh) the camera window is on, as reported by
 * Moto Camera Tweaks. screenrecord cannot crop, so the recorder's size is chosen so this rectangle comes out about
 * [TARGET_SHORT] px on its short side, and the watch crops to it ([cropText], normalised 0..1 of the recorded frame).
 */
data class Viewfinder(val l: Int, val t: Int, val r: Int, val b: Int, val dw: Int, val dh: Int) {
    val w get() = r - l
    val h get() = b - t

    /** Sane rectangle inside the display (a little slack for rounding). */
    fun valid() = dw > 0 && dh > 0 && w >= 64 && h >= 64 && l >= -2 && t >= -2 && r <= dw + 2 && b <= dh + 2

    /** True when the rectangle was measured on the display with the size of the panel being recorded (either orientation). */
    fun fitsPanel(pw: Int, ph: Int) = (dw == pw && dh == ph) || (dw == ph && dh == pw)

    fun cropText(): String = String.format(
        Locale.US, "%.4f,%.4f,%.4f,%.4f",
        (l.coerceAtLeast(0).toFloat() / dw), (t.coerceAtLeast(0).toFloat() / dh), (r.coerceAtMost(dw).toFloat() / dw), (b.coerceAtMost(dh).toFloat() / dh),
    )

    /** l,t,r,b as fractions of the frame. */
    fun norm(): FloatArray = cropText().split(',').map { it.toFloat() }.toFloatArray()

    companion object {
        const val FULL = "0.0000,0.0000,1.0000,1.0000"
        const val TARGET_SHORT = 380
        const val MIN_SHORT = 300
        const val MAX_SHORT = 520
        const val MAX_LONG = 1280

        /** "left,top,right,bottom,displayW,displayH". */
        fun parse(s: String?): Viewfinder? {
            val p = s?.trim()?.split(',')?.map { it.trim().toIntOrNull() ?: return null } ?: return null
            if (p.size < 6) return null
            return Viewfinder(p[0], p[1], p[2], p[3], p[4], p[5]).takeIf { it.valid() }
        }

        private fun r8(v: Float) = ((v / 8f).toInt() * 8).coerceAtLeast(16)

        /** Record size for a dw x dh display: the viewfinder's short side ~[TARGET_SHORT] px (never upscaled), long side <= [MAX_LONG]. Without a rectangle: the whole display, short side 360. */
        fun recordSize(dw: Int, dh: Int, vf: Viewfinder?): Pair<Int, Int> {
            if (vf == null) return VideoStreamer.sizeFor(dw, dh, 360)
            val s = minOf(TARGET_SHORT.toFloat() / minOf(vf.w, vf.h), MAX_LONG.toFloat() / maxOf(dw, dh), 1f)
            return r8(dw * s) to r8(dh * s)
        }

        /** Bit rate for a frame of this size: 400 kbit/s at ~360x800, growing with sqrt(pixels), capped for the Bluetooth link (~65 KB/s). */
        fun bitrate(w: Int, h: Int): Int = (400_000 * Math.sqrt(w.toDouble() * h / (360.0 * 800.0))).toInt().coerceIn(300_000, 520_000)

        /** Short side of the viewfinder in a [recW]x[recH] recording of the display. */
        fun apparentShort(vf: Viewfinder, recW: Int, recH: Int): Float = minOf(vf.w * recW.toFloat() / vf.dw, vf.h * recH.toFloat() / vf.dh)

        /** A new recorder size is only worth a restart when the viewfinder drifted out of the comfortable range and a better size exists. */
        fun needsRestart(planned: Pair<Int, Int>, dw: Int, dh: Int, vf: Viewfinder): Boolean {
            val a = apparentShort(vf, planned.first, planned.second)
            return (a < MIN_SHORT || a > MAX_SHORT) && recordSize(dw, dh, vf) != planned
        }
    }
}

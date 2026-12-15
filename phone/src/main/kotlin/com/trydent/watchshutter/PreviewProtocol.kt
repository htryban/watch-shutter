package com.trydent.watchshutter

import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Frames on the preview channel: one type byte, a 4-byte big-endian length, the payload.
 *  'S' start: text "remaining-ms" until the shutter fires (watch starts its countdown)
 *  'N' the Moto camera is not the open app: no frames right now (empty payload)
 *  'F' viewfinder frame (JPEG)       'P' review photo (JPEG)
 *  'E' end: text "photo" | "video" | "nophoto" | "cancelled" | "timeout"
 */
object PreviewProtocol {
    const val CHANNEL_PATH = "/shutter/preview"
    const val PATH_CANCEL = "/shutter/cancel"
    const val PATH_STOP = "/shutter/stop"
    /** Open the camera with no timer and stream it so the user can frame the shot. */
    const val PATH_LIVE = "/shutter/live"
    /** Fire the timed capture into the running live session (payload: an encoded ShutterRequest). */
    const val PATH_FIRE = "/shutter/fire"

    const val START = 'S'.code
    const val FRAME = 'F'.code
    const val PHOTO = 'P'.code
    const val NO_CAMERA = 'N'.code
    const val END = 'E'.code

    fun write(out: DataOutputStream, type: Int, payload: ByteArray) {
        out.writeByte(type)
        out.writeInt(payload.size)
        out.write(payload)
        out.flush()
    }

    /** Returns null at end of stream. */
    fun read(inp: DataInputStream): Pair<Int, ByteArray>? {
        val t = inp.read()
        if (t < 0) return null
        val n = inp.readInt()
        require(n in 0..8_000_000) { "bad frame length $n" }
        return t to ByteArray(n).also { inp.readFully(it) }
    }
}

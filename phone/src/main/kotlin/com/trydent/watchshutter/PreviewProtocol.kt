package com.trydent.watchshutter

import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Frames on the preview channel: one type byte, a 4-byte big-endian length, the payload.
 *  'S' start: text "remaining-ms" until the shutter fires (watch starts its countdown)
 *  'N' the Moto camera is not the open app: no frames right now (empty payload)
 *  'F' viewfinder frame (JPEG)       'P' review photo (JPEG)
 *  'M' video mode: text "WxH", an H.264 stream of that size follows in 'V' messages
 *  'V' chunk of Annex-B H.264 (ends where the encoder paused, i.e. on a frame boundary)
 *  'R' the H.264 stream restarts (SPS/PPS + keyframe follow): drop partial data, flush the decoder
 *  'C' crop: text "l,t,r,b", the part (0..1 of the frame) that shows the camera viewfinder; applies to the H.264 frame
 *      ('0,0,1,1' for JPEG frames, which the phone has already cropped)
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

    /** Watch -> phone: "front" | "back", switches the running camera's lens. */
    /** Watch -> phone: "front" or "back", plus ",video" for video mode; switches the open camera. */
    const val PATH_FACING = "/shutter/facing"
    /** Watch -> phone: payload "get" or 0..3 (off, on, auto, torch). Phone answers on PATH_FLASH_RESULT with the current value or "na". */
    const val PATH_FLASH = "/shutter/flash"
    const val PATH_FLASH_RESULT = "/shutter/flash/result"
    /** Watch -> phone: payload "get" or a zoom value (e.g. "2.0"). Phone answers on PATH_ZOOM_RESULT with "current;min;max;preset,preset,..." or "na". */
    const val PATH_ZOOM = "/shutter/zoom"
    const val PATH_ZOOM_RESULT = "/shutter/zoom/result"
    /** Watch -> phone: the watch cannot decode the H.264 stream; send JPEG frames instead. */
    const val PATH_NOVIDEO = "/shutter/novideo"

    const val START = 'S'.code
    const val FRAME = 'F'.code
    const val PHOTO = 'P'.code
    const val NO_CAMERA = 'N'.code
    const val END = 'E'.code
    const val MODE = 'M'.code
    const val VIDEO = 'V'.code
    const val RESET = 'R'.code
    const val CROP = 'C'.code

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

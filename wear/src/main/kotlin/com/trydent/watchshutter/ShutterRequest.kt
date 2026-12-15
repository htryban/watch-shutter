package com.trydent.watchshutter

/** Same wire format as the phone app: "delay;facing;mode", e.g. "3;back;photo". */
data class ShutterRequest(val delaySeconds: Int, val front: Boolean, val video: Boolean) {
    fun encode(): ByteArray = "$delaySeconds;${if (front) "front" else "back"};${if (video) "video" else "photo"}".toByteArray()

    companion object {
        const val PATH = "/shutter"
        const val PATH_RESULT = "/shutter/result"
        const val CAPABILITY = "trydent_watch_shutter_phone"
    }
}

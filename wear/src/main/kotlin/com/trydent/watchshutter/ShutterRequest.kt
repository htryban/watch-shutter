package com.trydent.watchshutter

/** Same wire format as the phone app: "delay;facing;mode[;preview]", e.g. "3;back;photo;preview". */
data class ShutterRequest(val delaySeconds: Int, val front: Boolean, val video: Boolean, val preview: Boolean = false) {
    fun encode(): ByteArray = "$delaySeconds;${if (front) "front" else "back"};${if (video) "video" else "photo"}${if (preview) ";preview" else ""}".toByteArray()

    companion object {
        const val PATH = "/shutter"
        const val PATH_RESULT = "/shutter/result"
        const val CAPABILITY = "trydent_watch_shutter_phone"
    }
}

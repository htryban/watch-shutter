package com.trydent.watchshutter

/** Wire format, plain text so both apps stay trivially compatible: "delay;facing;mode", e.g. "3;back;photo". */
data class ShutterRequest(val delaySeconds: Int, val front: Boolean, val video: Boolean) {
    fun encode(): ByteArray = "$delaySeconds;${if (front) "front" else "back"};${if (video) "video" else "photo"}".toByteArray()

    companion object {
        const val PATH = "/shutter"
        const val PATH_RESULT = "/shutter/result"

        fun decode(data: ByteArray): ShutterRequest? {
            val p = String(data).split(';')
            val d = p.getOrNull(0)?.toIntOrNull() ?: return null
            // The Moto camera accepts 1..30 s.
            return ShutterRequest(d.coerceIn(1, 30), p.getOrNull(1) == "front", p.getOrNull(2) == "video")
        }
    }
}

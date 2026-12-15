package com.trydent.watchshutter

import java.io.IOException

/** One-shot root commands (the frame loop has its own long-lived shell in [ScreenGrabber]). */
object Root {
    fun exec(cmd: String): String = try {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        out
    } catch (e: IOException) { "" }

    fun cat(path: String): ByteArray? = try {
        val p = ProcessBuilder("su", "-c", "cat '$path'").redirectErrorStream(false).start()
        val b = p.inputStream.readBytes()
        p.waitFor()
        b.takeIf { it.isNotEmpty() }
    } catch (e: IOException) { null }
}

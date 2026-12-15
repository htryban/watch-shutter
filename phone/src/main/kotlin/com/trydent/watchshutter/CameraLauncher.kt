package com.trydent.watchshutter

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent

/** Starts the Moto camera with its built-in countdown (through root: see [launch]). */
object CameraLauncher {
    const val CAMERA_PKG = "com.motorola.camera5"

    sealed interface Result {
        data object Started : Result
        data class Failed(val why: String) : Result
    }

    fun buildIntent(ctx: Context, r: ShutterRequest): Intent {
        val locked = (ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
        val action = when {
            r.video -> "motorola.camera.intent.action.VIDEO_CAPTURE"
            // The secure variant is the one that works over the lock screen.
            locked -> "motorola.camera.intent.action.IMAGE_CAPTURE_SECURE"
            else -> "motorola.camera.intent.action.IMAGE_CAPTURE"
        }
        return Intent(action).apply {
            setClassName(CAMERA_PKG, "com.motorola.camera.LaunchAction")
            putExtra("android.intent.extra.TIMER_DURATION_SECONDS", r.delaySeconds)
            putExtra("com.google.assistant.extra.TIMER_DURATION_SECONDS", r.delaySeconds)
            if (r.front) {
                // Both spellings are read by Moto's CaptureIntent.isUseFrontCamera().
                putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
                putExtra("com.google.assistant.extra.USE_FRONT_CAMERA", true)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * LaunchAction requires com.motorola.camera.permission.CONTROL_CAMERA (signature|privileged), so an ordinary app
     * can't start it at all (SecurityException), whatever background-start exemption it holds. Root's `am start` is allowed
     * (and isn't subject to background-start limits), so that is the real route; the user grants root once.
     */
    fun launch(ctx: Context, r: ShutterRequest): Result {
        val intent = buildIntent(ctx.applicationContext, r)
        return startAsRoot(intent)
    }

    /** Opens the camera normally (no timer), for framing before the shot. */
    fun openForFraming(): Result {
        val out = Root.exec("monkey -p $CAMERA_PKG -c android.intent.category.LAUNCHER 1")
        return if (out.contains("Events injected: 1")) Result.Started else Result.Failed(out.lineSequence().lastOrNull { it.isNotBlank() } ?: "camera did not open")
    }

    private fun startAsRoot(intent: Intent): Result {
        val cmd = buildString {
            append("am start --user 0 -n ").append(intent.component!!.flattenToShortString())
            append(" -a ").append(intent.action)
            intent.extras?.let { b ->
                for (k in b.keySet()) when (val v = b.get(k)) {
                    is Int -> append(" --ei ").append(k).append(' ').append(v)
                    is Boolean -> append(" --ez ").append(k).append(' ').append(v)
                }
            }
        }
        return try {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            val code = p.waitFor()
            when {
                code != 0 && out.contains("permission denied", true) -> Result.Failed("root not granted to Watch Shutter")
                code != 0 || out.contains("Error") || out.contains("Exception") -> Result.Failed(out.lineSequence().lastOrNull { it.isNotBlank() } ?: "am start failed ($code)")
                else -> Result.Started
            }
        } catch (e: java.io.IOException) {
            Result.Failed("no root (su not found)")
        }
    }

    /** True when `su` works for this app (KernelSU grant). Blocks: call off the main thread. */
    fun rootGranted(): Boolean = runCatching {
        ProcessBuilder("su", "-c", "id -u").start().run { inputStream.bufferedReader().readText().trim() == "0" && waitFor() == 0 }
    }.getOrDefault(false)

}

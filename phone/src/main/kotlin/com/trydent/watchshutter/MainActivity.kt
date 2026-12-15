package com.trydent.watchshutter

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.gms.wearable.Wearable

/** Status + one-time setup. Plain views: it's a status screen, not worth a UI toolkit. */
class MainActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 3, pad, pad)
        }
        status = TextView(this).apply { textSize = 16f }
        root.addView(status)
        fun button(text: String, onClick: () -> Unit) =
            root.addView(Button(this).apply { this.text = text; setOnClickListener { onClick() } })
        button("Test: 3 s photo") {
            Thread { val r = CameraLauncher.launch(this, ShutterRequest(3, front = false, video = false)); runOnUiThread { status.append("\nTest: $r") } }.start()
        }
        button("Test: 3 s photo + preview to files") {
            val dir = java.io.File(getExternalFilesDir(null), "preview-test").apply { deleteRecursively() }
            Thread {
                val req = ShutterRequest(3, front = false, video = false, preview = true)
                val r = CameraLauncher.launch(this, req)
                if (r is CameraLauncher.Result.Started) PreviewSession.startToDir(applicationContext, dir, req)
                runOnUiThread { status.append("\nTest: $r (frames in $dir)") }
            }.start()
        }
        button("Test: open camera + live preview to files") {
            val dir = java.io.File(getExternalFilesDir(null), "live-test").apply { deleteRecursively() }
            Thread {
                val r = CameraLauncher.openForFraming()
                if (r is CameraLauncher.Result.Started) PreviewSession.startToDir(applicationContext, dir, null)
                runOnUiThread { status.append("\nLive: $r") }
            }.start()
        }
        button("Test: fire 3 s into live session") {
            val ok = PreviewSession.fire(ShutterRequest(3, front = false, video = false, preview = true))
            status.append("\nFire: $ok")
        }
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val cam = packageManager.getLaunchIntentForPackage(CameraLauncher.CAMERA_PKG) != null
        status.text = buildString {
            appendLine("Moto camera: ${if (cam) "found" else "NOT found"}")
            appendLine("Root: checking...")
            appendLine("Watches: checking...")
        }
        Thread {
            val root = CameraLauncher.rootGranted()
            runOnUiThread { status.text = status.text.toString().replace("Root: checking...", "Root: " + if (root) "granted" else "NOT granted (grant it in KernelSU)") }
        }.start()
        Wearable.getNodeClient(this).connectedNodes.addOnSuccessListener { nodes ->
            val names = nodes.joinToString { it.displayName }.ifEmpty { "none connected" }
            status.text = status.text.toString().replace("checking...", names)
        }
    }
}

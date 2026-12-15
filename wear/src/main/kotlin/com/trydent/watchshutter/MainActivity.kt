package com.trydent.watchshutter

import android.content.Context
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Two modes. With a "delay" extra (from the tile) it sends immediately, shows the result and closes.
 * Otherwise it is the full UI: delay stepper/presets, camera, photo/video.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val quick = intent.getIntExtra("delay", 0)
        val live = intent.getBooleanExtra("live", false)
        setContent {
            MaterialTheme {
                AppScaffold {
                    var screen by remember {
                        mutableStateOf<Screen>(when {
                            live -> Screen.Preview(PreviewStart.Live(Prefs.front(this@MainActivity), Prefs.video(this@MainActivity)))
                            quick > 0 && Prefs.preview(this@MainActivity) -> Screen.Preview(PreviewStart.Timed(ShutterRequest(quick, Prefs.front(this@MainActivity), Prefs.video(this@MainActivity))))
                            quick > 0 -> Screen.Quick(quick)
                            else -> Screen.Controls
                        })
                    }
                    var run by remember { mutableIntStateOf(0) }
                    // Back to the menu if we were opened as a menu, otherwise leave.
                    val home = if (quick > 0 || live) null else Screen.Controls
                    when (val sc = screen) {
                        is Screen.Quick -> QuickSend(sc.seconds, onDone = { finish() })
                        Screen.Controls -> Controls(onPreview = { screen = it })
                        is Screen.Preview -> key(run) {
                            PreviewScreen(sc.start, onDone = { if (home != null) screen = home else finish() }, onAgain = { run++ })
                        }
                    }
                }
            }
        }
    }
}

private sealed interface Screen {
    data class Quick(val seconds: Int) : Screen
    data object Controls : Screen
    data class Preview(val start: PreviewStart) : Screen
}

internal fun buzz(ctx: Context, ok: Boolean) {
    val v = (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
    v.vibrate(
        if (ok) VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE)
        else VibrationEffect.createWaveform(longArrayOf(0, 80, 60, 80, 60, 80), -1)
    )
}

private fun message(o: PhoneLink.Outcome) = when (o) {
    PhoneLink.Outcome.Ok -> "Sent"
    is PhoneLink.Outcome.Notified -> "Tap the notification on your phone (${o.why})"
    is PhoneLink.Outcome.Error -> o.why
}

@Composable
private fun QuickSend(seconds: Int, onDone: () -> Unit) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("Sending...") }
    LaunchedEffect(Unit) {
        val req = ShutterRequest(seconds, Prefs.front(ctx), Prefs.video(ctx))
        val o = PhoneLink.send(ctx, req)
        buzz(ctx, o is PhoneLink.Outcome.Ok)
        text = message(o)
        delay(if (o is PhoneLink.Outcome.Ok) 1200 else 3500)
        onDone()
    }
    Box(Modifier.fillMaxSize().padding16(), contentAlignment = Alignment.Center) {
        Text(text, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
    }
}

private fun Modifier.padding16() = this.then(Modifier.padding(16.dp))

@Composable
private fun Controls(onPreview: (Screen) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var seconds by remember { mutableIntStateOf(Prefs.delay(ctx)) }
    var front by remember { mutableStateOf(Prefs.front(ctx)) }
    var video by remember { mutableStateOf(Prefs.video(ctx)) }
    var preview by remember { mutableStateOf(Prefs.preview(ctx)) }
    var status by remember { mutableStateOf("") }
    val state = rememberScalingLazyListState()

    ScreenScaffold(state) {
        ScalingLazyColumn(
            state = state,
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item { Text("$seconds s", style = MaterialTheme.typography.displaySmall) }
            item {
                androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton({ seconds = (seconds - 1).coerceAtLeast(1) }) { Text("-") }
                    FilledTonalButton({ seconds = (seconds + 1).coerceAtMost(30) }) { Text("+") }
                }
            }
            item {
                androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (p in listOf(3, 10, 20)) FilledTonalButton({ seconds = p }) { Text("$p") }
                }
            }
            item { FilledTonalButton({ front = !front; Prefs.setFront(ctx, front) }, Modifier.fillMaxWidth()) { Text(if (front) "Front camera" else "Back camera") } }
            item { FilledTonalButton({ video = !video; Prefs.setVideo(ctx, video) }, Modifier.fillMaxWidth()) { Text(if (video) "Video" else "Photo") } }
            item { FilledTonalButton({ preview = !preview; Prefs.setPreview(ctx, preview) }, Modifier.fillMaxWidth()) { Text(if (preview) "Preview: on" else "Preview: off") } }
            item { FilledTonalButton({ onPreview(Screen.Preview(PreviewStart.Live(front, video))) }, Modifier.fillMaxWidth()) { Text("Frame the shot") } }
            item {
                Button({
                    Prefs.setDelay(ctx, seconds)
                    if (preview) { onPreview(Screen.Preview(PreviewStart.Timed(ShutterRequest(seconds, front, video)))); return@Button }
                    status = "Sending..."
                    scope.launch {
                        val o = PhoneLink.send(ctx, ShutterRequest(seconds, front, video))
                        buzz(ctx, o is PhoneLink.Outcome.Ok)
                        status = message(o)
                    }
                }, Modifier.fillMaxWidth()) { Text("Start") }
            }
            if (status.isNotEmpty()) item { Text(status, textAlign = TextAlign.Center) }
        }
    }
}

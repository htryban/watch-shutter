<img src="docs/icon.png" width="128" alt="Watch Shutter icon">

# Watch Shutter

Use a Pixel Watch (Wear OS) as a timed remote for the stock **Motorola camera** app. Google's own
watch "Camera" app only works with the Pixel Camera, so on a Motorola phone it does nothing. This
project sends a message from the watch to the phone, and the phone starts the Moto camera's own
countdown:

    am start -n com.motorola.camera5/com.motorola.camera.LaunchAction \
      -a motorola.camera.intent.action.IMAGE_CAPTURE --ei android.intent.extra.TIMER_DURATION_SECONDS 3

## What is in it

- `phone/`: receives `/shutter` messages (`WearableListenerService`), starts the Moto camera
  (photo or video, back or front camera, 1 to 30 s, the `_SECURE` action when the screen is locked)
  and answers the watch with `ok`, `notified:<why>` or `error:<why>`. A small status screen guides the setup.
- `wear/`: a Tile (3 s, 10 s, Back/Front, More...) and an app (custom delay with - / +, presets,
  camera, photo/video). It finds the phone through a capability declared in the phone app
  (`res/values/wear.xml`), vibrates on success and shows an error if the phone is unreachable.

Both modules use the application ID `com.trydent.watchshutter` and the same signing key, which the
Data Layer requires.

### Live preview and photo review

With "Preview: on" (the default, in the watch app) the watch shows what the phone camera sees:

- Tapping 3 s / 10 s on the tile opens a full-screen viewfinder with the countdown over it and a Cancel button
  (Cancel presses Back on the phone's camera, only while it is counting down, which aborts the countdown. The
  session then carries on as live framing, so the watch returns to the viewfinder with the 3 s / 10 s buttons
  instead of closing).
- "Preview" on the tile, or "Frame the shot" in the app, opens the Moto camera without a timer and streams it, so you
  can frame yourself first; then press 3 s or 10 s on the watch to start the countdown.
- Scroll down from the viewfinder (swipe or rotate the crown) for the controls page: flash (Off / Auto / On /
  Torch), front/back camera, photo/video, a custom delay with presets and a Start button, and "Preview: on/off".
  Camera swaps apply to the running camera at once (`am start ... STILL_IMAGE_PREVIEW --ez
  android.intent.extra.USE_FRONT_CAMERA`, which switches lenses without taking a picture); the same action opens the
  camera for framing on the chosen lens.
- Flash needs the Moto Camera Tweaks LSPosed module: the phone sends the broadcast
  `com.trydent.cameratweaks.FLASH` (`--ei value 0..3`, or none to read) to `com.motorola.camera5` and the watch
  shows the value the camera reports back; without the module or with the camera closed it shows "needs Camera Tweaks".
- The controls page also has a zoom stepper (- / "Zoom 2x" / +) that steps through the zoom pill's presets (.5, 1x, 2, 3, 6 on
  the razr fold). The phone sends `com.trydent.cameratweaks.ZOOM` (`--ef value N`, or none to read) through root and the watch
  shows the zoom the camera reports back (about 0.7 s later); this also needs Moto Camera Tweaks ("Zoom: ?" without it).
- A few seconds after the shot the watch shows the new photo (about 450 px) with Done and Again. Video shots skip
  the review. With "Preview: off" the old send-and-close path is used.

How it works: the viewfinder is a hardware H.264 stream. The phone runs `screenrecord --display-id <id> --size WxH
--bit-rate 400000 --output-format=h264 -` as root (Annex-B on stdout, no mp4) and forwards the bytes as 'V' messages on a
Wear `ChannelClient` stream. Cropping to the viewfinder: the phone asks Moto Camera Tweaks where the camera draws its viewfinder (`VIEWFINDER`
broadcast when the stream starts, then pushed `VIEWFINDER_CHANGED` broadcasts when it moves: tenting/"Quick review", folding,
rotation, photo/video aspect). screenrecord cannot crop, so the recorder is sized so the viewfinder comes out about 380 px on
its short side (never upscaled, long side at most 1280, both sides multiples of 8): e.g. the Quick review right half on the
inner panel (viewfinder 1116x1489 of 2232x2484) records 760x848. The bit rate grows with the frame size, 400 kbit/s at ~360x800
up to 520 kbit/s (about 65 KB/s). The rectangle goes to the watch as a 'C' message (l,t,r,b as 0..1 of the frame) after
every 'M'; the watch cuts that part out and the four zoom levels apply to it, not to the whole screen. A moved rectangle
only sends a new 'C'; the recorder restarts (RESET + new 'M') only when the viewfinder drifts below 300 or above 520 px
and a better size exists (at most every 1.5 s). The JPEG fallback crops on the phone and sends 'C' 0,0,1,1. Without the
module (or if it doesn't answer) the whole panel is streamed as before: short side 360 px (360x840 outer, 360x400 inner);
if the encoder refuses a size, 75 % and then 53 % of it are tried.
The watch parses the NAL units and feeds them to a `MediaCodec` ("video/avc", low-latency flag) that renders to a
`TextureView`, scaled to one of three zoom levels (fill the round screen, medium, the whole phone screen, or the whole phone screen inside the circle; tap the preview to switch, remembered); output buffers are rendered immediately, ignoring timestamps.
Measured on the watch: 20-40+ decoded fps (screenrecord only emits frames when the picture changes), about 10-20 ms
from receiving a frame to rendering it, 40-70 KB/s over Bluetooth. The recorder is started as
`su -c "echo $$; exec screenrecord ..."` so the app knows its pid and kills exactly that process (SIGINT, then SIGKILL)
on every exit path: session end, cancel-to-framing keeps it running, channel break, camera leaving the front, fold
change. `--time-limit 180` is a last-resort safety net, and the recorder is restarted if it ends by itself.
Backpressure: a pump thread queues what screenrecord writes; if more than 100 KB is waiting (the channel fell behind)
the recorder is restarted, so the stream resumes with SPS/PPS and a fresh keyframe ('R' message tells the watch to drop
partial data and recreate the decoder). Data is therefore only ever dropped at a keyframe boundary.
Fallback: if screenrecord will not start (or dies three times within 1.5 s), or the watch cannot configure/run the
decoder (it posts `/shutter/novideo`), the phone switches to the old path: root `screencap -d <id>` (raw RGBA) through a
long-lived shell, cropped to 4:3, 320 px JPEG frames, about 4 fps, stepping down to 128 px when sends are slow.
Of the foldable's two panels the one whose `dumpsys display` state is ON is captured, and that is re-checked about
once a second so folding/unfolding moves the recorder to the other panel. Frames are only sent while `com.motorola.camera5` is the resumed activity;
otherwise the watch shows "Camera not open on the phone". With [Moto Camera Tweaks](https://github.com/htryban/moto-camera-tweaks) installed the camera reports when it pauses, so the stream stops before another app is shown; without it the phone checks twice a second. Streaming stops when the shot fires, the watch screen closes,
Cancel is pressed, or after 30 s (120 s when only framing). A foreground-service notification keeps the app from being
frozen meanwhile. The photo is found by polling DCIM/Camera (including the camera's `.pending-*` files) for a file newer
than the request.

### Starting the camera from the background

The Moto camera's timed-capture entry point (`com.motorola.camera.LaunchAction`) requires
`com.motorola.camera.permission.CONTROL_CAMERA`, a `signature|privileged` permission, so an ordinary app
can't start it. The phone app therefore runs `am start` through `su`. That needs a rooted phone (grant
Watch Shutter root once in KernelSU or Magisk), and it also avoids Android's limits on starting
activities from the background.

## Install

Download both APKs from the [latest release](https://github.com/htryban/watch-shutter/releases/latest): `WatchShutter-phone` for the
phone and `WatchShutter-watch` for the watch.

Phone (main user only):

    adb push WatchShutter-phone-v1.0.0.apk /data/local/tmp/ws.apk
    pm install --user 0 /data/local/tmp/ws.apk

Watch (Developer options > Wireless debugging, pair, then):

    adb -s <watch-ip:port> install WatchShutter-watch-v1.0.0.apk

Then grant Watch Shutter root in your root manager, open it once on the phone (it should show
"Root: granted"), and add the "Shutter" tile on the watch. The watch and phone apps must be signed
with the same key.

## Build

Gradle 9.x, Android SDK 37 and `keystore.properties` (see the file for the keys). On an arm64 phone
`gradle.properties` points at Debian's `aapt2`, like the Trydent Files project.

    gradle :phone:assembleDebug :wear:assembleDebug

## License

Copyright (C) 2026 Henry Tryban

Watch Shutter is free software: you can redistribute it and/or modify it under the terms of the
[GNU General Public License, version 3](LICENSE). Anyone who shares this app or a version of it
must share its full source under the same license.

**Additional permission under GNU GPL version 3 section 7:** if you modify this program, or any
covered work, by linking or combining it with Google Play services (or a modified version of that
library), containing parts covered by the terms of the Android Software Development Kit License,
the licensors of this program grant you additional permission to convey the resulting work.

### Name and icon

The license covers the code, not the Watch Shutter name or its icon. Use them only to refer to
this app or in unmodified builds of it. If you publish a modified version, give it a different
name, icon and application ID so it isn't mistaken for this app.

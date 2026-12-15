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
- A few seconds after the shot the watch shows the new photo (about 450 px) with Done and Again. Video shots skip
  the review. With "Preview: off" the old send-and-close path is used.

How it works: the phone keeps one root shell and runs `screencap -d <id>` (raw RGBA, about 130-200 ms a frame) on request,
crops it to at most 4:3 around the centre, scales it to 320 px wide and sends JPEG (quality 60) frames over a Wear
`ChannelClient` stream, about 4 fps. A frame is only requested after the previous one was sent, so nothing queues;
if sends get slow (Bluetooth) the width and quality step down to 128 px. Of the foldable's two panels the one whose
`dumpsys display` state is ON is captured. Frames are only sent while `com.motorola.camera5` is the resumed activity;
otherwise the watch shows "Camera not open on the phone". Streaming stops when the shot fires, the watch screen closes,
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

Phone (main user only):

    adb push phone/build/outputs/apk/debug/phone-debug.apk /data/local/tmp/ws.apk
    pm install --user 0 /data/local/tmp/ws.apk

Watch (Developer options > Wireless debugging, pair, then):

    adb -s <watch-ip:port> install wear/build/outputs/apk/debug/wear-debug.apk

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

### Name

The license covers the code, not the Watch Shutter name. If you publish a modified version, give it
a different name and application ID so it isn't mistaken for this app.

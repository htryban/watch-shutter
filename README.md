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

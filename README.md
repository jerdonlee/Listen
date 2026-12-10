# Listen

Listen is a compact Android recorder and library for Android 12 and later. For incoming cellular calls, enable **Phone state** in Recording setup. Answer the call and tap **Record call** in Listen's notification. That tap opens Listen and starts the microphone recorder. The recording notification offers pause, resume, and stop. Listen stops recording and clears the call notification when the call ends. Recordings live in `Recordings/Listen/YYYY/MM/DD/App/Caller.m4a`. The library supports playback volume, renaming, import, and Android sharing.

Android reserves direct call audio for privileged system apps. Listen uses the microphone, and both voices may be audible on speakerphone when Android allows microphone access. Optional automatic recording attempts microphone capture on detected calls. Battery optimization settings can help keep call detection running. Recordings from a device’s built-in call recorder can also be imported.

## Install and update

Download [Listen.apk](https://github.com/jerdonlee/Listen/releases/latest/download/Listen.apk) and open it with Android’s installer. In Listen, use **Settings → Check for updates**. Listen verifies the signed release manifest and the APK before handing an update to Android’s installer.

## Build

Use JDK 17, Android SDK 36 and Build Tools 36.0.0. On Windows, run `.\build.ps1` in PowerShell 7 to build and lint a debug APK. The package and checksum are written under `Application`.

The maintainer’s `.\build.ps1 -Release` also signs the APK and emits `Listen.apk`, `listen-update.json`, `listen-update.sig`, and `SHA256.txt`. Signing material lives in the maintainer’s Windows user profile. The repository contains the update verification public key. Publish the files together on a GitHub release tagged `v<versionName>`, with a version code higher than the previous release.

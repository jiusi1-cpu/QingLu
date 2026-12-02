<div align="center">
  <img src="docs/icon.png" alt="QingLu" width="112" height="112">
  <h1>QingLu</h1>
  <p><strong>A quiet screen recorder for the moments worth keeping.</strong></p>
  <p>
    <strong>~276 KiB APK · No third-party runtime SDKs · No internet permission</strong><br>
    <strong>Android 7.0–17 · Liquid-glass motion · Translucent floating timer</strong>
  </p>
  <p>
    <img alt="Android 7.0–17" src="https://img.shields.io/badge/Android-7.0%E2%80%9317-18864B?logo=android&amp;logoColor=white">
    <img alt="Zero Dependencies" src="https://img.shields.io/badge/Zero%20Dependencies-Android%20API-525B73">
    <img alt="No Internet Permission" src="https://img.shields.io/badge/No%20Internet%20Permission-Offline-5066BF">
    <a href="LICENSE"><img alt="MIT license" src="https://img.shields.io/badge/License-MIT-9172E6"></a>
    <a href="https://github.com/jiusi1-cpu/QingLu/releases/latest"><img alt="Latest Release" src="https://img.shields.io/github/v/release/jiusi1-cpu/QingLu?label=Latest%20Release"></a>
  </p>
  <p>
    <a href="https://github.com/jiusi1-cpu/QingLu/releases/latest/download/QingLu.apk"><strong>Download APK</strong></a> ·
    <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.silkrec.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fjiusi1-cpu%2FQingLu%22%2C%22author%22%3A%22jiusi1-cpu%22%2C%22name%22%3A%22QingLu%22%7D">Track with Obtainium</a> ·
    <a href="README_ZH.md">简体中文</a>
  </p>
</div>

QingLu is a small, offline Android screen recorder for phones and tablets. Start a recording from the edge of the screen, mark the moments you want to find later, and keep the result on your device.

## Features

- **Liquid-glass interface.** A calm aurora backdrop and compact controls in portrait and landscape.
- **About 276 KiB in the signed 1.2 build.** Native Android views and media APIs, with zero third-party runtime SDKs.
- **Fully offline.** The app has no Internet permission, ads, analytics, or account requirement.
- **1080p / 1440p / Native.** New profiles default to 1080p. The main screen also offers 60, 90, and 120 FPS presets and 15, 25, and 40 Mbps. QingLu can try hardware H.264 and smaller or slower profiles when the requested encoder rejects its settings.
- **Floating timer.** The edge-docked capsule updates once per second during recording. Tap once to reveal Stop, then tap again within three seconds to end the recording.
- **Find highlights quickly.** Mark moments during recording and get a timestamp text file alongside your recording or in Downloads, depending on the storage provider.

[What's new in 1.2](docs/releases/v1.2.0.md) · [Performance and memory sampling](docs/benchmark.md)

## In action

| Phone · portrait | Tablet · landscape | Floating timer in a game |
| --- | --- | --- |
| Phone capture pending | Tablet capture pending | Gameplay GIF pending |

<!-- Replace each placeholder cell once its capture is in the repository. Use this row when all three files are present.
| ![QingLu in portrait on a phone](docs/screenshots/home_phone.png) | ![QingLu in landscape on a tablet](docs/screenshots/home_tablet.png) | ![Floating timer during gameplay](docs/screenshots/floating_timer.gif) |
-->

## Download and updates

Download `QingLu.apk` from the latest release. The matching `QingLu.apk.sha256` is listed with the release assets. [Download APK](https://github.com/jiusi1-cpu/QingLu/releases/latest/download/QingLu.apk) · [GitHub Releases](https://github.com/jiusi1-cpu/QingLu/releases)

On a device with Obtainium, open the tracking link and confirm the import. You can also paste `https://github.com/jiusi1-cpu/QingLu` into **Add app**. [Add QingLu to Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.silkrec.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fjiusi1-cpu%2FQingLu%22%2C%22author%22%3A%22jiusi1-cpu%22%2C%22name%22%3A%22QingLu%22%7D) · [Get Obtainium](https://github.com/ImranR98/Obtainium/releases/latest)

With both release files in the same directory, verify the APK using `sha256sum -c QingLu.apk.sha256`. On Windows, compare `Get-FileHash .\QingLu.apk -Algorithm SHA256` with the digest in the checksum file.

## Device and permission notes

- The intended range is **Android 7.0–17 (API 24–37)**. The release builds against API 36. Available resolution, bitrate and frame rates depend on the device, encoder and screen content. [Compatibility checklist](docs/android-compatibility.md)
- Android asks for screen-capture consent when you start. It can end the session through its own controls. Protected windows may be blank in the recording. [Android MediaProjection](https://developer.android.com/media/grow/media-projection)
- **Device audio** needs Android 10 or later, audio permission and a source app that allows playback capture. Android 7–9 offers microphone or silent recording. [Android audio capture](https://developer.android.com/media/platform/av-capture)
- **Floating controls** are optional and ask for permission to draw over other apps. A full-display capture can include the capsule.
- **11 interface languages.** Android 13+ offers an app-language selector in system settings. On Android 7–12 the interface follows the device language. [Android app languages](https://developer.android.com/guide/topics/resources/app-languages)

## Build from source

Use JDK 17, Android SDK Platform 36 and Build Tools 35.0.0. Set `ANDROID_HOME` or let Android Studio create the local SDK configuration.

```sh
bash ./gradlew :app:assembleDebug :app:lintDebug
```

On Windows, run `.\gradlew.bat :app:assembleDebug :app:lintDebug`. The debug APK is in `app/build/outputs/apk/debug/`.

This command builds an unsigned release APK for store verification.

```sh
bash ./gradlew :app:assembleRelease -PqingluUnsignedRelease=true
```

The APK is in `app/build/outputs/apk/release/`. Store descriptions, screenshots, and per-version changelogs live in [Fastlane metadata](fastlane/metadata/android).

## Publish a signed release

Add the four repository secrets under **Settings → Secrets and variables → Actions**.

| Secret | Value |
| --- | --- |
| `LITEREC_RELEASE_KEYSTORE_BASE64` | A single-line Base64 encoding of the release keystore file |
| `LITEREC_RELEASE_STORE_PASSWORD` | Keystore password |
| `LITEREC_RELEASE_KEY_ALIAS` | Signing key alias |
| `LITEREC_RELEASE_KEY_PASSWORD` | Signing key password |

For updates to existing installations of `com.silkrec.app`, use the existing QingLu signing key and increment `versionCode` for each later release. The optional repository variable `QINGLU_SIGNER_SHA256` lets CI compare the signer with the existing APK. Read the fingerprint with `apksigner verify --print-certs QingLu.apk`.

After configuring the signing secrets and pushing the source to GitHub, push a version tag.

```sh
git tag -a v1.0.0 -m "QingLu 1.0"
git push origin v1.0.0
```

The [release workflow](.github/workflows/release.yml) checks the project, signs and verifies the APK, and attaches the APK and its SHA-256 file to a GitHub Release.

## License and credits

QingLu is released under the [MIT License](LICENSE). Thank you to geethut-stack and the [LiteRec](https://github.com/geethut-stack/LiteRec) project for the original recorder. See [NOTICE](NOTICE) for attribution. Record and share content you have permission to capture.

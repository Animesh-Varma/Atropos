# ATROPOS
**Open-source continuous rolling-buffer camera for Android**

> **Status: planned v1.0.0, unreleased.**
>
> `dev` carries the feature set below: capability-gated camera controls, permission onboarding,
> CI and release workflows, Save All merging, and export-time audio/video alignment. There is no
> `v1.0.0` tag and no signed release APK yet. Read [Known Issues](#known-issues) before relying on it.

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-green.svg?style=flat-square)](https://github.com/Animesh-Varma/Atropos/blob/master/LICENSE)

Atropos records continuously into a rolling buffer, keeps the last few minutes, and lets you cut a
clip out of that buffer and save it. It is built for the case where something happens and you did not
press record in time.

---

## What is on dev for the planned v1.0.0

- **Capability-gated camera controls.** Resolution, frame rate, 10-bit HDR, and OIS are enabled from
  the selected camera's `CameraCharacteristics` instead of being offered blindly. Unsupported options
  stay visible and greyed out, with the reason where it matters.
- **Quality × fps × HDR tuple validation, learned at runtime.** Some devices support 4K, 60fps, and
  10-bit HDR individually but not together. Invalid tuples are disabled, the selection is clamped, and
  if a permissive advertisement is rejected at bind time the app records that tuple for the session
  and falls back to the last configuration that worked.
- **Frame-rate request policy.** An fps option means "at least this rate": the app requests an
  advertised range that contains it and lets the camera choose within that range. Exact `(fps,fps)` is
  preferred when advertised. With 10-bit HDR on, fps above the device's HDR ceiling is disabled and the
  selection is clamped to the ceiling, with a one-shot message when that happens.
- **No keyframe-free freeze.** A recording that produces no video keyframe inside a bounded window is
  aborted, the tuple is marked unsupported for the session, and the app restores the last good
  configuration instead of showing a running timer over a frozen feed.
- **Scrollable camera settings.** The settings dialog is height-constrained and scrollable, so fps and
  OIS stay reachable in landscape as well as portrait.
- **Permission onboarding.** First run explains camera (required) and microphone (optional), a denial
  state says what is blocked and links to system settings, and returning to the app re-checks
  permissions without a relaunch. Denying the microphone records silent video and the UI says so.
- **Save All merges the buffer.** The action probes each chunk's first video and audio sample,
  clips the item at the later track's start so the exported file opens with both tracks together
  (export-time `ClippingConfiguration`, no remux, no temp file, no second capture pass), subtracts
  real overlap from capture-time chunk offsets, validates the output duration, and keeps the
  sources on failure. On the Pixel 9, three chunks produced one 502.4s h264+AAC file with
  15,059 frames.
- **Audio/video start alignment fixed at export.** CameraX anchors both tracks to the earliest
  sample, so audio led video by about 190-225ms and source chunks reported video starts at 0.2259s
  and 0.1876s. Exports now clip at the later track's start, so a merged file, a single-chunk export,
  and an editor clip all open with both tracks within one AAC frame (≤21ms measured). The capture
  path no longer remuxes anything.
- **CI and release workflows.** GitHub Actions builds and runs unit tests on `dev`, and a second job
  runs the instrumentation suite on an API 33 emulator. A `v*` tag produces a release with an APK,
  `SHA256SUMS`, and notes from a template. Versions come from the tag, not from hand-edited fields.
  Signing is used only when the signing secrets exist; otherwise the artifact is unsigned and the
  notes say so. The CI jobs run green; the release workflow has not been executed.

---

## How the buffer works

Atropos records in sequential 3-minute chunks. It keeps a 9-minute internal buffer (three chunks) and
exposes a 6-minute editing window, so deleting the oldest chunk never punches a hole in the timeline.
The pill at the top of the screen shows session time against available buffer, for example
`07:27 | 06:00`.

Chunk rotation is cheap: with alignment done at export, the gap between consecutive chunk files is
0.85-1.2s measured on a Realme 7 (it was ~7.8s when each chunk was remuxed at finalize). The
remainder is CameraX stop/finalize/start, not app code.

Stopping or taking a snapshot can open the editor, which maps the buffer onto an ExoPlayer timeline
for trimming.

---

## Build

Requirements:

- JDK 21
- Android SDK 36 (`compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`)
- A device or emulator running Android 8.0 or newer

Point Gradle at the SDK (Android Studio writes this for you):

```properties
# local.properties
sdk.dir=/path/to/Android/sdk
```

Build the debug APK:

```bash
./gradlew assembleDebug
# app/build/outputs/apk/debug/app-debug.apk
```

Build a release APK locally (unsigned unless signing variables are set):

```bash
./gradlew assembleRelease
```

## Tests

Unit tests:

```bash
./gradlew testDebugUnitTest
```

Instrumentation tests run on a connected device or emulator. On `dev` these include the merge,
real-recorder, and retention suites for Save All, the chunk-alignment suite (capture gap, merged,
single-chunk, and editor starts), and the camera-settings Compose test.

```bash
./gradlew connectedDebugAndroidTest
```

If more than one device is attached, select one:

```bash
ANDROID_SERIAL=emulator-5554 ./gradlew connectedDebugAndroidTest
```

The release tag parser has a small self-test used by CI:

```bash
bash scripts/release-version-test.sh
```

---

## Releases and distribution

There is **no signed release yet**, and no `v1.0.0` tag exists. The CI jobs (build, unit tests,
emulator instrumentation) run green on GitHub Actions; the release tag workflow has not been
executed. Version fields on `dev` fall back to
`1.0.0-dev1` / `10051` for local dev builds; the release workflow derives both from a tag. Signing needs four
repository secrets (`KEYSTORE_BASE64`, `KEY_ALIAS`, `STORE_PASSWORD`, `KEY_PASSWORD`). Without them the
workflow builds `app-release-unsigned.apk`, attaches it, and states in the notes that it is unsigned.
No keystore or password is stored in this repository, and no signature is faked.

A `v<major>.<minor>.<patch>` tag drives the release. `versionName` is the tag without `v`;
`versionCode` is `major * 10000 + minor * 100 + patch`, so `v1.2.3` becomes `1.2.3` / `10203`. Releases
are marked **pre-release** until Atropos is actually distributed somewhere. There is no Play Store,
F-Droid, or IzzyOnDroid listing.

---

## Known Issues

- **Capability-rich combinations are emulator-verified only.** 4K + 60fps + 10-bit HDR tuple
  behaviour, exact frame-rate acceptance, and per-device tuple rejection were exercised on Android
  emulators. The Pixel 9 run covers the HDR-30 path; there is no wider physical matrix.
- **Physical coverage is two devices.** A Pixel 9 (Android 16) and a Realme 7 (Android 12), plus
  Android 13 and Android 16 emulators. No other hardware has been tested.
- **Frame rate is a floor, not a promise.** A selected fps requests an advertised range that contains
  it; the camera may deliver a different rate inside that range. The UI does not claim an exact rate.
- **10-bit HDR is capped at 30fps on the Pixel 9.** With HDR on, 60fps is disabled and 30fps is
  selected; preview renders. Other devices may have different HDR limits.
- **Save All re-encodes when any clip is trimmed.** Clipped items fail the transmux attempt with a
  muxer error and fall back to a re-encode, so a full-buffer Save All re-encodes the whole file. The
  cost at 4K is unmeasured.
- **Save All verification is narrow.** The merge path is instrumentation-tested on an API 33
  emulator; the last full-buffer Pixel 9 run (3 chunks, 502.4s, h264+AAC, 15,059 frames) predates
  export-time clipping. It is not a device matrix.
- **OIS is not universal.** Optical stabilization is disabled and explained on lenses that do not
  advertise it. Several test profiles report no OIS at all.
- **Permission onboarding is device-verified on one phone.** Pixel 9: deny camera, open settings,
  grant, return, and the preview recovers without a relaunch. There is no lifecycle or instrumented
  test for resume-recheck.
- **No release has ever been cut.** The build, unit, and emulator-instrumentation jobs run green in
  GitHub Actions; the tag-driven release job, artifact upload, and release publication are
  unexercised until a tag exists.
- **No v1.0.0 tag, no keystore, no signed release.** The release path is unsigned until signing secrets are set.
- **Barebones UI.** The interface is functional but unfinished: the launcher icon is done, the in-app screens have had no visual polish pass.
- **Hardcoded buffer.** The 6-minute editing window and 9-minute internal buffer are fixed; there is no
  setting to change chunk size, buffer length, or storage limits.
- **No store distribution.** Nothing is available on Play Store, F-Droid, or IzzyOnDroid.

---

## Roadmap

- Physical-device verification matrix beyond the Pixel 9 and Realme 7.
- Signed releases once a keystore is available; then a stable, non-pre-release build.
- Configurable buffer limits and chunk sizes.
- Slow-motion capture with a high-frame-rate buffer.
- Higher-fidelity HDR and stabilization reporting per lens.

---

## Technical stack

- **Language:** Kotlin
- **UI:** Jetpack Compose (Material 3)
- **Camera:** CameraX with Camera2Interop, `CameraCharacteristics` capability probing
- **Playback:** Media3 ExoPlayer
- **Processing:** Media3 Transformer for trimming and Save All merging
- **Architecture:** MVVM with a single `AtroposUiState` state machine

---

## License

GPL v3. See [LICENSE](LICENSE).

---

## Verified on hardware

What was actually run, on which build, and what it proved. Anything not listed here is covered by
tests and emulators only.

| Device | Android | Checked | Build |
|---|---|---|---|
| Pixel 9 | 16 | preview renders; HDR clamps to 30fps with 60fps disabled; permission denial, route to settings, and return without relaunch | current |
| Pixel 9 | 16 | Save All over a full 3-chunk buffer: one file, 502.4s, 15,059 frames, zero decode errors | **before** export-time clipping |
| Realme 7 | 12 | landscape settings and scrolling; recording on API 31; chunk starts aligned (video 0.000) | current |
| Realme 7 | 12 | chunk rotation gap 1.2s and 0.85s across two rotations, max main-thread stall 269ms | current |

Two limits worth stating plainly:

- **Save All's merged output was last measured on the Pixel before the alignment moved to
  export-time clipping.** The merge path has changed since; it is covered by emulator runs and
  instrumentation, not by a fresh hardware measurement.
- **The one-time HDR clamp notice** is covered by tests; no screenshot of it was captured on hardware.
- **Capability-rich combinations** (4K with 60fps and 10-bit HDR) are not exposed by any device in
  the test set, so they are test- and emulator-verified only.



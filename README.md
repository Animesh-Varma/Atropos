# ATROPOS
**Open-source continuous rolling-buffer camera for Android**

> [!NOTE]  
> **v1.0.0**
> 
> Atropos is now at its first stable release. The rolling-buffer pipeline, editor, and Save All are working, and signed release APKs are published on GitHub. Please review the [Known Issues](#known-issues) before use.
>
> **Development Lifecycle:** Development follows a standard Gitflow workflow. Features land on the `dev` branch and merge into `master`.

[![Version](https://img.shields.io/badge/Version-v1.0.0-blue?style=flat-square&logo=android)](https://github.com/Animesh-Varma/Atropos/releases)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-green.svg?style=flat-square)](https://github.com/Animesh-Varma/Atropos/blob/master/LICENSE)

In Greek mythology, Atropos is the Fate who cuts the thread of time!

Atropos is a continuous recording app designed to act like a personal dashcam for everyday use. Once started, it records video continuously, saving it into a rolling buffer. When the buffer is full, the oldest footage is seamlessly overwritten by the newest! You never miss a moment, and you never fill up your phone's storage with gigabytes of dead footage! 

When something interesting happens, simply stop the recording, cut your desired clip from the buffer, and save it!

---

## Downloads

*Note: Atropos is not yet available on any distribution stores (Google Play, F-Droid, IzzyOnDroid). Signed release APKs are available via GitHub Releases.*

<div align="left">
  <a href="https://github.com/Animesh-Varma/Atropos/releases">
    <img alt="Get it on GitHub" src="https://raw.githubusercontent.com/Kunzisoft/Github-badge/main/get-it-on-github.png" height="85">
  </a>
</div>

---

<h3 align="center">Contents</h2>

<p align="center">
  <a href="#features">Features</a> •
  <a href="#how-it-works">How It Works</a> •
  <a href="#screenshots">Screenshots</a> •
  <a href="#known-issues">Known Issues</a>
  <br>
  <a href="#roadmap">Roadmap</a> •
  <a href="#technical-stack">Tech Stack</a> •
  <a href="#build-instructions">Build</a> •
  <a href="#contact">Contact</a>
</p>

---

## Features

- **Gapless Rolling Buffer:** Records continuously in sequential chunks. The app quietly deletes older segments as new ones are created, ensuring you only ever keep the last few minutes of action.
- **Eco-Mode:** Video recording is a battery-heavy task. After a minute of inactivity the preview is covered by a black overlay, so an OLED screen draws almost nothing while the camera keeps recording.
- **Built-in Editor & Cutter:** Scrub through your recent buffer using a custom ExoPlayer-powered multi-slider. Isolate the exact moment you want to keep, and export it instantly.
- **Save All:** Merges the entire buffer into a single file through the same export pipeline the editor uses, instead of leaving raw chunks in your gallery.
- **Advanced Camera Controls:** Native hardware OIS, 10-bit HDR, and target frame rate and resolution, enabled only where the device reports support. Combinations that do not work together are disabled or clamped rather than crashing.
- **Material 3 Interface:** Features a sleek side-drawer for quick toggles (torch, dynamic mic mute, rule-of-thirds grid), pinch-to-zoom with a fading pill overlay, and tap-to-focus with auto-exposure reset.

---

## How It Works

### **The Buffer Logic**
To provide a perfectly seamless editing experience, Atropos records slightly more footage than it actually shows you. 

Internally, the app maintains a **9-minute hardware buffer** (broken into three precise 3-minute chunks). However, the UI strictly clamps your preview and editing timeline to a **6-minute window**. 

This "virtual cropping" ensures that even when the background engine is aggressively deleting an old chunk and spinning up a new one, your editing timeline remains completely gapless and stable. The pill at the top of the UI displays your current session time versus the available buffer size (e.g., `07:27 | 06:00`).

### **Video Exporting**
Atropos utilizes `media3-transformer` for lossless, rapid multi-chunk stitching. When you select a specific cut in the Editor, the app seamlessly stitches the underlying 3-minute chunks together and trims them down to your exact bounds before exporting to your Gallery. Save All runs the whole buffer through the same pipeline.

### **Audio and Video**
CameraX starts the audio track slightly before the first video frame, so a chunk can begin out of step. Exports trim each chunk at the later of the two streams to line them up without re-encoding at capture time.

---

## Screenshots

<details open>
<summary><b>Click here to view App Screenshots</b></summary>
<br>

<div align="center">

| Main UI & Controls | Hardware Settings | Eco-Mode (Power Saving) | Built-In Video Cutter |
|:---:|:---:|:---:|:---:|
| <img src="assets/02_main_ui.png" alt="Main UI" width="200"> | <img src="assets/03_settings.png" alt="Settings" width="200"> | <img src="assets/05_eco_mode.png" alt="Eco Mode" width="200"> | <img src="assets/08_editor.png" alt="Editor" width="200"> |
| Live preview featuring Material 3 side-drawer, grid, and recording controls. | Dynamic rebinding for Resolution, FPS, 10-bit HDR, and native OIS. | Turns the screen black after 1 minute to save battery while recording. | Map the global timeline across ExoPlayer playlists to seamlessly scrub and cut. |

</div>

</details>

---

## Known Issues

- **Hardware Coverage:** Developed and tested on a Pixel 9 and a Realme 7. Camera combinations neither device exposes, such as 4K at 60fps with 10-bit HDR, are covered by tests only.
- **Save All Re-encodes:** When a clip has to be trimmed, Save All re-encodes instead of transmuxing. Long 4K buffers have not been timed yet.
- **Hardcoded Buffer:** The 6-minute UI buffer (and 9-minute internal buffer) is currently hardcoded and cannot be adjusted by the user. 
- **Distribution:** Not yet available on Play Store, F-Droid, or IzzyOnDroid.

---

## Roadmap

Development is active. Major planned features include:

- **Configurable Settings:** Allow users to define their own buffer limits, chunk sizes, and storage constraints.
- **Slow-Motion Mode:** Implementing high-framerate buffer support.
- **Documentation:** A detailed docs tab within the app explaining the buffer logic and hardware configurations.
- **Store Listings:** Play Store and F-Droid once the release pipeline has settled.

---

## Technical Stack

- **Language:** Kotlin
- **UI:** Jetpack Compose (Material 3)
- **Camera Engine:** CameraX (with Camera2Interop for native hardware manipulation)
- **Media Playback:** Media3 ExoPlayer
- **Media Processing:** Media3 Transformer (for lossless stitching and trimming)
- **Architecture:** MVVM + UDF with State Machines (`AtroposUiState`)

---

## Build Instructions

Ensure you have the latest Android Studio and JDK 17+.

```bash
git clone https://github.com/Animesh-Varma/Atropos.git
cd Atropos
./gradlew assembleDebug
```

---

## Contact

**Note:** I am a high school student building this project in my spare time. My foray into Android development and advanced media pipelines is an ongoing learning process, so contributors, pull requests, and general advice are always more than welcome!

Email: `atropos@animeshvarma.dev`

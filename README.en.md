# ZenTV

[简体中文](README.md) | English

[![Release](https://img.shields.io/github/v/release/27Aaron/ZenTV?color=FF4D4F&label=Release)](https://github.com/27Aaron/ZenTV/releases)
[![Platform](https://img.shields.io/badge/Android-5.0%2B%20(TV%20%26%20Phone)-3DDC84)](https://github.com/27Aaron/ZenTV/releases)
[![License](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

A lightweight live TV player for Android TV and Android phones. No sign-in required, low memory footprint, fast channel zapping, and tuned to run smoothly even on older TV boxes.

## Screenshots

| Android TV · Channel Drawer & Live Preview | Android TV · Right 7-Day Schedule |
| :---: | :---: |
| ![Android TV Channel Drawer](docs/screenshots/tv-drawer.webp) | ![Android TV Right 7-Day Schedule](docs/screenshots/tv-guide.webp) |
| **Android TV · Catchup Replay & Seeking** | **Android TV · Settings** |
| ![Android TV Catchup Replay & Seeking](docs/screenshots/tv-catchup.webp) | ![Android TV Settings](docs/screenshots/tv-settings.webp) |
| **Phone · Fullscreen Player & Controls** | **Phone · Channel Drawer & Favorites** |
| ![Phone Fullscreen Player & Controls](docs/screenshots/phone-player.webp) | ![Phone Channel Drawer & Favorites](docs/screenshots/phone-drawer.webp) |

## Features

- **53 Free Live Channels**: Grouped into CCTV and Satellite TV (a **Favorites** tab automatically appears on the far left once you star any channel), launching directly into your last-watched channel (CCTV1 on first start).
- **Symmetrical Side Panels & Live Preview**: Left panel for channel zapping and settings; right panel for the current channel's 7-day program guide. The two panels are mutually exclusive and smoothly shrink the live video and overlay into a mirrored preview on the opposite side.
- **Built-in Live EPG & Snapshots**: Real-time program guide for every channel with current show, live progress bar, next show preview, midnight-crossing continuity, and live thumbnail snapshots in the channel wheel.
- **7-Day Catchup Replay & Seeking**: 38 channels support replaying past and currently airing shows from the start (DRM-encrypted and suspended-signal channels automatically disable replay controls with a clear message). Rewind and fast-forward smoothly via remote or tap/drag on the phone progress bar (with instant in-window `seekTo`), keep a persistent translucent aired segment and white broadcast-head tick for ongoing shows in replay, and return to live at the live edge or with `Back`.
- **Fast Zapping & Long-Session Reliability**: Prefetches stream URLs and warms connections when pausing on a channel during browsing, switches seamlessly without black flashes, silently renews stream tokens before expiry, and automatically falls back from faulty decoders or reconnects when the network returns.
- **Playback & Device Settings**: Quality selector (1080P → 720P → 540P), decoder mode (Auto / Hardware / Software), aspect ratio (Fit / Stretch / Fill), persistent top-right clock, and optional **Auto-start on boot** on Android TV.
- **Silent In-App Updates**: Checks GitHub Releases quietly in the background without interrupting playback. Update from **Settings → App Update** with automatic ABI variant matching plus SHA-256 and signature verification before handing off to the system installer.
- **Phone Gestures & Picture-in-Picture**: Landscape gestures for brightness and volume, tap-to-toggle overlay, double-tap aspect ratio cycling, interactive swipe gestures for both side panels, and native **Picture-in-Picture** (Android 8.0+).

## Controls

### Android TV Remote

| Context | Key | Action |
| --- | --- | --- |
| Switch Channel | `Up` / `Down`, `CH +/-` | Switch to previous/next channel (**hold** for rapid zapping) |
| Left Channel Drawer | `OK` / `Menu` | Open left channel drawer (`Back` / `Menu` closes) |
| Inside Channel Drawer | `Up` / `Down`, `Left` / `Right`, **long-press** `OK` | Scroll to zap; switch tabs without changing the current channel; **long-press OK** to favorite/unfavorite |
| Right Schedule Panel | `Right` (when live), **double-press** `Right` (when idle in replay), or `Guide` | Open the current channel's 7-day schedule (`Back` / `Menu` / `Guide` or **double-press** `Left` inside the panel closes) |
| Inside Schedule Panel | `Up` / `Down`, `Left` / `Right`, **double-press** `Left`, `OK` | Pick a show (highlighted cursor clearly separated from the playing row); single `Left` / `Right` **jump by day** aligned to the day header (skipping unplayable days); **quick double-press `Left`** closes back to video; `OK` closes the panel and replays from the start |
| Replay & Seeking | `Left` in fullscreen; `Left` / `Right` during replay | `Left` when live lands at `-1 min` replay; during replay, tap `Left` / `Right` for ±10s or hold for smooth duration-capped acceleration (quick double-press `Right` from idle replay opens the Schedule panel); auto-commits 1.4s after release or `OK` immediately, `Back` cancels |
| Return to Live | `Back` during replay | Jump back to live (fast-forwarding to the live edge or choosing **Back to Live** right below the on-air show in Schedule also returns to live) |
| Program Overlay | `Info` | Toggle fullscreen program info and progress bar |
| Exit App | Press `Back` twice within 2s | Exit app (`Back` first closes an open panel or exits replay) |

> **Settings** is the last tab in the left drawer (Quality, Decoder, Aspect Ratio, Clock, TV Auto-start, App Update). Focus starts on the **Settings** tab — press `Down` to enter options. The first `OK` applies and saves; pressing `OK` again on the active option closes the drawer (**App Update** executes directly on `OK`).

### Phone Touch (Landscape)

| Context | Gesture / Tap | Action |
| --- | --- | --- |
| Controls & Progress | **Tap** fullscreen | Toggle program overlay and progress bar (opens channel drawer directly while loading or disconnected) |
| Left Channel Drawer | **Swipe right**, or tap top-left `☰ Channel` | Pull out the channel drawer; scroll with inertia, tap to switch, tap the star to favorite; tap the quality badge to jump straight to Settings |
| Right Schedule Panel | **Swipe left from right half**, or tap `● Replay` badge | Pull out the 7-day schedule (leaving a right-edge guard for system Back); tap any show to replay while keeping the panel open for further browsing |
| Close Panels | Reverse swipe on panel / tap opposite video / `Back` | Swipe left on the channel drawer or swipe right on the schedule panel; video and overlay smoothly return fullscreen |
| Replay & Back to Live | Tap/drag progress bar / tap **Back to Live** | Tap or drag the progress bar in fullscreen (instant thumb & haptic feedback, applies on release); tap **Back to Live** in the bottom-right (or top-right of the Schedule panel when open), or press `Back` |
| Brightness & Volume | Vertical swipe on left / right half | Left half adjusts brightness; right half adjusts media volume (with top/bottom edge dead zones) |
| Aspect Ratio | **Double-tap** fullscreen | Cycle Fit / Fill / Stretch, or choose in Settings |
| PiP & Exit | Leave app / press `Back` twice within 2s | Automatically enters Picture-in-Picture during playback (Android 8.0+); double-press `Back` to exit |

## Installation & Updates

- Supports Android TV boxes and Android phones running Android 5.0+ (landscape by default).
- For the first install, download the latest APK from [Releases](https://github.com/27Aaron/ZenTV/releases): grab `universal` if unsure; choose `arm64-v8a` for 64-bit devices or `armeabi-v7a` for older 32-bit boxes (`SHA256SUMS.txt` is provided for verification).
- Future releases can be checked and installed directly from **Settings → App Update** inside the left drawer.

## More

- Changelog: [CHANGELOG.md](CHANGELOG.md)
- License: [GNU General Public License v3.0](LICENSE)

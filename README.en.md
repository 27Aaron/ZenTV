# ZenTV

[简体中文](README.md) | English

[![Release](https://img.shields.io/github/v/release/27Aaron/ZenTV?color=FF4D4F&label=Release)](https://github.com/27Aaron/ZenTV/releases)
[![Platform](https://img.shields.io/badge/Android-5.0%2B%20(TV%20%26%20Phone)-3DDC84)](https://github.com/27Aaron/ZenTV/releases)
[![License](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

A lightweight, minimalist live TV player for Android TV and Android phones. No sign-in required, fast channel zapping, and tuned to run smoothly even on older TV boxes.

## Screenshots

| Android TV · Channel Drawer & Live Preview | Android TV · Settings |
| :---: | :---: |
| ![Android TV Channel Drawer](docs/screenshots/tv-drawer.webp) | ![Android TV Settings](docs/screenshots/tv-settings.webp) |
| **Phone · Fullscreen Player & EPG Overlay** | **Phone · Channel Drawer & Favorites** |
| ![Phone Fullscreen Player](docs/screenshots/phone-player.webp) | ![Phone Channel Drawer](docs/screenshots/phone-drawer.webp) |

## Features

- **53 Free Live Channels**: Organized into CCTV and Satellite TV groups (a **Favorites** tab automatically appears on the far left once you star any channel). Launches straight into your last-watched channel (CCTV1 on first launch).
- **Built-in Live EPG & Snapshots**: Out-of-the-box real-time program guide for every channel — showing the current show, live progress bar, next program preview, midnight-crossing continuity, and live thumbnail snapshots in the channel list.
- **7-Day Catchup Replay & Seeking**: A dedicated right-hand **Schedule** panel lists the current channel's 7-day program lineup to replay past or currently airing shows from the start; rewind and fast-forward in fullscreen via remote or progress bar drag with instant release-to-play and automatic return to live.
- **Side-by-Side Live Preview**: Opening the left channel drawer or right schedule panel smoothly shrinks the live stream into a mirrored preview alongside the channel name, stream quality, and server-synced clock.
- **Playback Controls**: Quality selector (1080P → 720P → 540P), decoder mode (Auto / Hardware / Software), aspect ratio (Fit / Stretch / Fill), persistent top-right clock, and optional **Auto-start on boot** on Android TV.
- **Mobile-Tailored Gestures**: Vertical swipes on the left/right half for brightness and volume, double-tap to cycle aspect ratio, interactive swipe-to-open/close drawer, and native **Picture-in-Picture** (Android 8.0+).
- **Auto Recovery**: Automatic reconnect with backoff on stream drops and instant recovery when the network returns.

## Controls

| Action | Android TV Remote | Phone Touch (Landscape) |
| --- | --- | --- |
| Open / Close Channel Drawer (Left) | `OK` / `Menu` (`Back` also closes) | Swipe right or tap top-left `☰ Channel` (tap quality badge to jump to Settings) / Tap right video, swipe left, or `Back` |
| Open / Close Schedule Panel (Right) | `Right` when live (`Left` / `Right` inside panel to jump days; `Back` / `Menu` closes) | Swipe left from right half or tap `● Replay` badge / Swipe right on panel, tap left video, or `Back` |
| Switch Channel | `Up` / `Down`, `CH +/-` (hold for rapid zapping) | Scroll the wheel with inertia, tap a channel to switch |
| Switch Group | `Left` / `Right` inside drawer | Tap group tabs at the top |
| Favorite / Unfavorite | **Long-press** `OK` in channel list | Tap the star icon on the right of a channel row |
| Replay & Seeking | `Left` to rewind, `Right` during replay to fast-forward (auto-commits on pause and returns to live at the live edge); pick any show in the right **Schedule** panel | Drag the progress bar in fullscreen (applies on release); pick any show in the right **Schedule** panel |
| Return to Live | Press `Back` during replay (or top row in **Schedule**) | Tap **Back to Live** in the bottom-right or **Schedule** top row, or press `Back` |
| Program Overlay | `Info` in fullscreen | **Tap** fullscreen to toggle overlay and progress bar |
| Brightness / Volume | — | Swipe up/down on left half (brightness) or right half (volume) |
| Cycle Aspect Ratio | Select in Settings | **Double-tap** fullscreen, or select in Settings |
| Picture-in-Picture | — | Automatically enters PiP when leaving the app during playback (Android 8.0+) |
| Exit App | Press `Back` twice within 2s | Press `Back` twice within 2s |

The last tab in the left drawer is **Settings** (Quality, Decoder, Aspect Ratio, Clock, plus Auto-start on TV): in Settings on a remote, the first `OK` press applies and saves the option, and pressing `OK` again on the active option closes the drawer. The dedicated right-hand **Schedule** panel lists the current channel's 7-day replay lineup and is mutually exclusive with the left drawer.

## Installation

- Supports Android TV boxes and Android phones running Android 5.0+ (landscape by default).
- Download the latest APK from [Releases](https://github.com/27Aaron/ZenTV/releases): grab the `universal` APK if you're unsure; pick `arm64-v8a` for most 64-bit devices or `armeabi-v7a` for older 32-bit TV boxes (`SHA256SUMS.txt` is included for verification).

## More

- Changelog: [CHANGELOG.md](CHANGELOG.md)
- License: [MIT License](LICENSE)

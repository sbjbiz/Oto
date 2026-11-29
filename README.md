<div align="center">

<img src="desktopApp/packaging/icons/AppIcon.png" width="96" alt="Oto icon" />

# Oto

**A fast, responsive music app for Windows (x64) with a clean black design and high-quality audio. No account, no sign-in.**

[![Release](https://img.shields.io/github/v/release/sbjbiz/oto?label=release&style=flat-square&color=0a84ff)](https://github.com/sbjbiz/oto/releases/latest)
[![License](https://img.shields.io/badge/license-GPL--3.0-f28c28?style=flat-square)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Windows%20x64-6e6e73?style=flat-square)](https://github.com/sbjbiz/oto/releases/latest)

[Download](#download) · [Features](#features) · [Build](#build-locally-optional) · [Disclaimer](#disclaimer)

</div>

> [!IMPORTANT]
> Oto is not affiliated with, endorsed by, or connected to YouTube or Google in any way. Use it at your own discretion.

## Download

Get the latest build from **Releases → v1**:

- `Oto-setup-x64.exe` — installer (installs for your user only, no admin needed)
- `Oto-portable-x64.zip` — unzip and run `Oto.exe`, nothing to install

## Features

### Playback
- **Search, browse and play** music from the catalogue: Home, Explore, Search and artist / album pages.
- **Home that learns** — the same feed as the Android app (quick picks, new releases, moods), with stations built from what you play most at the top.
- **Convert to video** — switch the playing song to its official music video, kept in step with the audio, with a video quality picker (Auto, plus every quality the video really offers: 2K, 4K and 8K when your graphics card decodes them) and full screen.
- **Hi-Res lossless audio** — FLAC from addon sources you add yourself, with the standard catalogue as fallback.
- **Crossfade** between songs, adjustable 0–12 s.
- **Offline downloads** — save tracks with embedded metadata.
- **Local music library** — play audio files from your own folders.
- **Media keys and Windows media controls**, plus a tray icon with playback controls.

### Experience
- **Clean player** — artwork, controls and volume, with the current lyric line shown live under the title; the full lyrics and the queue open from their buttons.
- **Word-synced lyrics** from multiple providers, with translation.
- **Animated album canvas** — motion artwork on the player.
- **Dynamic, artwork-driven theming** on a premium black interface.
- **Windows-native window** — Windows-style title bar buttons, Mica/Acrylic options on Windows 11.
- **Built-in updates** — when a new version is out, a banner offers to install it over your copy, keeping your settings and library. The portable copy links to the download instead.

### Library
- **Playlists, liked songs and history** kept on your PC — no account needed.
- **Song info** — album, release date, views, likes and credits for any track.
- **Listening stats (Replay)** built from what you play.

### Controls & Tweaks
- **Audio quality ceiling** and source order you control.
- **Playback speed** and **skip silence**.
- **Equalizer** and an output device picker.
- **Stats for nerds** — codec, bit depth, sample rate and more on the player.

## Build locally (optional)

Needs JDK 21 on Windows:

```
gradlew.bat :desktopApp:packageExe
```

The installer lands in `desktopApp/build/compose/binaries/main/exe/`.

## Contributors

- [sbjbiz](https://github.com/sbjbiz) — creator and maintainer

## Disclaimer

Oto is not affiliated with, endorsed by, or connected to YouTube or Google in any way. Use it at your own discretion.

## License

GPL-3.0 — see `LICENSE`. This is a modified version of an upstream GPL-3.0 project (modified 2026).

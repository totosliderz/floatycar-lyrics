# Auto Lyrics

An Android Auto app that displays synced lyrics for the currently playing song, powered by [LRCLIB](https://lrclib.net/).

## Features

- **Synced lyrics on Android Auto** — shows the current lyric line with surrounding context, updated in real-time
- **Works with any music player** — Spotify, YouTube Music, Apple Music, Poweramp, etc.
- **Phone companion view** — see lyrics on your phone screen too
- **Automatic song detection** — picks up whatever is playing via media session APIs
- **Multi-strategy lyrics lookup** — tries exact match first, falls back to keyword search

## What's new in this fork (FloatyCar Lyrics)

This is a fork of [efrayim-dev/auto-lyrics](https://github.com/efrayim-dev/auto-lyrics) with these additions:

### Floating lyrics window
A window that floats over other apps (needs the *Display over other apps* permission). Turn it on with the button or switch on the main screen.

- **Drag** it anywhere and **resize** it with the ⇲ handle in the bottom-right corner. Position and size are remembered.
- **Several lyric lines at once.** The bigger the window, the more lines it shows around the current one. The current line is bold and in your chosen color, and the rest are dimmer. Unsynced lyrics show the whole text, which you scroll by hand.
- **Media controls** (previous / play-pause / next), which you can show or hide.
- **🎵 button**: opens Auto Lyrics.
- **Player button**: next to the 🎵 you see the icon of the app that is playing (Spotify, YouTube Music…). Tap it to open that app.

### Settings in their own window
Tap ✏ to open a small panel separate from the lyrics window. Changes apply **in real time** while the lyrics keep playing behind it. Close it with ✕ or by tapping outside it.

- Show or hide the song info and the media controls
- Font size
- Lyric color
- **Opacity slider** for the background (10%–100%)

### Android Auto: buttons from the music app
Extra buttons from the music app, such as Spotify's "Like", shuffle or repeat, are copied into the Android Auto lyrics screen so you can use them without leaving it.

### Android Auto: Full Lyrics screen
A second Android Auto app, **Full Lyrics**, draws its own full-screen lyrics view (declared as a navigation app to get a drawing surface: personal / sideloaded use only, needs Android Auto's *Unknown sources*). Big current line with the previous and next ones, album art, progress and small controls. **A− / A+** change the text size (remembered). Unsynced lyrics can be scrolled with a finger or the ▲ ▼ buttons.

### Lyrics sources and sync
- Synced lyrics from **SyncLRC** or **LRCLIB** are preferred. Without synced lyrics, plain lyrics come from SyncLRC, LRCLIB or, last, **lyrics.ovh**.
- **Unsynced lyrics are never guessed along the song**: the phone, the floating window and both Android Auto views show the whole text and you scroll it by hand.
- **One sync offset per song**, saved for that song and shared by the phone and Android Auto.
- Songs without lyrics are remembered for a day; without connection the app waits and searches again when the network returns.
- Lyrics are always shown in their original language (no translation).

## Architecture

```
MediaListenerService (NotificationListenerService)
    │
    ▼
MediaTracker (singleton, StateFlow)
    │   ├── detects song changes → LrcLibClient → LrcParser
    │   └── tracks playback position → updates current lyric index
    │
    ├─────────────────┐
    ▼                 ▼
LyricsScreen      MainActivity
(Android Auto)    (Phone UI)
```

## Setup

### Prerequisites

- Android Studio Hedgehog (2023.1.1) or newer
- Android SDK 34
- JDK 17
- A physical Android device (Android 8.0+)

### Build

1. Open the project in Android Studio
2. Sync Gradle
3. Build and install on your device:
   ```
   ./gradlew installDebug
   ```

### First-Time Setup

1. **Open Auto Lyrics** on your phone
2. **Grant notification access** — tap the button and enable "Auto Lyrics" in the system settings
3. **Play a song** in any music app
4. Lyrics will appear both on the phone and on Android Auto

### Testing with Android Auto Desktop Head Unit (DHU)

1. Install **Android Auto Desktop Head Unit emulator** from SDK Manager → SDK Tools
2. Enable **Developer mode** in the Android Auto app on your phone (tap version 10 times)
3. In Android Auto developer settings, enable **Unknown sources**
4. Start the DHU:
   ```
   cd $ANDROID_SDK/extras/google/auto/
   ./desktop-head-unit
   ```
5. Connect your phone via USB with the Android Auto companion app running
6. Auto Lyrics will appear in the app launcher on the DHU

### Using on a real car (sideloaded APK)

Since this app is installed outside the Play Store, Android Auto requires **developer mode** to show it:

1. Open the **Android Auto** app on your phone
2. Go to **Settings** → scroll to the bottom → tap **Version** 10 times rapidly
3. You'll see a toast saying "Developer mode enabled"
4. Tap the **⋮** (three-dot) menu at the top right → **Developer settings**
5. Enable **"Unknown sources"** (allows sideloaded apps on Android Auto)
6. Restart Android Auto or disconnect/reconnect to your car
7. **Auto Lyrics** should now appear in the Android Auto app launcher
8. Play music — lyrics appear automatically

## How It Works

1. **Media detection**: A `NotificationListenerService` grants access to `MediaSessionManager`, which provides the currently active media controllers
2. **Song identification**: When the song changes, metadata (title, artist, album, duration) is extracted from the `MediaController`
3. **Lyrics fetch**: The app queries [LRCLIB](https://lrclib.net/api) — first an exact match (`/api/get`), then a keyword search (`/api/search`) as fallback
4. **LRC parsing**: Synced lyrics in `[mm:ss.xx] text` format are parsed into timestamped lines
5. **Position tracking**: Playback position is calculated from the media session's last reported position + elapsed time, checked every 150ms
6. **Display**: On Android Auto, a `PaneTemplate` shows 4 lyric lines centered on the current one, marked with ▶. The screen refreshes only when the active line changes.

## Limitations

- **Android Auto app categories**: The app registers as an IOT-category Car App. For Google Play distribution, it would need to pass Android Auto app review.
- **Lyrics availability**: Not all songs have synced lyrics on LRCLIB. The app will show "No synced lyrics available" for missing tracks.
- **Player compatibility**: Most major music players expose media sessions correctly. Some niche players may not provide full metadata.
- **Streaming quality tags**: Some music apps (YouTube Music, Tidal, etc.) inject quality info like "Lossless" or "Hi-Res" into metadata fields. The app strips these automatically, but unusual formats may slip through.
- **Sideloaded apps on Android Auto**: Developer mode must be enabled in Android Auto settings to see sideloaded apps. See setup instructions above.

## License

MIT

# Audiobook Drive

**Audiobook Drive** is an Android `.m4b` audiobook player backed directly by Google Drive — built for listening to your own audiobook collection, sharing libraries with friends and family via standard Google Drive folder shares, and syncing your listening progress privately across devices.

---

## Install from Google Play

Audiobook Drive is distributed via **Google Play**:

- **Google Play Listing:** [https://play.google.com/store/apps/details?id=com.goldcd.audiobookdrive](https://play.google.com/store/apps/details?id=com.goldcd.audiobookdrive)
- *Note:* While the app is in invite-only testing, you must first accept a tester invite link with your Google account before the Play Store page becomes visible to you.

---

## Features

- **Multiple & Shared Google Drive Libraries**
  - Connect one or more folders from **My Drive**, **Shared with me**, or by pasting a Google Drive folder link.
  - Colour-code and rename libraries in Settings, and filter by library (or local-only downloads) in **Manage Library**.
  - **Strictly Read-Only Library Access:** Your audiobook folders are accessed exclusively read-only (`drive.readonly`) — the app never creates, modifies, or deletes files inside your audiobook folders.
  - Toggle individual books between **Local** (downloaded for offline playback) and **Remote** at any time. Removing a shared library leaves any books you already downloaded playable on your device.
- **Private Cross-Device Sync (`appDataFolder`)**
  - Listening positions, completion status, per-book playback speed, and connected libraries sync automatically through Google Drive's hidden **Application Data Folder** (`drive.appdata`), keeping your personal listening state completely separate from shared audiobook folders.
- **M4B Chapter Player & Elastic Precision Scrubber**
  - Full-resolution embedded M4B cover artwork, chapter list & quick-jump sheet, book synopsis, configurable skip intervals, `0.5×`–`3.0×` playback speed, Smart Auto-Rewind after pauses, and a gentle fade-out Sleep Timer (fixed minutes or *End of Chapter*).
  - **Elastic Variable-Speed Scrubber:** Drag directly along the chapter bar for `1:1` scrubbing, or slide your finger vertically away from the bar while dragging horizontally to stretch an elastic tether that scales scrub sensitivity down (`0.5×` → `0.25×` → `0.10×` → `0.02×`) for effortless second-by-second positioning.
  - Remote M4B metadata, chapters (`chpl` and QuickTime `chap`/`trak`), and cover thumbnails are indexed via sparse **HTTP `Range` reads** without downloading full audio files upfront.
- **Home Screen Widgets & Android Auto**
  - Resizable **Compact (`2×1`)** and **Wide (`4×1` / `4×2`)** Material 3 home screen playback widgets.
  - **Android Auto** support (*Continue Listening*, *Downloaded Books*, voice search, custom skip controls, and automatic pause during turn-by-turn navigation prompts).
- **Privacy First**
  - Direct device-to-Google-Drive architecture with zero third-party servers, zero analytics, and zero ads. See [PRIVACY_POLICY.md](PRIVACY_POLICY.md) for full details.

---

## Building from Source (Optional)

If you want to build and run the project yourself in **Android Studio** or via Gradle (JDK 17+):

```powershell
# Run unit tests
.\gradlew.bat testDebugUnitTest

# Build debug APK -> app\build\outputs\apk\debug\app-debug.apk
.\gradlew.bat assembleDebug
```

> **Google Drive OAuth Note for Self-Built APKs:** Google Drive API requires registering an **OAuth 2.0 Android Client ID** in [Google Cloud Console](https://console.cloud.google.com/apis/credentials) for package `com.goldcd.audiobookdrive` and your APK's signing `SHA-1` fingerprint (displayed with a Copy button inside the app under **Settings → Android Auto & OAuth Details**), with the **Google Drive API** enabled (`drive.readonly` and `drive.appdata` scopes).

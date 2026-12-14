# Audiobook Drive

An Android audiobook player built specifically for `.m4b` libraries hosted on Google Drive, featuring seamless local/remote storage management, cross-device JSON progress syncing, Android Auto support, and an Audible-inspired **elastic variable-speed precision scrubber**.

## Highlights

- **Audible-Style M4B Player**:
  - Embedded cover art, book title, author, narrator, synopsis modal, and interactive chapter selector pill & bottom sheet.
  - Top-bar local books dropdown to switch between downloaded audiobooks in two taps.
  - Chapter Back/Forward, ±30s skip (configurable), playback speed (`0.5×` – `3.0×`), smart auto-rewind after long pauses, and sleep timer (`15m`–`90m` or `End of Current Chapter`) with a 5-second gentle fade-out.
  - Material 3 Light, Dark, and System-Adaptive color modes.
- **"Elastic" Variable-Speed Scrubber**:
  - Dragging directly along the timeline bar scrubs `1:1` (`1.0×`).
  - Sliding your finger vertically away from the bar while dragging left/right stretches an animated elastic tether and continuously scales down scrub sensitivity (`0.5×` → `0.25×` → `0.10×` → `0.02×`) for effortless second-by-second scrubbing even on 30+ hour audiobooks.
- **Google Drive Library & Safe Local/Remote Toggle**:
  - Recursively scans your chosen Google Drive folder (or creates a new one) for `.m4b` audiobooks.
  - Extracts embedded M4B tags (`©nam`, `©ART`, `©nrt`, `©des`, `covr` cover art) and chapters (both Nero `chpl` and QuickTime/Audible `chap`/`trak` atoms) remotely via sparse **HTTP `Range` reads** (~330–420 KB per file) without downloading multi-megabyte sample tables or audio payloads, caching the catalog in `audiobookdrive_catalog.json`.
  - Filter by search query and sort by **Date Added** *(default)*, **Name**, **Author**, **Size**, or **Downloaded Status**.
  - Toggle books between **Local** and **Remote**: turning Local OFF removes *only* the phone's cached `.m4b` copy (`drive.readonly` + `drive.file` scopes ensure your Google Drive `.m4b` files are never deleted or modified).
- **Cross-Device JSON Progress & Settings Backup**:
  - Tracks listening positions, completion state, per-book playback speed, and settings in `audiobookdrive_state.json`, synced to Google Drive and merged per-book by newest listening timestamp across multiple phones or reinstalls.
- **Android Auto & Background Playback**:
  - Powered by AndroidX Media3 (`ExoPlayer` + `MediaLibraryService`) with `AUDIO_CONTENT_TYPE_SPEECH` (pauses cleanly during turn-by-turn navigation prompts) and exposes *Continue Listening* and *Downloaded Books* on Android Auto head units.

---

## Building & Testing on PC

You can open this folder directly in **Android Studio** or build from PowerShell:

```powershell
# Run unit tests
.\gradlew.bat testDebugUnitTest

# Build installable APK -> app\build\outputs\apk\debug\app-debug.apk
.\gradlew.bat assembleDebug
```

To install onto a running PC emulator or USB-connected Android phone:

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

> **Tip:** On first launch, you can tap **Load Playable Sample M4B Library** (or **Sample Mode**) to generate 4 real multi-chapter `.m4b` audiobooks locally so you can test playback, chapters, elastic scrubbing, and Local/Remote storage toggling immediately without configuring OAuth first.

---

## Connecting Your Google Drive (One-Time Google Cloud OAuth Setup)

Google requires Android apps accessing the Google Drive API to register an **OAuth 2.0 Android Client ID** (free) matching the APK's package name and signing certificate SHA-1:

1. Open [Google Cloud Console](https://console.cloud.google.com/) and create or select a project.
2. Go to **APIs & Services → Library**, search for **Google Drive API**, and click **Enable**.
3. Go to **APIs & Services → OAuth consent screen**:
   - Choose **External** (or Internal for Workspace), enter `Audiobook Drive` as the app name, and add your Google account email under **Test users**.
   - Add scopes `.../auth/drive.readonly` and `.../auth/drive.file`.
4. Go to **APIs & Services → Credentials → Create Credentials → OAuth client ID**:
   - Application type: **Android**
   - Package name: `com.goldcd.audiobookdrive`
   - SHA-1 certificate fingerprint: Copy directly from **Audiobook Drive → Settings → Android Auto & OAuth Details** (or run `keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android`).
5. Tap **Select or Create Google Drive Folder** inside Audiobook Drive and pick your `Audiobooks` folder!

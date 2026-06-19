# LanFileServer Mobile

Kotlin Multiplatform native client for LanFileServer.

## Current Features

- Pair with the Windows/LAN server by QR code or pairing code.
- Poll pairing approval automatically after submitting a pairing request.
- Auto-refresh the current file list so server-side folder and file changes appear in the app.
- Browse shared roots and folders.
- Preview supported image and text files online through `/api/view`.
- Show lightweight thumbnails or text snippets for previewable files.
- Download files to an easy-to-find default location.
- Save a single file or selected files to a user-chosen folder on Android.
- Batch select, batch download, and batch save files.
- Light, dark, and system theme modes.

## Build

```powershell
.\gradlew.bat :androidApp:assembleDebug --no-daemon
```

The debug APK is generated at:

```text
androidApp\build\outputs\apk\debug\androidApp-debug.apk
```

# Surveying Pro — GSI / USB UI standalone test

This is an isolated Android application containing the supplied `MainActivity.kt` and its `PlotView`. It does not include or link LibreDWG, native C/C++ code, DWG parsing, or the main application build.

## Features under test
- Import GSI through Android's document picker
- USB serial connection through usb-serial-for-android 3.8.1
- Live GSI point reception
- Point plotting, free drawing, snap, pan and pinch zoom
- Slope check and CSV/DXF export through Android's document picker

## Build
From this directory, with JDK 17 and Android SDK installed:

```bash
gradle assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`

Storage uses Android's Storage Access Framework; broad legacy storage permissions are intentionally not requested.

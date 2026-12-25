# Repository Guidelines

## Project Structure & Module Organization

This repository contains Android and Windows implementations of the loudness-normalization workflow:

- `响度均衡.py` is the Windows-compatible Python CLI; `响度均衡.bat` is its drag-and-drop launcher.
- `android/app/src/main/java/com/yc/loudnorm/` contains the Android Kotlin code. `MainActivity.kt` handles UI and task dispatch, `MainViewModel.kt` holds the selection state, and `ProcessingService.kt` runs background tasks through `VideoProcessor.kt`. `Engine.kt` implements the loudness algorithm.
- `android/app/src/main/res/` holds Android layouts, themes, and Chinese and English strings. JVM unit tests live in `android/app/src/test/`.
- `README.md` and `README_EN.md` cover installation and basic use. `安卓使用说明.txt` covers detailed Android workflows and settings.

Generated media, APKs, caches, and Android build outputs are not source files and should remain untracked.

## Build, Test, and Development Commands

Run or validate Windows processing from the repository root. Processing requires Python 3.9+ and both `ffmpeg` and `ffprobe` on `PATH`.

```powershell
python 响度均衡.py sample.mp4
python 响度均衡.py --target -14 --strength 0.95 sample.mp4
python -m py_compile 响度均衡.py
```

From `android/`, use the committed Gradle 8.9 Wrapper with JDK 17 or 21 and Android SDK 34:

```powershell
.\gradlew.bat assembleDebug testDebugUnitTest --no-daemon
```

The APK is produced at `android/app/build/outputs/apk/debug/app-debug.apk`.

Use three-part Android versions. Increment the patch number for fixes, display tweaks, optimizations, and small utility additions (`2.19.1` to `2.19.2`). Increment the minor number and reset the patch only for major core feature updates (`2.19.2` to `2.20.0`). Increment `versionCode` on every APK build. Keep GitHub release notes concise with `## 中文` and `## English` sections, summarizing each feature or change in one short, plain sentence.

## Coding Style & Naming Conventions

Use UTF-8 and preserve Chinese filenames and UI text. Python uses four-space indentation, `snake_case` functions, and uppercase constants. Kotlin uses four-space indentation, `camelCase` members, `PascalCase` types, and concise KDoc for non-obvious media logic. Keep both implementations behaviorally aligned when changing loudness constants or segmentation rules. Avoid unrelated formatting churn.

## Testing Guidelines

Run Python compilation for Windows changes. Run the debug build and JVM unit tests for Android code or resource changes. For media changes, manually verify single and multiple inputs, progress reporting, output playback, and preservation of the original files. For UI changes, use an Android 10+ device or emulator to exercise the affected flows, such as import, thumbnails, reordering, deletion, trimming, and concat selection. For documentation-only changes, verify links, referenced paths, and the diff.

## Commit & Pull Request Guidelines

Follow the existing concise, feature-focused Chinese commit style, for example: `安卓 App：为导入视频增加预览图`. Keep each commit scoped to one behavior. Pull requests should explain user-visible changes, list validation performed, link relevant issues, and include screenshots for UI changes. Do not commit sample videos, generated APKs, build directories, or local SDK configuration.

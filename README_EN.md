# Loudness Normalizer

[中文](README.md) | [English](README_EN.md)

A local loudness-normalization tool for videos and voice recordings, available as an Android app and a Windows script. It analyzes perceived loudness over time, raises quieter sections, and preserves natural dynamics as much as possible.

## Download for Android

Open the [latest release](https://github.com/yuanc1204/loudness-normalizer/releases/latest), download the APK, and install it.
Requires Android 10 or later on an ARM device (arm64-v8a or armeabi-v7a).
If Android blocks the installation, follow the system prompt to allow your browser or file manager to install unknown apps.

## Features

- Import multiple videos or audio files, or share media directly from Telegram and other apps
- Segment-based loudness normalization with **Soft / Standard / Loud** presets plus expandable fine-tuning sliders
- Android defaults to -18 LUFS. Toggle **Gentle pitch reduction** (`柔和降调`) to lower high-pitched voices before normalization, with detailed stats shown in processing logs
- Copy the original video stream when no trimming is required, plus a lossless **Repair playback stutter** mode
- Preview, split, remove, reorder, and concatenate video segments, and pick a cover thumbnail
- Rename generated video or audio outputs via the edit button on each row
- Track each output separately and review before-and-after loudness, the percentage of audio pitch-shifted, processing time, and save location
- Play or share each finished output immediately, or share all at the end. Cancelling keeps completed outputs so you can retry just the remaining files
- **Process** and **Settings** tabs, customizable parallel job count (default 3, range 1–8), and a custom output folder. The app follows the system language by default, with manual Chinese and English options
- Export audio as M4A while preserving the source bitrate where possible to avoid unnecessary file-size growth
- Background processing, live status-bar progress notifications, cancellation, incomplete-file cleanup, and Day/Night theming

## Screenshots

<p align="center">
  <a href="docs/screenshots/home-processing.jpg"><img src="docs/screenshots/home-processing.jpg" width="280" alt="Audio and video loudness processing"></a>
  &nbsp;&nbsp;
  <a href="docs/screenshots/video-trim.jpg"><img src="docs/screenshots/video-trim.jpg" width="280" alt="Trim timeline with a white outline around the first clip and a legend for the playhead, removed sections, and cover frame"></a>
</p>
<p align="center"><sub>Loudness processing &nbsp;|&nbsp; Video trimming</sub></p>

## Android

1. Download the APK from the [latest release](https://github.com/yuanc1204/loudness-normalizer/releases/latest), install it, and open **Loudness Normalizer** (`响度均衡`).
2. Tap **Select video or audio**, or share media directly to the app from Telegram and other apps.
3. Choose between **Normalize** and **Repair**. The default **Standard -18** (-18 LUFS, 85% strength) works well for most recordings; expand **Fine-tune** to adjust sliders manually.
4. Tap a video thumbnail to trim it or choose a cover frame, tap the pencil icon to rename outputs, and drag/check multiple videos to concatenate them.
5. Tap **Start processing** at the bottom. When finished, play or share outputs directly from the progress card. Source files are never modified.

Output locations and settings (bottom-right **Settings** tab):

- Videos: `Movies/响度均衡`
- Audio: `Music/响度均衡`
- Optionally choose a custom folder, or store videos in the hidden folder `Movies/.响度均衡` on Android 11+
- Customize parallel worker count (default `3`, range `1–8`; fixed to `1` when gentle pitch reduction is enabled)
- Check for, download, and install new versions under **App updates**

For more details, see the [Android user guide (Chinese)](安卓使用说明.txt).

### Build for development

Requirements: JDK 17/21 and Android SDK 34. Run from the `android` directory:

```powershell
.\gradlew.bat assembleDebug --no-daemon
```

Debug builds use a separate package ID (`com.yc.loudnorm.media.debug`) and a **Test** suffix in the app name, so they can be installed alongside the release app. The debug APK is generated at:

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

## Windows

The Windows version provides a quick way to try video loudness normalization without installing the Android app. It requires Python 3.9 or later, plus `ffmpeg` and `ffprobe` available on `PATH`.

1. Click **Code** on the repository page, choose **Download ZIP**, and extract it.
2. Install [Python](https://www.python.org/downloads/) and [FFmpeg](https://ffmpeg.org/download.html), ensuring both are available from the command line.
3. Drag one or more videos onto `响度均衡.bat`.
4. Find the processed files in the `输出` folder. Source videos are never modified.

Command-line examples for advanced users:

```powershell
# Process every video in the current folder
python 响度均衡.py

# Process one or more videos
python 响度均衡.py video1.mp4 video2.mp4

# Process every video in a folder
python 响度均衡.py D:\Videos

# Set target loudness, normalization strength, and parallel jobs
python 响度均衡.py --target -14 --strength 0.95 --jobs 3 video.mp4
```

The Windows script currently processes video files only. It copies the video stream and re-encodes only the audio. Supported containers include `mp4`, `mkv`, `mov`, `avi`, `flv`, `ts`, `m4v`, `webm`, `wmv`, `mpg`, and `mpeg`.

## License

Project source code is available under the [MIT License](LICENSE). Bundled dependencies remain under their respective licenses; see [Third-Party Notices](THIRD_PARTY_NOTICES.md).

# 响度均衡

[中文](README.md) | [English](README_EN.md)

一款本地处理视频和录音响度的工具，提供 Android App 和 Windows 脚本。它会分析不同时间段的听感响度，重点提升偏小的声音，同时尽量保留自然起伏。

## 下载 Android 版

进入 [Releases](https://github.com/yuanc1204/loudness-normalizer/releases/latest)，下载其中的 APK 文件并安装。
支持 Android 10 及以上的 ARM 设备（arm64-v8a、armeabi-v7a）。
如果系统提示不允许安装，请按提示允许浏览器或文件管理器“安装未知应用”。

## 功能

- 支持视频和纯音频批量导入，也可从 Telegram 等应用直接分享文件
- 按时间段进行响度均衡，提供「轻柔 / 标准 / 较响」预设档位，也可展开「微调」自定义目标响度和均衡力度
- 安卓版默认目标响度为 -18 LUFS，可开启「柔和降调」先降低偏高的人声音调，处理详情中可查看降调时长、平均和最高降调半音与原人声均频
- 未裁剪的视频直接复制画面流，不重新编码画面；也支持「仅修复卡顿」无损模式
- 视频支持预览、分割、删除片段、排序和拼接，可快速选取成品视频封面
- 视频和音频均可点击右侧铅笔图标修改成品名称
- 每个成品都有独立进度和效果报告，可查看均衡前后响度、实际降调占比、用时和保存位置
- 已完成的成品可直接播放或分享，批量任务支持一键分享全部。中途取消会保留已完成的成品，方便只重试剩余文件
- 底部导航栏集成「处理」与「设置」，支持自定义并行处理线程数（默认 3，范围 1～8）和保存文件夹。界面语言默认跟随系统，也可手动选中文或英文
- 纯音频输出为 M4A，并尽量沿用原音轨码率，避免低码率录音体积膨胀
- 支持后台处理、状态栏实时进度、取消及未完成文件清理，并适配深浅色模式

## 界面截图

<p align="center">
  <a href="docs/screenshots/home-processing.jpg"><img src="docs/screenshots/home-processing.jpg" width="280" alt="音视频响度处理首页"></a>
  &nbsp;&nbsp;
  <a href="docs/screenshots/video-trim.jpg"><img src="docs/screenshots/video-trim.jpg" width="280" alt="视频裁剪时间轴，白框标出选中的第 1 段，下方图例说明播放位置、已删除区间和封面标记"></a>
</p>
<p align="center"><sub>音视频响度处理　｜　视频裁剪</sub></p>

## Android 使用

1. 从 [Releases](https://github.com/yuanc1204/loudness-normalizer/releases/latest) 下载 APK，安装后打开「响度均衡」。
2. 点「选择视频或音频」，也可以从 Telegram 等应用直接分享文件到本应用。
3. 在「响度均衡 / 仅修复卡顿」间选择模式；默认「标准 -18」（-18 LUFS、力度 85%）适合大多数视频和录音，如需细调可展开「微调」。
4. 视频可以点缩略图裁剪或选择封面，点右侧铅笔图标可重命名成品；多视频可勾选拼接并拖动排序。
5. 点底部「开始处理」；完成后可直接在进度卡片中播放或分享成品。原文件不会被修改。

保存位置与设置（底部右侧「设置」Tab）：

- 视频默认保存到 `Movies/响度均衡`
- 音频默认保存到 `Music/响度均衡`
- 可选择自定义文件夹，或在 Android 11 及以上开启「保存到隐藏文件夹 `Movies/.响度均衡`」
- 可自定义并行处理线程数（默认 `3`，范围 `1～8`；开启柔和降调时固定为 `1`）
- 可在「应用更新」中检查、下载和安装新版本

详细功能和设置说明见 [安卓使用说明.txt](安卓使用说明.txt)。

### 开发者构建

需要 JDK 17/21 和 Android SDK 34。在 `android` 目录运行：

```powershell
.\gradlew.bat assembleDebug --no-daemon
```

Debug 测试版使用独立包名（`com.yc.loudnorm.media.debug`），应用名带「Test」，可与正式版共存。调试 APK 位于：

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

## Windows 使用

Windows 版适合先在电脑上尝试视频响度均衡，不需要安装 Android App。
需要 Python 3.9 或更高版本，并安装 `ffmpeg`、`ffprobe` 且确保二者已加入 `PATH`。

1. 点击仓库页面右上方 `Code`，选择 `Download ZIP` 并解压。
2. 安装 [Python](https://www.python.org/downloads/) 和 [FFmpeg](https://ffmpeg.org/download.html)，安装时确保它们可从命令行运行。
3. 把一个或多个视频拖到 `响度均衡.bat` 上。
4. 在仓库根目录的 `输出` 文件夹中查看成品；原视频不会被修改。

熟悉命令行的用户也可以在仓库根目录运行：

```powershell
# 处理当前文件夹中的全部视频
python 响度均衡.py

# 处理一个或多个指定视频
python 响度均衡.py 视频1.mp4 视频2.mp4

# 处理指定文件夹中的全部视频
python 响度均衡.py D:\视频文件夹

# 自定义目标响度、均衡力度和并行任务数
python 响度均衡.py --target -14 --strength 0.95 --jobs 3 视频.mp4
```

Windows 脚本当前只处理视频；画面流直接复制，只重新处理音频。支持 `mp4`、`mkv`、`mov`、`avi`、`flv`、`ts`、`m4v`、`webm`、`wmv`、`mpg` 和 `mpeg`。

## License

本项目代码采用 [MIT License](LICENSE)，内置依赖仍遵循各自许可证，见 [第三方许可说明](THIRD_PARTY_NOTICES.md)。

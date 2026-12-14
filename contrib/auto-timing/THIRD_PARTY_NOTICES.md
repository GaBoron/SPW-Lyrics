# 版权与第三方声明

当前源码及由其构建的 `SPW Lyrics Timing` 插件按 **MIT** 协议分发，许可全文见 `LICENSE`。第三方组件保留各自版权与许可。

## 打包与编译期依赖

- `org.json:json:20250107`（JSON License / Public Domain）：随插件打包，保留其 JAR 中的原始声明。
- `dev.gaboron.spw.api.CurrentLyrics`（来自 [GaBoron/SPW-Lyrics](https://github.com/GaBoron/SPW-Lyrics) `api/CurrentLyrics.java`，MIT License，Copyright (c) 2026 GaBoron）：同 JVM JMX `dev.gaboron.spw:type=Lyrics,version=1` 官方客户端封装。
- [wolfgitpr/HubertFA](https://github.com/wolfgitpr/HubertFA)（Apache License 2.0）：`worker/src/spw_lyrics_worker/hubertfa_aligner.py` 中的 `HubertFaDecoder` 改编自其 `tools/decoder.py` 帧与音素边界联合 DP 解码算法；可选下载的 `1218_hfa_model_new_dict.zip` 歌声 ONNX 权重与发音词典亦来自该仓库 v0.0.7 发布版。
- `com.github.Moriafly:spw-workshop-api:0.1.0-dev25`、`org.jetbrains.kotlin:kotlin-stdlib`、`org.jetbrains.compose.*`、`io.github.moriafly:salt-ui:3.1.0` 与宿主 `org.jaudiotagger`：均为 `compileOnly`，复用 Salt Player for Windows 宿主运行时，不在插件 `.spmod` 中重复打包。
- `.spmod` 的 `META-INF/` 随附本声明及 MIT `LICENSE` 全文。

## 内置音频解码器

本插件与 SPW Lyrics 共用 Windows / Linux x64 的 [FFmpeg](https://ffmpeg.org/) 独立程序（LGPL-2.1-or-later）。对应 [FFmpeg 8.1.3-18-g46d899d7a0 源码](https://github.com/FFmpeg/FFmpeg/archive/46d899d7a02bc63237472cc4897258d5ddf274ac.tar.gz)，使用 Zig 0.15.2、Bash 和 GNU Make 构建。包内 `licenses/` 附有 LGPL-2.1、Zig、musl 和 MinGW-w64 许可；`licenses/ffmpeg/build/` 附有构建脚本与 Windows 补丁。构建 Windows 版本前在源码目录用 `patch -p1` 应用 `windows-zig.patch`，再执行 `bash build.sh windows-x64 <源码目录> <构建目录>`；Linux 使用未修改的源码和 `linux-x64`。可通过环境变量 `FFMPEG_PATH` 指定独立的完整版 FFmpeg。

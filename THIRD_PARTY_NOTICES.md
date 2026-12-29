# 第三方声明

SPW Lyrics 自有内容采用 [MIT 许可证](LICENSE)。下列代码、依赖和数据适用各自的许可证或服务条款。安装包中的本声明位于 `classes/THIRD_PARTY_NOTICES.md`，随附的许可证在 `classes/licenses/`。

## 随包依赖

[SPW Hook Helper](https://github.com/GaBoron/SPW-Hook-Helper) 用于适配 SPW 宿主内部接口，Copyright © 2026 GaBoron，采用 [GPL-3.0-only](https://github.com/GaBoron/SPW-Hook-Helper/blob/main/LICENSE)。插件内嵌该库，无需单独安装。完整许可与署名见包内 `classes/io/github/gaboron/spwhooks/` 下的 `LICENSE` 和 `NOTICE`。

| 项目 | 版本 | 安装包 `lib/` 内的 JAR | 许可证 |
| --- | --- | --- | --- |
| [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization/tree/v1.9.0) | 1.9.0 | `kotlinx-serialization-core-jvm-1.9.0.jar`、`kotlinx-serialization-json-jvm-1.9.0.jar` | Apache-2.0 |
| [Eclipse Jetty](https://github.com/jetty/jetty.project/tree/jetty-12.1.16) | 12.1.16 | `jetty-server-12.1.16.jar`、`jetty-http-12.1.16.jar`、`jetty-io-12.1.16.jar`、`jetty-util-12.1.16.jar` | EPL-2.0 或 Apache-2.0（本项目按 Apache-2.0 使用） |
| [SLF4J](https://www.slf4j.org/) | 2.0.20 | `slf4j-api-2.0.20.jar`、`slf4j-nop-2.0.20.jar` | MIT（用于 Jetty 日志门面并静音外部请求日志） |
| [OpenCC4J](https://github.com/houbb/opencc4j) 与其依赖 [Heaven](https://github.com/houbb/heaven)、[NLP Common](https://central.sonatype.com/artifact/com.github.houbb/nlp-common/0.0.5) | 1.14.0、0.13.0、0.0.5 | `opencc4j-1.14.0.jar`、`heaven-0.13.0.jar`、`nlp-common-0.0.5.jar` | Apache-2.0 |
| [API Guardian](https://github.com/apiguardian-team/apiguardian) | 1.0.0 | `apiguardian-api-1.0.0.jar` | Apache-2.0 |
| [Jaudiotagger](https://bitbucket.org/ijabz/jaudiotagger/src/v3.0.1/)（Paul Taylor / JThink） | 3.0.1 | `jaudiotagger-3.0.1.jar` | [LGPL-2.1-or-later](licenses/LGPL-2.1.txt) |
| [Kuromoji](https://github.com/atilika/kuromoji/tree/0.9.0)（Atilika Inc. 及贡献者） | 0.9.0 | `kuromoji-core-0.9.0.jar`、`kuromoji-ipadic-0.9.0.jar` | Apache-2.0。内置 MeCab IPADIC 词典的数据声明保存在 IPADIC JAR 的 [`META-INF/NOTICE.md`](https://github.com/atilika/kuromoji/blob/0.9.0/kuromoji-ipadic/NOTICE.md) |
| [ONNX Runtime](https://github.com/microsoft/onnxruntime/tree/v1.24.3) | 1.24.3 | `onnxruntime-1.24.3-desktop.jar` 仅包含 JVM 接口与 Windows/Linux x64 的 JNI 桥接库；原生推理运行库不随包分发，首次启用自动打轴时按平台下载 | [MIT](licenses/auto-generation/onnxruntime-MIT.txt)，JAR 内保留 `ThirdPartyNotices.txt` |
| [JTransforms](https://github.com/wendykierp/JTransforms) 与 [JLargeArrays](https://gitlab.com/ICM-VisLab/JLargeArrays) | 3.1、1.5 | `JTransforms-3.1.jar`（仅一维单精度 FFT 和工具类）、`JLargeArrays-1.5.jar` | BSD-2-Clause（[JTransforms](licenses/auto-generation/JTransforms-BSD.txt)、[JLargeArrays](licenses/auto-generation/JLargeArrays-BSD.txt)） |
| [Apache Commons Math](https://commons.apache.org/proper/commons-math/) | 3.5 | `commons-math3-3.5.jar`（仅工具类、异常及相关资源） | Apache-2.0 |

[Apache License 2.0 原文](licenses/Apache-2.0.txt)和 [kotlinx.serialization 的 NOTICE](licenses/kotlinx-serialization-NOTICE.txt)随包提供。各依赖 JAR 保留上游已包含的声明。OpenCC4J 的字典包含 [OpenCC](https://github.com/BYVoid/OpenCC) 的原始数据，适用同一 Apache 许可证。

Jaudiotagger 以未经修改的独立 JAR 发行。可获取 [v3.0.1 源码和构建文件](https://bitbucket.org/ijabz/jaudiotagger/src/v3.0.1/)及 [Maven Central 对应版本的源码 JAR](https://repo.maven.apache.org/maven2/net/jthink/jaudiotagger/3.0.1/jaudiotagger-3.0.1-sources.jar)。可在停用插件后，替换安装包中的该 JAR，再将重新打包的 `.spmod` 导入 SPW。替换版本需与插件使用的接口兼容。

## 内置音频解码器

[FFmpeg](https://ffmpeg.org/) 以独立程序随包发行，用于本地音频频谱、波形分析与逐字对齐前的解码。Windows 和 Linux x64 的二进制位于 `classes/native/ffmpeg/`，适用 [LGPL-2.1-or-later](licenses/LGPL-2.1.txt)。对应版本为 [FFmpeg 8.1.3-18-g46d899d7a0 源码](https://github.com/FFmpeg/FFmpeg/archive/46d899d7a02bc63237472cc4897258d5ddf274ac.tar.gz)，与 [构建脚本](native/ffmpeg/build.sh) 和 [Windows 链接器补丁](native/ffmpeg/windows-zig.patch) 一同使用。构建脚本和补丁也随包放在 `classes/licenses/ffmpeg/build/`。

构建使用 [Zig 0.15.2](https://github.com/ziglang/zig/tree/0.15.2)，随包保留 [Zig](licenses/ffmpeg/zig.txt)、[musl](licenses/ffmpeg/musl.txt) 和 [MinGW-w64](licenses/ffmpeg/mingw-w64.txt) 的许可。解压对应 FFmpeg 源码后，在 Windows 目标构建前从源码目录用 `patch -p1` 应用补丁，再从仓库运行 `bash native/ffmpeg/build.sh windows-x64 <源码目录> <构建目录>`。Linux 目标使用 `linux-x64`，可直接构建原始源码。构建需要 Bash、GNU Make 和 Zig，产物分别为 `ffmpeg.exe` 和 `ffmpeg`。

## 纳入插件的源码和数据

| 上游 | 本项目中的用途 | 声明 |
| --- | --- | --- |
| [Lyricify Lyrics Helper](https://github.com/WXRIW/Lyricify-Lyrics-Helper/blob/3f4eeff7baf1b744c506a2456996b4a0e0307849/Lyricify.Lyrics.Helper/Decrypter/Qrc/DESHelper.cs) | `QqDesLike.kt` 将 QRC 所用的 DES 变体改写为 Kotlin。QQ、酷狗和网易云的接口与歌词格式也参考了该项目。 | Copyright 2023 XY Wang, WXRIW。 [Apache-2.0](licenses/Apache-2.0.txt) |
| [CMU Pronouncing Dictionary](https://github.com/cmusphinx/cmudict/tree/74790861f652b15e4ac49015a90074ad62a27690) | 用北美英语发音核对音节数，生成打轴词表 `classes/syllables/en-us.txt.gz`。 | [CMU 版权和许可证](licenses/cmudict.txt) |
| [Moby Hyphenation List](https://www.gutenberg.org/ebooks/3204)（Grady Ward） | 提供词表中原拼写的候选边界。生成脚本固定使用 [Moby 镜像的指定修订](https://github.com/Hyneman/moby-project/tree/672f6bdca054c42d375f065ffee87e8ceba0c242/moby/mhyph)。 | 作者将数据置于公有领域 |
| [pinyin-data](https://github.com/mozillazg/pinyin-data)（取自 [pypinyin 0.55.0](https://github.com/mozillazg/python-pinyin/tree/v0.55.0) 的 `pinyin_dict.json`） | 取首选读音、去除声调，按拼音分组生成 `classes/syllables/zh-cn.txt`，供普通话逐字对齐。 | [MIT](licenses/auto-generation/pinyin-MIT.txt) |

## 协议、工作流与运行环境

- [Lyrico Plugins](https://github.com/Replica0110/Lyrico-Plugins/tree/45821884fb7a1917db364ad19bf30c5f5b6b484b)的汽水、QQ、酷狗和网易云插件用于核对搜索路径、请求参数和元数据字段。
- [AMLL TTML Tool](https://github.com/amll-dev/amll-ttml-tool)是逐词打轴工作流的参考。
- [SPW Workshop API](https://github.com/Moriafly/spw-workshop-api)用于编译宿主接入代码。SPW 提供 PF4J、Kotlin 标准库、协程、Compose Desktop、Skiko、[Salt UI 3.1.0-alpha02](https://github.com/Moriafly/SaltUI/tree/3.1.0-alpha02)及渲染所需的原生库。
- 源码仓库附带 [Gradle Wrapper](https://github.com/gradle/gradle/releases/tag/v9.8.0)及启动脚本，采用 [Apache-2.0](licenses/Apache-2.0.txt)。

## 在线数据来源

插件按需查询歌词、曲目信息和封面。在线结果适用各服务的条款及内容权利声明。

| 来源 | 用途 |
| --- | --- |
| [AMLL TTML DB](https://github.com/amll-dev/amll-ttml-db#共享协议) | 歌词索引和逐词 TTML。上游以 CC0 1.0 分享提交者自行编写的部分，外来数据沿用原提供方的共享协议。 |
| [LunaBeat TTML 歌词站](https://github.com/2755337087/ttml-hub) | 逐字 TTML 歌词索引与 SHA-256 校验下载。 |
| [Unison](https://github.com/better-lyrics/unison) | 众包逐字 TTML 歌词。播放时在播放器菜单提供 `Lyrics from Unison` 与提交者链接。 |
| [LRCLIB](https://lrclib.net/) | 开放歌词库，支持 Lyricsfile 1.0 逐字歌词、逐行 LRC 与纯文本歌词。 |
| QQ 音乐、汽水音乐、酷狗音乐、网易云音乐、酷我音乐 | 曲目搜索、歌词和可用的元数据及封面。 |
| [PetitLyrics](https://petitlyrics.com/) | 公开接口查询歌词；仅解析开放 XML 与纯文本歌词，不解密受保护的二进制容器。 |
| [lrc.red](https://lrc.red/api) | Apple Music / lrc.red 来源优先搜索的 ISRC 歌词目录。插件标识请求客户端，并在播放该来源歌词时于播放器菜单提供来源链接。 |
| [iTunes Search API](https://developer.apple.com/library/archive/documentation/AudioVideo/Conceptual/iTuneSearchAPI/) 与 [Paxsenix](https://lyrics.paxsenix.org/) | Apple Music / lrc.red 来源的备用曲目搜索和 TTML 获取。 |
| [LrcShare](https://api.lrcshare.com/docs/) | 歌词目录、搜索和下载。 |
| [MusicBrainz](https://musicbrainz.org/doc/MusicBrainz_Database/License) 与 [Cover Art Archive](https://musicbrainz.org/doc/Cover_Art_Archive) | 曲目元数据及关联封面。 |

来源使用方式和选择顺序见[使用说明](https://github.com/GaBoron/SPW-Lyrics/blob/main/docs/使用说明.md#自动加载)。

## 自动打轴

- 自动对齐功能基于 [Justmeowmeow 的贡献](https://github.com/GaBoron/SPW-Lyrics/pull/30)。随包附带 [MIT 许可与版权声明](licenses/auto-generation/Justmeowmeow-MIT.txt)。
- [MMS 300M Forced Aligner ONNX](https://huggingface.co/onnx-community/mms-300m-1130-forced-aligner-ONNX) 的模型许可为 CC BY-NC 4.0。仅供开发者自行准备离线对照测试，插件不包含也不下载该模型。
- [HubertFA v0.0.7 歌声对齐模型与词典](https://github.com/wolfgitpr/HubertFA/releases/tag/v0.0.7)、[HTDemucs 的 ONNX 转换版](https://huggingface.co/timcsy/demucs-web-onnx)及对应平台的 ONNX Runtime 原生推理库（Windows x64 为 NuGet [DirectML 1.24.4](https://www.nuget.org/packages/Microsoft.ML.OnnxRuntime.DirectML/1.24.4)，Linux x64 为 GitHub Releases [v1.24.3](https://github.com/microsoft/onnxruntime/releases/tag/v1.24.3)）由用户确认后下载，不随插件分发。HTDemucs 来自 [Demucs](https://github.com/facebookresearch/demucs)，输入输出处理参考 [demucs-web](https://github.com/timcsy/demucs-web)。使用前请分别确认模型及词典的许可适合你的用途。

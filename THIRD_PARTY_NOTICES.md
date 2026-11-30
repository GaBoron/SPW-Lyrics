# 第三方声明

SPW Lyrics 自有内容采用 [MIT 许可证](LICENSE)。下列代码、依赖和数据适用各自的许可证或服务条款。安装包中的本声明位于 `classes/THIRD_PARTY_NOTICES.md`，随附的许可证在 `classes/licenses/`。

## 随包依赖

| 项目 | 版本 | 安装包 `lib/` 内的 JAR | 许可证 |
| --- | --- | --- | --- |
| [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization/tree/v1.9.0) | 1.9.0 | `kotlinx-serialization-core-jvm-1.9.0.jar`、`kotlinx-serialization-json-jvm-1.9.0.jar` | Apache-2.0 |
| [OpenCC4J](https://github.com/houbb/opencc4j) 与其依赖 [Heaven](https://github.com/houbb/heaven)、[NLP Common](https://central.sonatype.com/artifact/com.github.houbb/nlp-common/0.0.5) | 1.14.0、0.13.0、0.0.5 | `opencc4j-1.14.0.jar`、`heaven-0.13.0.jar`、`nlp-common-0.0.5.jar` | Apache-2.0 |
| [API Guardian](https://github.com/apiguardian-team/apiguardian) | 1.0.0 | `apiguardian-api-1.0.0.jar` | Apache-2.0 |
| [Jaudiotagger](https://bitbucket.org/ijabz/jaudiotagger/src/v3.0.1/)（Paul Taylor / JThink） | 3.0.1 | `jaudiotagger-3.0.1.jar` | [LGPL-2.1-or-later](licenses/LGPL-2.1.txt) |
| [SPW Media Runtime SDK / Protocol](https://github.com/GaBoron/SPW-Media-Runtime) | 0.2.0 | `spw-media-sdk-0.2.0.jar`、`spw-media-protocol-0.2.0.jar` | Apache-2.0 |
| [Salt UI](https://github.com/Moriafly/SaltUI/tree/3.0.0-beta03) | 3.0.0-beta03 | `ui2-desktop-3.0.0-beta03.jar`、`core-desktop-3.0.0-beta03.jar`、`salt-adaptive-window-desktop-3.0.0-beta03.jar` | Apache-2.0 |
| [Haze](https://github.com/chrisbanes/haze/tree/2.0.1) | 2.0.1 | `haze-jvm.jar`、`haze-blur-jvm.jar`、`haze-materials-jvm.jar`、`haze-utils-jvm.jar` | Apache-2.0 |
| AndroidX（The Android Open Source Project）的 [Graphics Shapes](https://developer.android.com/jetpack/androidx/releases/graphics#1.0.1)、[Collection](https://developer.android.com/jetpack/androidx/releases/collection#1.6.0)、[Annotation](https://developer.android.com/jetpack/androidx/releases/annotation#1.9.1) | 1.0.1、1.6.0、1.9.1 | `graphics-shapes-desktop-1.0.1.jar`、`collection-jvm-1.6.0.jar`、`annotation-jvm-1.9.1.jar` | Apache-2.0 |
| [JSpecify](https://github.com/jspecify/jspecify/tree/v1.0.0) | 1.0.0 | `jspecify-1.0.0.jar` | Apache-2.0 |

[Apache License 2.0 原文](licenses/Apache-2.0.txt)和 [kotlinx.serialization 的 NOTICE](licenses/kotlinx-serialization-NOTICE.txt)随包提供。各依赖 JAR 保留上游已包含的声明。OpenCC4J 的字典包含 [OpenCC](https://github.com/BYVoid/OpenCC) 的原始数据，适用同一 Apache 许可证。

Jaudiotagger 以未经修改的独立 JAR 发行。可获取 [v3.0.1 源码和构建文件](https://bitbucket.org/ijabz/jaudiotagger/src/v3.0.1/)及 [Maven Central 对应版本的源码 JAR](https://repo.maven.apache.org/maven2/net/jthink/jaudiotagger/3.0.1/jaudiotagger-3.0.1-sources.jar)。可在停用插件后，替换安装包中的该 JAR，再将重新打包的 `.spmod` 导入 SPW。替换版本需与插件使用的接口兼容。

## 纳入插件的源码和数据

| 上游 | 本项目中的用途 | 声明 |
| --- | --- | --- |
| [Lyricify Lyrics Helper](https://github.com/WXRIW/Lyricify-Lyrics-Helper/blob/3f4eeff7baf1b744c506a2456996b4a0e0307849/Lyricify.Lyrics.Helper/Decrypter/Qrc/DESHelper.cs) | `QqDesLike.kt` 将 QRC 所用的 DES 变体改写为 Kotlin。QQ、酷狗和网易云的接口与歌词格式也参考了该项目。 | Copyright 2023 XY Wang, WXRIW。 [Apache-2.0](licenses/Apache-2.0.txt) |
| [hyphen 1.14.1](https://www.npmjs.com/package/hyphen/v/1.14.1)（Yevhen Tiurin） | 将 `patterns/en-us.js` 的美式英语断词模式无损转换为 `classes/hyphen/en-us.json.gz`，用于打轴时的英文音节拆分。 | [ISC 版权和许可证](licenses/hyphen-1.14.1.txt) |

## 协议、工作流与运行环境

- [Lyrico Plugins](https://github.com/Replica0110/Lyrico-Plugins/tree/45821884fb7a1917db364ad19bf30c5f5b6b484b)的汽水、QQ、酷狗和网易云插件用于核对搜索路径、请求参数和元数据字段。
- [AMLL TTML Tool](https://github.com/amll-dev/amll-ttml-tool)是逐词打轴工作流的参考，也使用 hyphen 的模式数据。
- [SPW Workshop API](https://github.com/Moriafly/spw-workshop-api)用于编译宿主接入代码。SPW 提供 PF4J、Kotlin 标准库、协程、Compose Desktop、Skiko、JNA 及渲染所需的原生库。频谱和波形分析使用单独安装的 [SPW Media Runtime](https://github.com/GaBoron/SPW-Media-Runtime)，其 FFmpeg 随 Runtime 提供。
- 源码仓库附带 [Gradle Wrapper](https://github.com/gradle/gradle/releases/tag/v9.8.0)及启动脚本，采用 [Apache-2.0](licenses/Apache-2.0.txt)。

## 在线数据来源

插件按需查询歌词、曲目信息和封面。在线结果适用各服务的条款及内容权利声明。

| 来源 | 用途 |
| --- | --- |
| [AMLL TTML DB](https://github.com/amll-dev/amll-ttml-db#共享协议) | 歌词索引和逐词 TTML。上游以 CC0 1.0 分享提交者自行编写的部分，外来数据沿用原提供方的共享协议。 |
| QQ 音乐、汽水音乐、酷狗音乐、网易云音乐 | 曲目搜索、歌词和可用的元数据及封面。 |
| [lrc.red](https://lrc.red/api) | Apple Music / lrc.red 来源优先搜索的 ISRC 歌词目录。插件按 API 要求标识客户端，并在歌词末尾保留来源链接。 |
| [iTunes Search API](https://developer.apple.com/library/archive/documentation/AudioVideo/Conceptual/iTuneSearchAPI/) 与 [Paxsenix](https://lyrics.paxsenix.org/) | Apple Music / lrc.red 来源的备用曲目搜索和 TTML 获取。 |
| [LrcShare](https://api.lrcshare.com/docs/) | 歌词目录、搜索和下载。 |
| [MusicBrainz](https://musicbrainz.org/doc/MusicBrainz_Database/License) 与 [Cover Art Archive](https://musicbrainz.org/doc/Cover_Art_Archive) | 曲目元数据及关联封面。 |

来源使用方式和选择顺序见[使用说明](https://github.com/GaBoron/SPW-Lyrics/blob/main/docs/使用说明.md#自动加载)。

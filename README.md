<p align="center">
  <img src="docs/assets/spw-lyrics-logo.svg" width="160" height="160" alt="SPW Lyrics 图标">
</p>

<h1 align="center">SPW Lyrics</h1>

<p align="center">
  为 <a href="https://github.com/Moriafly/SPW">Salt Player for Windows（SPW）</a> 提供自动歌词获取、歌词编辑、逐字打轴与音乐库管理。
</p>

<p align="center"><a href="https://steamcommunity.com/sharedfiles/filedetails/?id=3821567732"><img src="docs/badges/workshop.svg" alt="创意工坊"></a> <a href="https://github.com/GaBoron/SPW-Lyrics/releases/tag/v5.0.1"><img src="docs/badges/release.svg" alt="v5.0.1"></a> <a href="#版本与兼容性"><img src="docs/badges/spw-121.svg" alt="SPW 1.21.0 预览"></a> <img src="docs/badges/windows-linux.svg" alt="Windows / Linux"> <a href="docs/使用说明.md"><img src="docs/badges/guide.svg" alt="使用指南"></a> <a href="#歌词来源"><img src="docs/badges/sources.svg" alt="12 个词源"></a> <a href="examples/README.md"><img src="docs/badges/sample.svg" alt="API 示例"></a> <a href="https://github.com/GaBoron/SPW-Lyrics/issues"><img src="docs/badges/issues.svg" alt="问题反馈"></a> <a href="https://afdian.com/a/gaboron"><img src="docs/badges/sponsor.svg" alt="赞助支持"></a> <a href="LICENSE"><img src="docs/badges/mit.svg" alt="MIT"></a></p>

SPW Lyrics 是 Salt Player for Windows（SPW）的歌词管理插件。安装后正常播放就能自动匹配歌词，也可以手动挑选合适的版本、修正时间轴、编辑歌曲信息，或为整个音乐库补充歌词。

## 快速开始

1. 在 [Steam 创意工坊](https://steamcommunity.com/sharedfiles/filedetails/?id=3821567732) 获取插件，或从 [GitHub Releases](https://github.com/GaBoron/SPW-Lyrics/releases) 下载对应版本的 `.spmod`，在 SPW「设置 → 创意工坊」中导入并启用，无需解压或单独安装 JVM。
2. 授予「读取曲库」权限。如需歌词管理页面及播放器菜单，还需授予「类变换」权限。
3. 播放歌曲即可自动加载歌词。匹配不准确时，打开播放器「更多 → 手动搜索歌词」，预览并应用合适的版本。

也可通过主窗口顶部「歌词管理」进入手动搜索、元数据编辑、批量管理。首次打开各页面时会提供操作教程。

### 版本与兼容性

Windows 与 Linux 共用插件包，按 SPW 版本选择插件：

| SPW 版本 | 对应插件 |
| --- | --- |
| 1.21.0 / Workshop API dev25 | 当前源码（预览构建） |
| 1.20.0 / Workshop API dev24 | [v5.0.1](https://github.com/GaBoron/SPW-Lyrics/releases/tag/v5.0.1) |
| 1.19.x / Workshop API dev23 | [v3.5.0](https://github.com/GaBoron/SPW-Lyrics/releases/tag/v3.5.0) |

本文介绍当前源码功能，已发布版本以对应的 [Release 说明](https://github.com/GaBoron/SPW-Lyrics/releases) 为准。

## 歌词来源

支持 **12 个在线歌词来源**，可在模组设置中独立启用或关闭。

| 默认启用 | 按需启用 |
| --- | --- |
| AMLL、QQ 音乐、酷狗音乐、网易云音乐 | LRCLIB、LunaBeat、Unison、汽水音乐、酷我音乐、Apple Music / lrc.red、PetitLyrics、LrcShare |

另支持 MusicBrainz 歌曲元数据查询，不参与歌词匹配。

自动搜索会先核对歌曲及录音版本，排除明显不匹配、残缺或时间轴异常的候选，再按照实际歌词质量选取逐字、逐行或纯文本歌词。词源不设用户手动优先级，较完整的歌词可以替换先返回的结果。可设置仅在本地无歌词时补充、始终优先插件歌词或仅手动替换。

## 主要功能

### 歌词获取与校正

- 自动搜索、渐进升级歌词、预缓存后续歌曲，支持保留本地歌词。
- 手动跨词源搜索、歌词类型筛选、排序与预览，支持单曲选择和延迟调整。
- 区分原文、翻译和音译（罗马音等），按需选择显示内容。

### 歌曲信息与歌词编辑

- 编辑歌曲标签、封面、内嵌歌词，也可从在线候选导入选定内容。
- 支持逐行、逐字编辑、时间平移、背景人声与对唱设置，以及歌词差异对比。
- 支持 TTML、LRC、增强 LRC、SPL 导入和写入。推荐使用 TTML 保留逐字时间、翻译、音译、声部及注音等信息。

### 逐字打轴

- 跟随 SPW 播放手动录入逐字时间，支持按读音分词、快捷键、倍速、输入延迟校准、频谱与波形辅助。
- 使用本地 AI 为已有逐行歌词生成逐字时间，支持人声分离、后台处理、草稿校对及批量打轴。
- 自动打轴首次使用需下载模型，之后可离线运行；Windows x64 支持 GPU 加速，Linux x64 使用 CPU。

### 音乐库管理

- 批量缓存歌词、生成打轴草稿或写入标签、封面与指定格式的歌词。
- 支持搜索曲库、筛选处理状态、查看结果、暂停与继续任务。
- 在设置中直接打开歌词缓存目录，按曲名、歌手查找缓存；自动清理失效的歌词缓存。

自动加载和缓存不会修改原始音频文件。只有确认写入时，插件才会修改所选歌曲。

## 插件联动与 API

同时安装 [AMLL into SPW](https://github.com/GaBoron/AMLL-into-SPW) 或 [灵动词岛](https://github.com/GaBoron/SPW-island) 的兼容版本，即可通过当前歌词 API 共享选中的歌词，包括支持的原始 TTML、SPL、翻译、音译及单曲偏移。各插件独立负责显示与排版。

| API | 用途 |
| --- | --- |
| [当前歌词 API](docs/current-lyrics-api.md) | SPW 插件在进程内读取当前歌词快照与结构化行信息，调用搜索及重新匹配等快捷操作 |
| [外部播放 API](docs/external-playback-api.md) | 接入网络音源或独立播放器的歌曲、播放进度、歌词与控制 |
| [本地歌词 API](docs/local-lyrics-api.md) | 独立桌面歌词、动态壁纸等应用通过本机 HTTP/SSE 读取歌词与播放状态 |

本地歌词 API 默认关闭；开启后仅监听本机回环地址，需访问令牌。完整接入代码见 [API 示例](examples/README.md)。

## 文档与帮助

| 文档 | 内容 |
| --- | --- |
| [使用说明](docs/使用说明.md) | 歌词匹配、编辑、打轴与批量管理 |
| [常见问题](docs/常见问题.md) | 搜索、显示、文件写入与故障排查 |
| [开发说明](docs/开发说明.md) | 开发环境、构建、插件架构与诊断 |
| [自动打轴算法](docs/自动打轴算法.md) | 本地歌声对齐、人声分离与时间轴处理 |
| [隐私条款](docs/privacy.md) | 网络访问、模型下载、本地数据与日志 |

当前源码不采集或上报遥测数据。在线搜索仍需向所选词源发送用于匹配的歌曲信息，音频分析与自动打轴在本机执行。

遇到问题请前往 [Issues](https://github.com/GaBoron/SPW-Lyrics/issues)，附 SPW 版本、插件版本、复现步骤和相关日志。分享日志前请检查其中是否包含个人信息。

## 许可证

项目采用 [MIT 许可证](LICENSE)。第三方组件的权利声明见 [第三方声明](THIRD_PARTY_NOTICES.md)。

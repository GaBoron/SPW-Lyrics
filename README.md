<p align="center">
  <img src="docs/assets/spw-lyrics-logo.svg" width="160" height="160" alt="">
</p>

<h1 align="center">SPW Lyrics</h1>

<p align="center">
  为 <a href="https://github.com/Moriafly/SPW">Salt Player for Windows（SPW）</a> 提供多来源歌词搜索、匹配与管理。
</p>

<p align="center">
  <a href="https://github.com/GaBoron/SPW-Lyrics/releases/latest"><img src="https://img.shields.io/github/v/release/GaBoron/SPW-Lyrics?label=Release&color=6750A4" alt="最新版本"></a>
  <a href="https://steamcommunity.com/sharedfiles/filedetails/?id=3821567732"><img src="https://img.shields.io/badge/Steam-Workshop-1B2838?logo=steam&logoColor=white" alt="Steam 创意工坊"></a>
  <img src="https://img.shields.io/badge/SPW-1.20.0-3A7AFE" alt="目标 SPW 版本">
  <img src="https://img.shields.io/badge/Windows%20%2F%20Linux-0078D4" alt="Windows 和 Linux">
  <a href="LICENSE"><img src="https://img.shields.io/github/license/GaBoron/SPW-Lyrics?color=2E8B57" alt="MIT 许可证"></a>
</p>

<p align="center">
  <a href="https://github.com/GaBoron/SPW-Lyrics/releases/latest">下载插件</a> ·
  <a href="docs/使用说明.md">使用说明</a> ·
  <a href="docs/常见问题.md">常见问题</a> ·
  <a href="https://afdian.com/a/gaboron">赞助支持（爱发电）</a>
</p>

播放歌曲即可自动获取歌词；结果不合适时，可以在 SPW 内搜索、预览并手动选择。也可编辑歌曲标签、封面和内嵌歌词，或批量处理音乐库。

## ✨ 功能

| 需求 | 支持的操作 |
| --- | --- |
| 自动获取歌词 | 严格校验录音匹配（ID、ISRC、歌名、歌手、专辑、时长与版本），按实际歌词质量自动选择，支持保留本地歌词 |
| 选择与校正 | 手动搜索、预览、保存单曲选择及歌词延迟 |
| 编辑歌词与歌曲信息 | 导入在线信息和封面，编辑逐句、逐字歌词，写入 TTML、LRC、增强 LRC 或 SPL |
| 自动打轴 | 在打轴页为逐行歌词补齐逐字时间，或在批量管理中生成多首歌的草稿。Windows 支持 GPU 加速 |
| 逐字打轴 | 跟随 SPW 播放记录时间，支持分词、文本格式调整、输入延迟校准及频谱、波形辅助 |
| 批量管理 | 提前缓存歌词，批量写入所选音频标签、封面及指定格式和内容的内嵌歌词 |
| AMLL 互通 | 向 [AMLL into SPW](https://github.com/GaBoron/AMLL-into-SPW) 提供原始 TTML，保留来源中的声部、背景人声、翻译、音译和注音 |

支持的歌词来源和选择顺序见[使用说明](docs/使用说明.md#自动加载)。

## 📦 安装与开始使用

面向 **SPW 1.20.0 / Workshop API dev24 / JVM 25**。Windows 与 Linux 共用 `.spmod`，直接导入 SPW，无需解压或另装 JVM。仍在使用 SPW 1.19 / dev23 时，请下载 [v3.5.0](https://github.com/GaBoron/SPW-Lyrics/releases/tag/v3.5.0)。

1. 从 [Releases](https://github.com/GaBoron/SPW-Lyrics/releases/latest) 下载 `.spmod`，在 SPW「设置 → 创意工坊」中导入并启用。
2. 授予「读取曲库」权限；使用管理页面和播放器菜单时，还需「类变换」权限。
3. 播放歌曲即可自动加载。顶部「歌词管理」菜单可进入手动搜索、元数据编辑或批量管理；播放器「更多」保留搜索和编辑快捷入口。

本地音频的[频谱与波形分析](docs/使用说明.md#频谱与波形辅助)在 Windows 和 Linux x64 上开箱可用。自动加载和「缓存歌词」只写插件缓存；编辑页确认保存或批量「开始写入」会修改音频文件。

文档对应当前源码，安装包功能请以相应 [Release 说明](https://github.com/GaBoron/SPW-Lyrics/releases)为准。宿主更新后，界面接入可能需要适配。

## 📖 文档与帮助

- [使用说明](docs/使用说明.md)：选择歌词、编辑与打轴、批量管理、缓存和隐私。
- [隐私条款](docs/privacy.md)：网络访问、本机模型与数据处理、日志及可选匿名遥测说明。
- [常见问题](docs/常见问题.md)：入口缺失、匹配错误、显示与写入问题的恢复步骤。
- [开发与构建](docs/开发说明.md)：构建、架构边界、Hook 缓存、TTML 互通和诊断。
- [外部播放 API](docs/external-playback-api.md)：为网络音源和独立播放器接入歌曲、进度、歌词与控制。
- [当前歌词 API](docs/current-lyrics-api.md)：其他插件读取当前选中歌词、偏移与更新状态，或请求打开搜索、重新匹配。
- [本地歌词 API](docs/local-lyrics-api.md)：独立桌面歌词、壁纸等外部进程通过受令牌保护的本机 HTTP/SSE 读取当前歌词与播放状态。
- [API 接入示例](examples/README.md)：Local Lyrics API、Current Lyrics API 和 External Playback API 的最小完整示例。
- [问题反馈](https://github.com/GaBoron/SPW-Lyrics/issues)：附 SPW / 插件版本、复现步骤及相关异常。

## 📄 许可证

[MIT 许可证](LICENSE) · [第三方声明](THIRD_PARTY_NOTICES.md)

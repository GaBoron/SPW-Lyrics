<p align="center">
  <img src="docs/public/assets/spw-lyrics-logo.svg" width="160" height="160" alt="SPW Lyrics 图标">
</p>

<h1 align="center">SPW Lyrics</h1>

<p align="center">
  为 <a href="https://github.com/Moriafly/SPW">Salt Player for Windows（SPW）</a> 提供自动歌词匹配、歌词编辑与逐字打轴。
</p>

<p align="center"><a href="https://steamcommunity.com/sharedfiles/filedetails/?id=3821567732"><img src="docs/badges/workshop.svg" alt="创意工坊"></a> <a href="https://github.com/GaBoron/SPW-Lyrics/releases/tag/v5.1.0"><img src="docs/badges/release.svg" alt="v5.1.0"></a> <a href="https://gaboron.github.io/SPW-Lyrics/getting-started.html"><img src="docs/badges/spw-121.svg" alt="SPW 1.21.0"></a> <img src="docs/badges/windows-linux.svg" alt="Windows / Linux"> <a href="https://gaboron.github.io/SPW-Lyrics/getting-started.html"><img src="docs/badges/guide.svg" alt="使用指南"></a> <a href="https://gaboron.github.io/SPW-Lyrics/settings.html"><img src="docs/badges/sources.svg" alt="12 个词源"></a> <a href="https://gaboron.github.io/SPW-Lyrics/examples.html"><img src="docs/badges/sample.svg" alt="API 示例"></a> <a href="https://github.com/GaBoron/SPW-Lyrics/issues"><img src="docs/badges/issues.svg" alt="问题反馈"></a> <a href="https://afdian.com/a/gaboron"><img src="docs/badges/sponsor.svg" alt="赞助支持"></a> <a href="https://gaboron.github.io/SPW-Lyrics/license.html"><img src="docs/badges/mit.svg" alt="MIT"></a></p>

<p align="center">
  <strong><a href="https://gaboron.github.io/SPW-Lyrics/">项目文档</a></strong> · <a href="https://github.com/GaBoron/SPW-Lyrics/releases/latest">下载插件</a> · <a href="https://gaboron.github.io/SPW-Lyrics/faq.html">常见问题</a>
</p>

安装后正常播放即可自动加载歌词。通过歌词管理页面，还可以手动选择合适的歌词版本、制作逐字时间轴、编辑歌曲信息，或为整个音乐库补充歌词。

## 主要功能

### 自动匹配与手动搜索

- 从 12 个在线词源检索歌词，根据歌曲信息、录音版本和歌词质量自动选择合适的结果。
- 支持逐字、逐行和纯文本歌词；搜索过程中可将当前结果替换为质量更高的版本，并提前缓存后续歌曲。
- 支持优先使用插件歌词、仅补充本地缺失歌词或仅手动替换三种策略。
- 手动搜索可筛选、排序、预览候选，独立选择正文、翻译、音译，并为单曲调整歌词延迟。

### 元数据与歌词编辑

- 编辑歌曲标签、封面及内嵌歌词，从在线来源导入所需内容。
- 支持歌词格式转换、逐行逐字编辑、时间平移、注音、背景人声与对唱。
- 支持 TTML、LRC、增强 LRC、SPL 等格式的导入与写入，可保存为内嵌歌词或外置歌词文件。

### 逐字打轴

- 跟随歌曲手动录入逐字时间，配合频谱、波形、快捷键、倍速播放和输入延迟校准进行精细调整。
- 使用本地 AI 根据逐行歌词对齐歌声，生成逐字打轴草稿，支持人声分离、后台处理和结果校对。
- 自动打轴所需的推理运行库与模型在首次使用时下载，之后可离线使用。Windows x64 支持 GPU 加速，Linux x64 使用 CPU。

### 批量管理

- 面向整个曲库批量获取歌词、生成打轴草稿或补全标签、封面及内嵌歌词。
- 支持按歌曲状态筛选、选择写入范围、暂停、继续、重试及查看处理结果。

## 安装与使用

当前版本适配 **SPW 1.21.0（Workshop API dev25）**，Windows 与 Linux 共用同一插件包。

1. 在 [Steam 创意工坊](https://steamcommunity.com/sharedfiles/filedetails/?id=3821567732) 订阅插件，或从 [GitHub Releases](https://github.com/GaBoron/SPW-Lyrics/releases/latest) 下载 `.spmod` 文件，在 SPW「设置 → 创意工坊」中导入并启用。
2. 授予「读取曲库」权限。使用歌词管理页面和播放器菜单时，还需授予「类变换」权限。
3. 播放歌曲即可自动获取歌词。通过播放器「更多」菜单或主窗口「歌词管理」进入搜索、编辑与批量处理页面。

**[完整安装与使用指南](https://gaboron.github.io/SPW-Lyrics/getting-started.html)**

## 歌词来源

全部在线词源均可在模组设置中独立启用或关闭。

- **默认启用**：AMLL、QQ 音乐、酷狗音乐、网易云音乐。
- **按需启用**：LRCLIB、LunaBeat、Unison、汽水音乐、酷我音乐、Apple Music / lrc.red、PetitLyrics、LrcShare。

另支持 MusicBrainz 歌曲元数据查询。[了解词源与自动匹配规则](https://gaboron.github.io/SPW-Lyrics/settings.html)

## 插件联动

搭配 [AMLL into SPW](https://github.com/GaBoron/AMLL-into-SPW) 和 [SPW Island（灵动词岛）](https://github.com/GaBoron/SPW-island)，可在播放器与桌面歌词中共享当前歌词、逐字时间、翻译和音译等信息。各插件独立提供显示样式与动画。[联动使用指南](https://gaboron.github.io/SPW-Lyrics/connect.html)

SPW Lyrics 还提供以下接口供其他插件、播放器和桌面应用接入：

- [当前歌词 API](https://gaboron.github.io/SPW-Lyrics/current-lyrics-api.html)：读取当前歌词快照、结构化歌词及单曲偏移，调用搜索与匹配相关操作。
- [外部播放 API](https://gaboron.github.io/SPW-Lyrics/external-playback-api.html)：同步外部音源的曲目信息、播放进度与歌词。
- [本地歌词 API](https://gaboron.github.io/SPW-Lyrics/local-lyrics-api.html)：通过本机 HTTP / SSE 获取当前歌词和播放状态，适用于独立桌面歌词、动态壁纸等应用。

详见[接口接入与运行示例](https://gaboron.github.io/SPW-Lyrics/examples.html)。

## 文档与帮助

完整文档位于 **[SPW Lyrics 文档站](https://gaboron.github.io/SPW-Lyrics/)**。

- **使用指南**：[手动搜索与延迟](https://gaboron.github.io/SPW-Lyrics/search.html) · [标签、封面与歌词编辑](https://gaboron.github.io/SPW-Lyrics/edit.html) · [手动打轴](https://gaboron.github.io/SPW-Lyrics/timing.html) · [自动打轴](https://gaboron.github.io/SPW-Lyrics/auto.html) · [批量管理](https://gaboron.github.io/SPW-Lyrics/batch.html)
- **开发指南**：[构建与安装](https://gaboron.github.io/SPW-Lyrics/build.html) · [匹配流程](https://gaboron.github.io/SPW-Lyrics/pipeline.html) · [词源接入](https://gaboron.github.io/SPW-Lyrics/provider.html) · [打轴算法](https://gaboron.github.io/SPW-Lyrics/alignment.html) · [宿主接入](https://gaboron.github.io/SPW-Lyrics/host.html) · [回归检查](https://gaboron.github.io/SPW-Lyrics/checks.html)
- **问题排查**：[常见问题](https://gaboron.github.io/SPW-Lyrics/faq.html) · [本地数据与日志](https://gaboron.github.io/SPW-Lyrics/data.html) · [提交 Issue](https://github.com/GaBoron/SPW-Lyrics/issues)

插件的自动匹配与缓存不会修改音频文件。自动打轴与音频分析均在本机完成。了解数据访问和存储方式，请阅读[隐私条款](https://gaboron.github.io/SPW-Lyrics/privacy.html)。

## 相关项目

想在播放器之外整理音乐库？欢迎使用 **[Discarium](https://github.com/GaBoron/Discarium)**，独立的 Windows 音乐管理工具，支持音频标签编辑、在线歌词匹配、歌词格式转换与逐字打轴。 [下载安装](https://github.com/GaBoron/Discarium/releases/latest)

## 许可证

本项目采用 [MIT 许可证](https://gaboron.github.io/SPW-Lyrics/license.html)。第三方组件的许可与权利声明见[第三方声明](https://gaboron.github.io/SPW-Lyrics/notices.html)。

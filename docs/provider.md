# 接入一个新词源

先用 LRCLIB 跟一遍请求。它先返回一组可能的歌曲，等插件选定录音后再取歌词。把这两步分开，搜索列表就不用等每首歌的正文全部下载完。

## 第一步，确认输入和输出

打开 [LrclibProvider.kt](https://github.com/GaBoron/SPW-Lyrics/blob/main/src/main/kotlin/dev/gaboron/spwlyrics/provider/LrclibProvider.kt)，对照下面的接口阅读。`TrackQuery` 描述正在找的歌，`LyricsCandidate` 是平台返回的一条记录，`LyricsDocument` 才是能交给播放器的歌词。

<<< ../src/main/kotlin/dev/gaboron/spwlyrics/provider/LyricsProvider.kt{kotlin}

## 第二步，实现搜索和读取

1. 在 `domain/LyricsSource.kt` 增加来源，确定名称和能力。声明顺序影响列表显示，`priority` 只在质量与匹配条件相同时参与选择。只提供歌曲信息的服务参考 MusicBrainz。
2. 在 `provider` 下实现 `LyricsProvider`。`configurationStatus` 只检查本地配置。`search` 接收关键词和返回条数上限，尽量保留平台 ID、录音标识、版本名和时长。先核对平台用秒还是毫秒。
3. `fetch` 按候选 ID 取正文。在 `codec` 中解析平台格式，保留时间、声部和附加行。已有格式先找现成解析器。缺少翻译就留空，不从另一版拼接。
4. 如果手动搜索需要更广的结果，单独实现 `searchManual`。区分请求失败、返回空列表和找到歌曲但没有歌词。详情或封面需要额外请求时，按需实现 `metadata`。

## 第三步，接到设置和搜索页

沿着 `integration/PluginRuntime.kt` 中 `LrclibProvider` 的创建位置注册实例。对照 `src/main/resources/preference_config.json` 中的 `source_enabled_lrclib`，检查设置键、默认开关和显示名。再检查 `LyricsQualityRanking` 的派发顺序和提前结束条件。

切换开关后，核对自动缓存是否重新评估、手动选择是否保留。涉及新服务时，同步更新[来源说明](./settings.md)、[隐私条款](./privacy.md)和第三方声明。

## 第四步，用容易出错的情况验证

| 输入 | 应当看到的结果 |
| --- | --- |
| 同名同歌手，只有现场版可用 | 原曲与现场版冲突时不自动套用，允许用户手动判断 |
| 有歌曲 ID，正文为空 | 不把空正文记成成功歌词 |
| 服务超时，另一个来源正常 | 正常结果仍能显示 |
| 第一首歌的请求在切歌后返回 | 第二首的歌词保持不变 |

参考 `test/ExtendedProvidersChecks.kt` 构造离线响应，在 `RegressionChecks` 中接入检查。先跑[回归检查](./checks.md)，再在 SPW 单独开启该词源，验证真实搜索、预览、应用和撤销。

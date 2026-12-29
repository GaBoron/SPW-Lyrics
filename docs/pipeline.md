# 播放一首歌时，代码做了什么

以同一歌手的录音室版和现场版为例。即使现场版有逐字时间，也要先确认它是不是正在播放的录音。确认版本以后，才比较哪份歌词更完整。

## 从播放回调跟到显示

1. 从 `SpwLyricsPlugin` 和 `PluginRuntime` 找到启用时创建的对象。先记下当前歌曲的身份和这次启用的设置。
2. 在 `LyricsLoadCoordinator` 检查单曲选择、替换策略和缓存。没有发出请求时，从这里开始查。
3. 在 `LyricsResolver` 查看各平台返回的歌曲。`MatchEngine` 决定能否自动采用。若有歧义，保留给手动搜索。
4. 读取并解析歌词后，比较正文和时间。若第一份可靠结果稍后被替换，检查新结果的质量和来源。
5. 切歌时检查旧任务是否取消。最后在 `LyricsOutputRouter` 核对交给播放器的歌词和单曲偏移。

## 代码导航与数据流

Provider 负责与一个服务通信，codec 负责在歌词文件和程序内部的数据之间转换。

| 目录 | 职责 |
| --- | --- |
| [domain](https://github.com/GaBoron/SPW-Lyrics/tree/main/src/main/kotlin/dev/gaboron/spwlyrics/domain) | 曲目、候选、歌词模型、匹配和偏好规则 |
| [provider](https://github.com/GaBoron/SPW-Lyrics/tree/main/src/main/kotlin/dev/gaboron/spwlyrics/provider) | 来源协议、搜索、详情和网络失败处理 |
| [codec](https://github.com/GaBoron/SPW-Lyrics/tree/main/src/main/kotlin/dev/gaboron/spwlyrics/codec) | TTML / QRC / KRC / YRC / LRC 解析，编辑和输出格式转换 |
| [application](https://github.com/GaBoron/SPW-Lyrics/tree/main/src/main/kotlin/dev/gaboron/spwlyrics/application) | 自动与手动搜索、任务协调、选择、预缓存和批量处理 |
| [storage](https://github.com/GaBoron/SPW-Lyrics/tree/main/src/main/kotlin/dev/gaboron/spwlyrics/storage) | 缓存、单曲设置、音频标签及文件事务 |
| [integration](https://github.com/GaBoron/SPW-Lyrics/tree/main/src/main/kotlin/dev/gaboron/spwlyrics/integration) | SPW 接入、配置、工作区、Hook、播放与解码适配 |
| [localapi](https://github.com/GaBoron/SPW-Lyrics/tree/main/src/main/kotlin/dev/gaboron/spwlyrics/localapi) | 可选的本机只读 HTTP/SSE 服务（Local Lyrics API v1），基于 Jetty 12 Core |

新增来源实现 `LyricsProvider` 和所需 codec；平台协议放在 Provider 内，不依赖 SPW 回调或界面。

## 匹配、缓存与输出约束

- `MatchEngine.decide` 通过 `CandidateScore.passesAutomaticGate` 统一筛选录音。ISRC、本平台曲目 ID、录音版本冲突或时长偏差过大时直接淘汰。只在合格候选之间判断歧义，无法确定时留给用户手动选择。
- 每个来源先搜索元数据，确定录音后再读取歌词正文。`LyricsQualityRanking.compareQuality` 先比较是否有真实歌词、时间轴是否正常和正文是否完整，再比较逐字、逐行、纯文本及同类歌词的时间标记和附加内容。质量相同时依次比较录音标识、匹配分和 `LyricsSource.priority`。翻译和音译不跨来源拼接。
- `LyricsPreferences` 是一次解析的不可变快照，仅记录启用的来源开关；`selectionKey` 随开关集合变化而使自动缓存重新评估，单曲手动选择不被自动结果覆盖。
- `LyricsResolver` 分别限制前台自动搜索、预缓存和手动搜索的并发数（4、2、6）。自动搜索按 `LyricsQualityRanking.searchPriority` 派发任务，渐进返回可靠结果。`LyricsSelectionPolicy.canStopEarly` 根据最佳结果和剩余来源决定是否提前结束。
- `LyricsLoadCoordinator` 保留三种替换策略，复用有效缓存并渐进更新；失败结果不缓存。`LyricsResolutionTasks` 取消过期任务，交付前检查任务和歌曲身份。
- `LyricsPrecache` 按曲库顺序准备后续最多 3 首，复用同曲任务；它不是宿主播放队列预测。批量处理同样使用可靠匹配，跳过单曲手动选择，结果不触发当前播放刷新。
- `LocalTtmlLyricsLoader` 读取明确指定的已保存歌词，常规本地来源排序交给 SPW，不作为在线来源或在线失败。优先级见[使用说明](settings.md#本地歌词处理)。
- `FileLyricsCache` 保存文档、编码、模型版本及偏好标识，TTML 同时保存原始 XML；模型或编码版本不兼容时按需失效。`LyricsOutputRouter` 统一提供普通歌词与原始 TTML。

## 来源维护

各来源能力与要求见[自动加载](settings.md#自动加载)。维护协议时同时检查 HTTP 状态、业务错误和响应结构，隔离单个来源失败，并保留超时与取消：

- `AmllIndexStore` 查询全量原始索引，下载和刷新始终在后台进行；已有索引用于当前查询，首次无索引时也不等待网络下载，完成后通知搜索更新。索引有效期 6 小时，失败重试间隔为无文件时 30 秒、有文件时 5 分钟。
- `QqSearchClient` 协调多接口竞速、期限和取消，`QqSearchProtocol` 负责协议解析；TLS 回退仍校验证书和原始主机名。
- `CandidateMetadata` / `MetadataEnrichment` 按需补充候选详情，`OnlineMetadataImport` 只生成待确认的草稿。

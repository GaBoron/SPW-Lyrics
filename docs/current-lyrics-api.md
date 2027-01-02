# 当前歌词与快捷操作 API

面向需要读取当前歌词或打开歌词搜索的 SPW 插件。接口使用同 JVM 的 JMX 和 JDK 类型，不依赖 SPW Lyrics 的内部类或共享插件类加载器。音源插件发布播放状态请使用[外部播放 API](external-playback-api.md)。

独立运行的桌面应用请用[本地歌词 API](local-lyrics-api.md)。这里的读取和搜索操作必须在 SPW 所在的 Java 进程里执行。

## 最小接入

**先确认运行位置。** JVM 指 Java 虚拟机，SPW 和它加载的 Java 或 Kotlin 插件运行在同一个 JVM 中。JMX 在这里相当于 SPW 进程内部的查询入口。单独打开终端运行 Java 程序会创建另一个 JVM，即使电脑上的 SPW 正在播放，也查不到它的歌词。

### 第一步 · 把读取工具放进插件项目

将 [CurrentLyrics.java](https://github.com/GaBoron/SPW-Lyrics/blob/main/api/CurrentLyrics.java) 复制到调用插件的 `src/main/java/dev/gaboron/spw/api/`，需要 JDK 17。保留版权声明，并随插件附带本仓库的 [MIT 许可证](./license.md)。完整可编译示例见 [CurrentLyricsExample.java](https://github.com/GaBoron/SPW-Lyrics/blob/main/examples/current-lyrics-api/CurrentLyricsExample.java)。

如果项目主要用 Kotlin，也可以把 Java 文件放进同一模块的 Java 源码目录。保留文件里的 `package dev.gaboron.spw.api;`。编译器找不到 `CurrentLyrics` 时，先确认复制的是源码文件，并且当前模块会编译该目录。

### 第二步 · 读取一次歌词

下面是一个 Java 工具类。保存为 `LyricsReader.java`，放进调用方所在的包，在文件首行加上与调用方一致的 `package` 声明。然后在插件已有的刷新任务中调用 `LyricsReader.readBody()`。返回空字符串时，用空内容替换旧歌词，避免下一首还在加载时显示上一首。

```java
import dev.gaboron.spw.api.CurrentLyrics;

class LyricsReader {
    static String readBody() {
        var snapshot = CurrentLyrics.read();
        if (snapshot == null) return "";
        var lyrics = snapshot.lyrics();
        if (!lyrics.available() || !"ready".equals(lyrics.status())) return "";
        return lyrics.ttml().isEmpty() ? lyrics.spl() : lyrics.ttml();
    }
}
```

### 第三步 · 跟随切歌

第一次读取成功后，让插件的刷新任务继续调用读取方法。需要显示同步歌词时，请保留完整快照，按下面的顺序更新界面。上面的工具类只演示取正文。

| 读取结果 | 应做什么 |
| --- | --- |
| `CurrentLyrics.read()` 返回 `null` | 清空显示和缓存的歌曲身份，检查 Lyrics 是否启用 |
| 会话或曲目变了 | 丢弃上一首的异步结果，重新判断当前状态 |
| 状态为 `loading`、`empty` 等非 `ready` 值 | 清空旧歌词，继续等待下一次刷新 |
| `ready` 且 `updating=true` | 保留可用正文，等版本变化再更新 |
| 会话、曲目和快照版本都没变 | 可以跳过重复解析 |

在[完整示例](https://github.com/GaBoron/SPW-Lyrics/blob/main/examples/current-lyrics-api/CurrentLyricsExample.java)中，先看 `poll()` 如何比较版本，再看 `clearLyrics()` 如何清空当前结果。

- `available()` 在 `empty` 时也可能为真。判断能否显示歌词时要检查 `status`。
- 想分开显示原文、翻译和音译时，读取 `snapshot.lyrics().lines()` 中的 `text`、`translation`、`romanization`，不用根据行序猜测。

> [!NOTE]
> 独立运行 Java 示例时，进程中没有 SPW Lyrics，读取到 `null` 是预期结果。接入宿主后，播放一首已匹配歌词的歌，再切换到无歌词曲目，检查旧歌词是否清空。

helper 不创建线程、不缓存结果。调用方可在现有歌曲／歌词刷新任务中读取，并比较 `sessionId`、`trackRevision` 和 `revision`。收到 `null` 或非 `ready` 状态后，应清除之前的歌词。插件停用后端点注销，重新启用会生成不同的 `sessionId`。

## 快照与来源

读取的是已选中并交付播放的结果，不是搜索预览或预缓存。覆盖在线匹配、本地 TTML、已保存的内嵌歌词，以及 External Playback 外部音源。

交还 SPW 本地歌词时，仅提供本插件在当前歌曲加载回调中已经读到的本地内容；宿主管理、未经过本插件的歌词不会被猜测成当前结果。此时可能返回 `following_host`，正文为空。外部音源交还后读取该音源的原始歌词；租约失效、注销或交还播放后，立即以当前宿主歌曲重新判断，不保留旧外部歌词。

| `status` | 含义 |
| --- | --- |
| `ready` | 已有可用歌词 |
| `empty` | 明确的空歌词或纯音乐；正文为空，应清除旧歌词 |
| `loading` | 正在匹配，尚无可用正文 |
| `following_host` | 已交还原始来源，但没有可确认的正文 |
| `unavailable` | 当前结果已撤回或尚未建立 |

`updating=true` 表示仍有匹配或升级任务。它可以与 `ready` 同时出现，当前正文在升级完成前仍然有效。TTML 与 SPL 未叠加本 API 的单曲／外部来源偏移；正 `offsetMs` 表示延后显示。原文件自身的时间戳与 LRC offset 已在解析时处理。

## JMX v1 契约

端点为 `dev.gaboron.spw:type=Lyrics,version=1`。仅在同 JVM 的平台 MBeanServer 内注册，不启动网络 JMX 服务。

| 属性 | 类型 |
| --- | --- |
| `ProtocolVersion` | `Integer`，固定为 1 |
| `Active` | `Boolean`，停用时为 false |
| `SessionId` | `String`，本次启用的唯一身份 |
| `Snapshot` | `CompositeData` 或 `null`，一次读取包含身份、正文与状态 |

`Snapshot` 字段如下，字符串缺失值为空，未知时长为 0。

### 会话与曲目

| 字段 | JDK 类型与含义 |
| --- | --- |
| `sessionId` | `String`，端点启用身份 |
| `revision` | `Long`，快照内容或状态变化时递增 |
| `trackRevision`、`trackKey` | `Long`、`String`，歌曲身份令牌，操作时原样传回 |
| `trackId`、`path`、`title`、`artist`、`album` | `String`，当前歌曲标识与元数据 |
| `durationMs` | `Long`，时长（毫秒） |
| `playbackProvider`、`playbackUri`、`playbackSessionId`、`playbackObjectName` | `String`，外部音源完整身份；宿主歌曲为空 |
| `playbackTrackRevision` | `Long`，外部选曲序号；宿主歌曲为 0 |

### 歌词与来源

| 字段 | JDK 类型与含义 |
| --- | --- |
| `origin` | `String`：`plugin`、`host` 或 `external` |
| `source`、`sourceName` | `String`，歌词来源枚举标识与显示名称；无正文时为空 |
| `format` | `String`，`ttml`、`lrc`、`plain` 或 `empty`；无正文时为空 |
| `ttml`、`spl` | `String`，原始 TTML（如有）和普通／SPW 扩展 LRC；`plain` 时 SPL 为普通文本 |
| `lines` | `CompositeData[]`（`CurrentLyrics.Line`），结构化歌词行，详见下表 |
| `offsetMs` | `Long`，合并后的有效偏移，限制在 ±600000 毫秒 |
| `trackOffsetMs`、`sourceOffsetMs` | `Long`，单曲设置与外部原始来源的偏移分量 |
| `status`、`updating` | `String`、`Boolean`，见上表 |
| `updatedAtNanos` | `Long`，这次快照变化的同 JVM 单调时刻，不是租约 |
| `chorusStartMs`、`chorusEndMs` | `Long`，可选副歌起止时间（毫秒），未获取或不可用时为 `-1` |
| `chorusSource` | `String`，副歌时间来源标识（如 `NETEASE`），不可用时为空 |

### 结构化歌词行

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `startMs`、`endMs` | `Long` | 起止时间，未知为 `-1`，未叠加 `offsetMs` |
| `text` | `String` | 原文 |
| `translation` | `String` | 翻译 |
| `romanization` | `String` | 音译，包括中文谐音和空耳音译 |
| `background` | `Boolean` | 是否为背景人声 |
| `agent` | `String` | 声部标识 |

旧调用方按字段名读取时可安全忽略 `lines` 与副歌字段；使用 `CurrentLyrics.java` 时可通过 `snapshot.chorus()` 读取（`chorus.available()` 判断是否有效）。副歌时间作为独立可选元数据在后台异步解析并缓存，就绪后会递增 `revision`（不改变 `trackRevision`）。

切歌会改变身份令牌，包括经过加载回调的 A → B → A；元数据变化也可能使旧令牌失效。不要用 `trackKey` 单独判断异步工作的有效性。保存过的 `CompositeData`／Java record 是历史快照，调用方仍需继续读取以获知撤回或停用。

## 快捷操作

给插件加搜索按钮时，保存界面当前对应的快照，例如命名为 `displayed`。用户点击后调用 `CurrentLyrics.openSearch(displayed)`。如果已切歌，旧请求可能被拒绝，此时应重新读取并刷新界面。不要自动对下一首歌重试。

> [!WARNING]
> `CurrentLyrics.rematch(displayed)` 会清除当前曲目的手动或本地覆盖。只在用户明确选择恢复自动匹配时调用，日常刷新只需 `read()`。

下面是底层 JMX 操作签名。使用 Java 工具类时直接传快照即可。

```java
boolean openSearch(String sessionId, long trackRevision, String trackKey);
boolean rematch(String sessionId, long trackRevision, String trackKey);
```

- `openSearch`：请求打开当前歌曲的手动搜索并刷新目标。入口或类变换权限不可用时返回 `false`。
- `rematch`：撤回当前选曲，清除该曲手动／本地覆盖并重新自动匹配，与「恢复自动匹配」一致；不修改歌曲文件。

返回 `true` 表示已接受并排队，不保证找到歌词或窗口最终打开。入队及实际执行前都会校验完整令牌；期间切歌、外部租约失效或停用时丢弃请求。调用方无需、也不应反射内部 UI 类。

此端点不修改现有 AMLL TTML 接收端点或 External Playback v1 协议，也不提供第三方 Provider 动态注册。

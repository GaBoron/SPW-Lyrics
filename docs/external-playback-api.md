# 外部播放 API

面向开发 SPW 音源与播放器插件的作者。此接口把歌曲身份、播放进度和歌词交给 SPW Lyrics、AMLL into SPW、Dynamic Lyrics Island，支持网络音乐、电台及自定义播放器。

只需读取 SPW Lyrics 当前选中的歌词或调用搜索／重新匹配时，使用[当前歌词 API](current-lyrics-api.md)。

已经通过 SPW 播放接口提供歌曲和进度的插件会沿用宿主链路。持有私有播放器、未向宿主暴露这些信息的插件可通过此 API 补全。音源插件负责播放音频、切换播放所有权及暂停其他播放器。

例如，电台插件自己解码音频时，SPW 可能仍显示上一首本地歌曲。电台开始播放后，插件可以发布当前节目和进度，让歌词组件跟随电台。暂停时仍保留电台身份，退出电台时再交还给宿主。

如果你只想在独立程序中跟随 SPW 播放，请改用[本地歌词 API](local-lyrics-api.md)。

## 最小接入

将 [ExternalPlayback.java](https://github.com/GaBoron/SPW-Lyrics/blob/main/api/ExternalPlayback.java) 复制到音源插件的 `src/main/java/dev/gaboron/spw/api/`。该文件仅依赖 JDK 17，保留版权声明并随插件附带本仓库的 [MIT 许可证](./license.md)。完整可编译示例（含 `Controls`、`Extras`、异步 `publishLyrics`、心跳与交还）见 [ExternalPlaybackExample.java](https://github.com/GaBoron/SPW-Lyrics/blob/main/examples/external-playback-api/ExternalPlaybackExample.java)。

### 第一步 · 注册自己的音源

一个音源只创建一个 `ExternalPlayback` 实例，保存到插件字段中。切歌时复用它。如果只想发布歌曲和进度，可以先用单参数构造方法，暂时不用实现控制按钮和频谱。

在 Java 文件顶部导入 `import dev.gaboron.spw.api.ExternalPlayback;`，然后把下面的字段放到音源插件类里。假设插件类只在启用时创建一次。

```java
private final ExternalPlayback playback = new ExternalPlayback("example.radio");
```

把 `example.radio` 换成你自己的稳定标识。它标识整个音源。同一个音源播出的不同歌曲则靠下面的 URI 区分。

### 第二步 · 描述当前歌曲

在开始播放的回调里创建曲目信息。这里的 180 秒要写成 180000 毫秒。

```java
var track = new ExternalPlayback.Track(
    "urn:example:track:123", "示例歌曲", "示例歌手",
    "示例专辑", "", 180_000L
);
```

六个参数依次为曲目标识、歌名、歌手、专辑、封面地址和时长。没有封面就传空字符串，未知时长传 `0L`。实际接入时把当前 `track` 保存到插件字段中，暂停和交还回调也要用到它。换歌时更新这个字段。

### 第三步 · 从开始播放到交还

下面各行代表**不同时间发生的操作**，请分别放入对应的回调。假设音量为 80%，播放速度为 1 倍。

```java
// 开始播放
playback.publish(track, true, true, 0L, 80, 1.0);

// 播放到 30 秒时暂停，仍由这个音源提供歌词
playback.publish(track, true, false, 30_000L, 80, 1.0);

// 持有播放权期间定期调用，暂停时也要继续
playback.touch();

// 切回宿主时停止定时更新，交还播放权
playback.publish(track, false, false, 30_000L, 80, 1.0);

// 插件退出时注销
playback.close();
```

> [!IMPORTANT]
> `active` 回答“现在该跟随哪个播放器”，`playing` 回答“进度是否在走”。如果一暂停就把 `active` 设为 `false`，歌词组件就会切回宿主。

### 第四步 · 验证播放权

| 操作 | active | playing | 预期结果 |
| --- | --- | --- | --- |
| 开始播放电台 | true | true | 歌词组件跟随电台，进度推进 |
| 暂停电台，保持心跳 20 秒 | true | false | 仍显示电台曲目，进度不动 |
| 恢复播放 | true | true | 从播放器实际位置继续 |
| 切回 SPW | false | false | 歌词组件重新读取宿主曲目 |

这些调用只报告状态。真正的播放、暂停和跳转仍由音源完成。比如用户拖到 45 秒，音源完成跳转后，再用实际位置调用 `publish`。

### 为什么需要心跳

音源暂停时可能很久没有新进度。定期调用 `touch()` 表示音源仍在运行，这样即使没有新的播放事件，歌词也会留在当前曲目上。

`publish(track, active, playing, positionMs, volumePercent, playbackSpeed)` 在元数据、进度或播放状态变化时调用。`active` 表示本机当前选择这个来源，暂停时保持 `active=true`、`playing=false`。

交还播放时发布 `active=false`。音源插件可使用已有 ticker 每秒 `publish` 或 `touch`，两次调用间隔应小于等于 5 秒。helper 自身不创建后台任务。

`touch()` 刷新租约并保留进度采样时间。停止更新超过 15 秒、失活或注销后，歌词插件恢复宿主来源。

过期后再次 `publish` 或 `touch` 会作为新的激活，递增 `trackRevision`、清空旧歌词并重设激活时刻。`close()` 可重复调用，注销失败时可再次尝试。

> [!TIP]
> 暂停一会儿就跳回本地歌曲时，先看定时任务是否也跟着暂停了。暂停期间仍要每隔至多 5 秒调用一次 `touch()` 或 `publish(...)`。交还时先停掉任务，避免后续回调继续发布旧状态。

## 歌曲身份与元数据

### 来源注册

provider ID 长度为 1–128，字符范围为英文字母、数字、点、下划线和连字符，首字符为字母或数字。每个 ID 在同一 SPW 进程中注册一个实例。

### 录音 ID

可选快照字段 `recordingIds` 类型为 `String[]`，最多 32 项，每项格式为 `平台键=录音ID`，例如 `spotifyId=0123456789ABCDEFGHIJKL`。键使用 AMLL 索引的平台名，首字符为英文字母，后续允许字母、数字、下划线、点和连字符，最长 64 位，忽略大小写且不可重复。值区分大小写且最长 255 位。只填写当前录音的公开 ID，不要传歌单、专辑或账号 ID。缺省时继续按元数据匹配。精确 ID 可辅助确认不同语言的歌手名，仍会检查曲名、版本、时长和歧义，手动选择优先。

### 曲目标识

`uri` 是每个歌曲条目稳定的绝对标识，最长 2048 字符。可使用 `urn:example:track:123`。它会参与歌词缓存身份，应去除账号凭据、查询参数和片段。带签名的播放 URL 保留在音源自己的播放器中。

### 元数据与取值范围

`title`、`artist`、`album` 各最长 4096 字符，未知值使用空字符串。`coverUrl` 可为空，或提供无用户名和密码的 HTTP(S) 图片地址，最长 4096 字符。

时长和进度使用毫秒，范围为 0–一年。时长 0 表示未知；已知时长时进度会被限制在时长内。音量范围为 0–100，有限播放倍率范围为 0.1–8。

### 选曲与缓存

helper 每次注册生成新的会话 ID。URI 变化和 `active` 切换会递增 `trackRevision` 并清空该曲歌词。标题、歌手、时长与封面补全只递增普通 `revision`，会话身份保持稳定。

重播同一条目、希望重新建立选曲身份时，可先发布 `active=false` 再激活。同一 URI 的元数据修改代表补全同一录音；不同录音应使用不同的稳定 URI，以保持歌词缓存隔离。

异步加载歌词时捕获 `var expected = source.identity()`，完成后调用 `source.publishLyrics(expected, lyrics)`。条目或会话已经切换时返回 `false`，包括快速 A → B → A 切换。同步代码可直接调用 `setSourceLyrics(lyrics)`，传入 `null` 清除来源歌词。

## 接入控制

控制是可选能力。未提供回调或不支持的动作返回 `false`。`Controls` 在来源锁内执行，应立即完成校验或投递到已有命令队列。异步后端在实际执行前再次检查 `isCurrent(expected)`，避免排队期间切歌或交接后执行旧命令；完整实现见 [ExternalPlaybackExample.java](https://github.com/GaBoron/SPW-Lyrics/blob/main/examples/external-playback-api/ExternalPlaybackExample.java)。返回 `true` 表示接受请求，最终播放状态由后续 `publish` 确认。

| 动作 | `value` |
| --- | --- |
| `play`、`pause`、`previous`、`next` | 0 |
| `seek` | 目标毫秒，限制在有效进度范围内 |
| `volume` | 0–100 |
| `mode` | 0 顺序播放、1 列表循环、2 单曲循环、3 随机播放 |
| `queue` | 播放指定的后续条目，传入该条目的正整数令牌 |

### 可选播放能力

调用 `publish(track, active, playing, positionMs, volumePercent, playbackSpeed, ids, mode)` 可同时发布录音 ID 映射与已生效的播放顺序。快照 `playbackMode` 的字符串按上表顺序依次为 `sequential`、`repeatAll`、`repeatOne` 和 `shuffle`。缺失、空串或未知值均表示不支持。状态以来源回报为准。

第三个构造参数 `ExternalPlayback.Extras` 可提供两项独立能力。快照中的 `queueAvailable` 和 `spectrumAvailable` 为布尔值，默认关闭。

插件可直接实现以下 JMX 方法，参数与控制接口的前三项相同，身份失效或尚无数据时返回 `null`。回调在来源锁内执行，仅返回内存快照或触发异步刷新。

#### 播放队列

`String[][] queue(String sessionId, long trackRevision, String uri)` 返回实际播放顺序中的后续歌曲，最多 500 行。每行为十进制令牌、曲名、歌手。令牌是正 long，队列变化时应使旧令牌失效，重复歌曲也应有独立令牌。空数组表示没有后续歌曲。

#### 频谱

`Object[] spectrum(String sessionId, long trackRevision, String uri)` 返回采样率 Integer 和线性 FFT 幅值 float[]，可选第三项为短窗口幅值 float[]。采样率 8000–384000 Hz，每个数组 16–32768 项，数值必须有限且非负。仅在播放并显示频谱时按需读取，暂停或无人读取时应释放分析资源。

## 来源歌词与匹配结果

来源原始歌词通过 `setSourceLyrics` 或身份防护的 `publishLyrics` 发布。SPW Lyrics 根据用户的自动替换策略使用、补全或替换它们，`clearLyrics` 撤回其提供的替换并恢复原始歌词。

`Lyrics(format, content, spl, offsetMs)` 的格式范围为 `ttml`、`lrc`、`empty`。`content` 与 `spl` 各最多 200 万字符，偏移范围为 ±600000 毫秒。正偏移使歌词出现时间后移。

- `lrc` 的 `content` 保存原始歌词，`spl` 保存可供渲染的 LRC / SPW 扩展 LRC。普通 LRC 可直接使用相同内容，`Lyrics.lrc` 会自动填写两个字段。
- `ttml` 的 `content` 保存 TTML，`spl` 提供相同歌词的 LRC / SPW 扩展 LRC。AMLL 优先读取 TTML，灵动岛读取 `spl`。仅提供 TTML 时，灵动岛等待 SPW Lyrics 补全 `spl` 后显示歌词。
- `empty` 使用空的 `content` 和 `spl`，表示明确选择空歌词或纯音乐。`null` 表示来源暂未提供歌词，可触发缺失歌词匹配。

逐字 SPW 扩展 LRC 示例。相同起始时间的后续行表示翻译，行末方括号表示结束时间。

```text
[00:01.000]<00:01.000>第<00:01.500>一句[00:03.000]
[00:01.000]First line[00:03.000]
```

## JMX v1 契约

跨插件调用通过同一 JVM 的 `ManagementFactory.getPlatformMBeanServer()` 完成。数据仅使用 JDK 基础类型与 `CompositeData`，各插件可独立打包 helper，无需共享插件类加载器。

### 发现与选择

新来源注册名称为 `dev.gaboron.spw:type=ExternalPlayback,version=1,provider=<quoted ID>`，其中 ID 使用 `ObjectName.quote`。消费者查询该类型与版本的所有 MBean，并兼容没有 `provider` 属性的旧单例名称。

消费者验证 `ProtocolVersion=1`，读取 `active=true`、身份有效且租约有效的快照。当多个来源同时激活时，按 `activatedAtNanos` 最大者选择，值相同则按 ObjectName 的 canonical name 排序选最大者。

缺少该字段的旧来源按 0 处理。

完整身份由端点名称、provider、sessionId、trackRevision、URI 组成。取得快照后，歌词与控制调用必须继续使用捕获的端点与身份。旧单例缺少 `updatedAtNanos` 时沿用原有生命周期处理。

### 属性

| 属性 | 类型与含义 |
| --- | --- |
| `ProtocolVersion` | `int`，固定为 1 |
| `Snapshot` | `CompositeData`，字段见下表 |
| `SourceLyrics` | 原始来源歌词，缺失时为 `null`；旧来源可省略此属性 |
| `Lyrics` | 当前选中结果，存在 SPW Lyrics 替换时返回替换歌词，否则返回原始来源歌词 |

| Snapshot 字段 | JDK 类型 | 含义 |
| --- | --- | --- |
| `provider`、`sessionId`、`uri` | `String` | 来源、会话及条目标识 |
| `revision`、`trackRevision` | `Long` | 状态更新序号与选曲序号 |
| `active`、`playing` | `Boolean` | 本机来源所有权与正在播放状态 |
| `title`、`artist`、`album`、`coverUrl` | `String` | 元数据，未知时为空 |
| `durationMs`、`positionMs` | `Long` | 时长及采样时刻的进度 |
| `sampledAtNanos` | `Long` | 同 JVM `System.nanoTime()` 的进度采样时刻 |
| `volumePercent` | `Integer` | 音量 0–100 |
| `playbackSpeed` | `Double` | 播放倍率；旧来源缺失时按 1 处理 |
| `activatedAtNanos` | `Long` | 最近一次 inactive → active 的单调时刻 |
| `updatedAtNanos` | `Long` | 最近发布或心跳时刻，超过 15 秒失效 |

播放中按 `positionMs + elapsedMs × playbackSpeed` 外推进度，并限制在已知时长内。暂停时使用采样进度。

两个歌词属性均使用 `CompositeData`，包含 `sessionId: String`、`trackRevision: Long`、`uri: String`、`format: String`、`content: String`、`spl: String`、`offsetMs: Long`、`revision: Long`。原始歌词和选中歌词的 revision 分别单调递增。

### 操作

```java
boolean control(String sessionId, long trackRevision, String uri, String command, long value);
boolean submitLyrics(String sessionId, long trackRevision, String uri,
    String format, String content, String spl, long offsetMs);
boolean clearLyrics(String sessionId, long trackRevision, String uri);
```

每个操作在来源锁内核对活跃租约与完整曲目身份，过期或不匹配时返回 `false`。`submitLyrics` 设置歌词替换，`clearLyrics` 清除替换并恢复来源原始歌词。消费者通过操作签名兼容旧来源已有的播放控制及身份跳转方法。

来源卸载时关闭 publisher。注销前 helper 核对会话身份，仅释放自己注册的端点。主动切换到其他来源时，原来源应及时发布 `active=false`，并停止自己的音频。

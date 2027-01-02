# 本地歌词 API (Local Lyrics API v1)

面向独立桌面歌词软件、动态壁纸等**跨进程**客户端的只读 HTTP/SSE 接口，无需引入专有 SDK 或依赖 SPW 插件类加载器。

同 JVM 内的 SPW 插件请继续使用 [当前歌词 API（JMX）](current-lyrics-api.md)；外部音源插件发布播放状态请使用 [外部播放 API（JMX）](external-playback-api.md)。本接口开关**不影响**现有 JMX 协议。

## 快速上手

**第一次接入的目标**是让终端显示 SPW 正在播放的歌名，再让它跟着你切歌。只需在运行 SPW 的电脑上打开 PowerShell。下面的命令可以在任意目录运行，无需下载源码。

| 想做什么 | 请求 | 请求结束后 |
| --- | --- | --- |
| 点击按钮查看歌词 | `GET /v1/current` | 返回一次数据，程序可以退出 |
| 桌面歌词跟随播放 | `GET /v1/events` | 连接保持打开，持续读取消息 |

### 第一步 · 开启服务

订阅时直接连接 `GET /v1/events`。订阅成功时就会收到完整数据，无需先请求一次 `/current`。

1. 打开「设置 → 创意工坊 → 模组设置 → SPW Lyrics」。
2. 开启「允许外部应用读取歌词」（默认关闭）。开关状态保存在 `spw-lyrics.json`。
3. 点击「本地歌词 API 设置」，查看本地地址、配置端口（默认 `47831`，范围 `1024–65535`），并复制或重新生成随机访问令牌。

### 第二步 · 读取正在播放的歌曲

在 SPW 播放一首有歌词的歌，在 PowerShell 中逐行运行以下命令。改过端口时，请把第一行换成设置页显示的地址。

```powershell
$base = 'http://127.0.0.1:47831'
$token = Read-Host '粘贴本地歌词 API 令牌'
$headers = @{ Authorization = "Bearer $token" }
$s = Invoke-RestMethod "$base/v1/current" -Headers $headers
$s.track.title
$s.lyrics.status
$s.lyrics.spl
```

运行到 `Read-Host` 时粘贴设置页复制的令牌并按回车。令牌相当于本机访问密码，请勿把它贴到问题反馈、截图或源代码中。新开终端后要重新设置变量。

例如播放《示例歌曲》时，前两行可能是：

```text
示例歌曲
ready
```

后面是歌词正文。只想看歌名时可以单独输入 `$s.track.title`。变量 `$s` 保存的是上次请求的结果，切歌后需要重新执行请求才能看到变化。

收到 `ready` 时可读取整首歌词，需要原始 TTML 时看 `$s.lyrics.ttml`。若 `active` 为 `false`，当前没有曲目；若状态为 `loading`，稍后重新请求或继续下面的订阅。

> [!TIP]
> 遇到 `401` 请重新复制令牌，遇到 `403` 请检查地址是否用了 `localhost` 代替 `127.0.0.1`。

### 第三步 · 实时跟随播放

在同一个 PowerShell 窗口中运行以下命令，试着暂停、继续播放，再切换歌曲。按 Ctrl+C 结束订阅。

```powershell
curl.exe -N -H "Authorization: Bearer $token" "$base/v1/events"
```

这是一个持续返回数据的 HTTP 请求（SSE）。看每条消息的 `event:` 判断类型，`data:` 后面是 JSON。

- 连接或切歌时收到 `snapshot`（完整快照），用它替换本地保存的歌曲、歌词和播放状态。
- 暂停或跳转时收到 `playback`，只更新播放进度和状态，保留原来的歌词。
- 正常播放时没有连续的进度消息。比如收到 30 秒的位置后，按 1 倍速播放 2 秒，客户端就可以显示 32 秒处的歌词。`: heartbeat` 是服务端用来确认连接仍在的心跳注释，不含歌词。

### 第四步 · 验证自己的客户端

| 在 SPW 中操作 | 客户端应有的表现 |
| --- | --- |
| 开始订阅时歌曲已经播放到一半 | 立即显示当前歌曲，进度从收到的位置开始 |
| 暂停 5 秒再继续 | 暂停期间进度停住，恢复时从原位置继续 |
| 拖到另一段 | 用新位置替换旧进度，保留歌词正文 |
| 从 A 切到 B，再切回 A | 识别两次切换，加载期间不残留上一首的歌词 |
| 关闭本地 API 再开启 | 断开时清空显示，重连后用第一份快照恢复 |

如果用自己的代码订阅，请用支持**流式读取**的 HTTP 客户端。逐行读取响应，遇到空行才处理一条完整事件。跳过以 `:` 开头的注释，将同一条事件的 `data:` 内容按行拼接后再解析 JSON。不要等整个响应结束才读取，否则正常播放时程序会一直等待。

## 最小接入示例

完整的零依赖客户端与 `curl` 快速验证见 [运行示例](./examples.md) 及 [examples/local-lyrics-api/client.py](https://github.com/GaBoron/SPW-Lyrics/blob/main/examples/local-lyrics-api/client.py)。

> [!NOTE]
> 原生 `EventSource` 无法自定义 `Authorization` 请求头，请使用支持请求头的 HTTP 流客户端。

## 如何使用返回值

1. 先看 `active` 和 `track`，切歌或停止时清除上一首的显示。
2. 看 `lyrics.status` 决定有没有可用正文。`ready` 和 `updating=true` 可以同时出现，此时继续显示现有歌词。
3. 按时间轴找当前句。比如某句从 10 秒开始，`offsetMs=200` 时应在播放到 10.2 秒时显示。

## `GET /v1/current` 快照格式

所有时间字段单位均为**毫秒**。`track` 在无当前曲目或已停止播放时为 `null`。

<details>
<summary>查看完整快照 JSON</summary>

```json
{
  "protocolVersion": 1,
  "sessionId": "5d29c8a4-4f2d-4d6e-9b7a-0b2f0e9c2c10",
  "revision": 12,
  "trackRevision": 3,
  "active": true,
  "identity": {
    "sessionId": "5d29c8a4-4f2d-4d6e-9b7a-0b2f0e9c2c10",
    "trackRevision": 3,
    "trackKey": "c8f1...sha256..."
  },
  "track": {
    "title": "示例歌曲",
    "artist": "歌手 A / 歌手 B",
    "artists": ["歌手 A", "歌手 B"],
    "album": "示例专辑",
    "durationMs": 215000
  },
  "playback": {
    "state": "playing",
    "playing": true,
    "positionMs": 54320,
    "playbackRate": 1.0,
    "sampledAtMs": 1766566104000
  },
  "lyrics": {
    "available": true,
    "status": "ready",
    "updating": false,
    "origin": "plugin",
    "source": "AMLL",
    "sourceName": "AMLL TTML DB",
    "format": "ttml",
    "ttml": "<tt ...>...</tt>",
    "spl": "[00:01.000]<00:01.000>第<00:01.500>一句[00:03.000]\n[00:01.000]First line",
    "offsetMs": 200,
    "trackOffsetMs": 200,
    "sourceOffsetMs": 0
  },
  "chorus": {
    "startMs": 80615,
    "endMs": 115684,
    "source": "NETEASE"
  },
  "emittedAtMs": 1766566104000
}
```

</details>

### 字段说明

#### 会话与曲目

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `protocolVersion` | `int` | 协议版本，固定为 `1` |
| `sessionId` | `string` | 本次插件启用的唯一会话 ID；插件重启或重新启用会变化 |
| `revision` | `long` | 完整快照版本号；曲目、元数据、歌词、来源、偏移、状态或启停变化时单调递增 |
| `trackRevision` | `long` | 曲目切换版本号；切歌（含 A → B → A）、开始或停止播放时递增 |
| `active` | `boolean` | 是否有当前曲目（`false` 时 `track` 为 `null`，必须清空显示） |
| `identity.trackKey` | `string` | 不透明的 SHA-256 曲目身份哈希，不含本地路径或 URI |
| `track.artist` / `track.artists` | `string` / `string[]` | 拼接后的歌手文本与拆分数组 |
| `track.durationMs` | `long` | 曲目时长（毫秒），未知为 `0` |

#### 播放状态

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `playback.state` | `string` | `playing`、`paused`、`buffering`、`ended`、`stopped` |
| `playback.playing` | `boolean` | 当前是否处于播放推进状态 |
| `playback.positionMs` | `long` | `sampledAtMs` 时刻的播放进度（毫秒） |
| `playback.playbackRate` | `double` | 播放倍率，未知时回退为 `1.0` |
| `playback.sampledAtMs` | `long` | 进度采样对应的 Unix 毫秒时间戳 |

#### 歌词正文与偏移

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `lyrics.available` | `boolean` | 仅当 `status == "ready"`（存在可渲染歌词正文）时为 `true` |
| `lyrics.status` | `string` | 见下表 |
| `lyrics.updating` | `boolean` | 是否仍有匹配或升级任务进行中；可与 `ready` 同时为 `true`，升级完成前当前正文仍有效 |
| `lyrics.origin` | `string` | `plugin`（插件选中）、`host`（宿主本地）、`external`（外部播放来源），无正文或停止时为空 |
| `lyrics.source` / `sourceName` | `string` | 歌词来源标识与显示名称；无正文时为空 |
| `lyrics.format` | `string` | `ttml`、`lrc`、`plain`、`empty`；无正文时为空 |
| `lyrics.ttml` | `string` | 原始 TTML XML（若有），保留逐字时间轴、声部、背景人声、翻译、音译与注音，未叠加本接口偏移 |
| `lyrics.spl` | `string` | SPW 编码歌词（逐字扩展 LRC / 普通 LRC / 纯文本），未叠加本接口偏移 |
| `lyrics.offsetMs` | `long` | 生效偏移（`trackOffsetMs + sourceOffsetMs`，限制在 ±600000 ms）；**正值表示延后显示** |
| `lyrics.trackOffsetMs` / `sourceOffsetMs` | `long` | 单曲设置偏移与外部来源偏移分量 |
| `chorus` | `object \| null` | 可选的歌曲副歌起止时间元数据（`startMs`、`endMs`、`source`），未匹配或不可用时为 `null` |
| `emittedAtMs` | `long` | 生成本快照时的 Unix 毫秒时间戳 |

### `lyrics.status` 与状态处理

| `status` | 含义 | 客户端要求 |
| --- | --- | --- |
| `ready` | 已有可用歌词正文 | 按 `ttml`（优先）或 `spl` 渲染，**仅应用一次** `offsetMs` |
| `instrumental` | 明确识别为纯音乐（`ttml`/`spl` 为空） | 清除上一首的歌词，可展示纯音乐提示 |
| `empty` | 明确的空歌词（`ttml`/`spl` 为空） | 清除上一首的歌词 |
| `loading` | 正在匹配或加载，尚无可用正文 | 清除上一首的歌词，可展示加载态 |
| `following_host` | 已交还宿主或外部来源，但本插件没有可确认的正文 | 清除上一首的歌词 |
| `unavailable` | 无歌词、已撤回或已停止播放 | 清除上一首的歌词 |

偏移只应用一次：`ttml` 与 `spl` 均未预叠加 `offsetMs`（文件自带的 LRC `[offset:]` 已在解析阶段处理）。不要同时对 `ttml` 或 `spl` 再叠加 `trackOffsetMs`。

## `GET /v1/events` SSE 实时订阅

建立连接后服务端立即发送：

1. `retry: 3000`
2. 完整 `event: snapshot`（携带当前曲目、播放与歌词）

之后仅在状态真正变化时推送事件，不会逐帧推送进度：

| 事件名 | 触发时机 | 载荷 |
| --- | --- | --- |
| `snapshot` | 初始连接、切歌、元数据变化、歌词内容/格式/来源/偏移/状态变化、撤回、停止播放 | 与 `GET /v1/current` 相同的完整 JSON |
| `playback` | 播放/暂停、播放状态变化、倍速变化、跳转、进度漂移 ≥ 250 ms 的校准 | 轻量 JSON，不含 `ttml`、`spl` 与曲目详情 |
| `: heartbeat` | 空闲超过 15 秒时的 SSE 注释行 | 无（保活与断线检测） |

每条事件带标准 `id: <sessionId>:<revision>:<playbackRevision>`。

### `playback` 轻量事件格式

<details>
<summary>查看播放事件 JSON</summary>

```json
{
  "protocolVersion": 1,
  "sessionId": "5d29c8a4-4f2d-4d6e-9b7a-0b2f0e9c2c10",
  "revision": 12,
  "trackRevision": 3,
  "trackKey": "c8f1...sha256...",
  "playbackRevision": 19,
  "state": "playing",
  "playing": true,
  "positionMs": 92500,
  "playbackRate": 1.0,
  "durationMs": 215000,
  "reason": "seek",
  "sampledAtMs": 1766566142000
}
```

</details>

`reason` 取值：`play`、`pause`、`state`、`rate`、`seek`、`sync`。

## 客户端时间同步

服务端不会逐帧发送进度。客户端在本地渲染循环中按最近一次 `snapshot.playback` 或 `playback` 事件外推当前进度：

```text
if playing && state == "playing":
    nowPos = positionMs + max(0, nowEpochMs - sampledAtMs) * playbackRate
else:
    nowPos = positionMs

if durationMs > 0:
    nowPos = clamp(nowPos, 0, durationMs)
else:
    nowPos = max(0, nowPos)
```

计算歌词高亮时间时，仅应用一次偏移：

```text
effectiveLyricTimeMs = nowPos - lyrics.offsetMs
```

（正 `offsetMs` 表示歌词延后出现。）

## 身份、Revision 与重连语义

例如从 A 切到 B 又切回 A，歌名和曲目标识都与第一次相同。靠 `trackRevision` 才能区分两次播放，避免把第一次请求的结果误用到当前播放。

- **会话变更**：`sessionId` 改变时代表插件已重启，客户端应丢弃旧缓存并用新快照重置状态。
- **快照去重与乱序保护**：在同一 `sessionId` 下，忽略 `revision` 小于当前已应用值的 `snapshot`；忽略 `revision` 与当前不一致或 `playbackRevision` 小于当前已应用值的 `playback`。
- **切歌识别**：判断是否为同一首歌曲应同时比较 `sessionId`、`trackRevision` 与 `trackKey`，不要只比较 `trackKey`（A → B → A 或 A → 停止 → A 都会递增 `trackRevision`）。
- **断线重连**：断线期间应清空当前显示状态。连接断开后按服务端 `retry: 3000` 退避重连；每次重连服务端都会立即推送最新完整 `snapshot`（`Last-Event-ID` 会被安全忽略）。

  关闭再开启本地 API 服务时，`sessionId` 可能保持不变，但新服务的 `playbackRevision` 会从头计数，因此每次 SSE 重连成功时应重置 `playbackRevision`，并将收到的首个完整 `snapshot` 作为新基线。

## 开启与安全配置

端口与访问令牌独立保存在[数据根目录](./data.md#本地缓存)的 `本地歌词API.properties` 中，不会写入 `spw-lyrics.json` 或插件日志。Linux 下创建或更新文件时会将权限设为 `0600`。

安全约束：

- **仅绑定 `127.0.0.1`**：不监听 `0.0.0.0`、`::` 或局域网地址；`Host` 请求头必须精确为 `127.0.0.1:<端口>`。
- **Bearer 鉴权**：所有请求必须携带唯一的请求头 `Authorization: Bearer <令牌>`。不支持通过 URL 查询参数传令牌，携带任何查询参数都会返回 `400`。
- **不开放通配 CORS**：不返回 `Access-Control-Allow-Origin`，`OPTIONS` 请求返回 `405`。
- **只读与脱敏**：仅提供 `GET /v1/current` 与 `GET /v1/events`。不提供搜索、播放控制、文件操作或配置读写；响应不包含本地文件路径、`trackId`、`playbackUri` 或内部 MBean 名称。
- **即时停用与令牌轮换**：关闭开关或停用插件会立即停止监听并断开所有 SSE 订阅。点击「重新生成」会立即使旧令牌失效并断开现有 SSE 连接。
- **端口冲突隔离**：若端口被其他程序占用，设置页状态栏和提示会报告冲突并指导更换端口；插件本身的歌词加载和 JMX 接口不受影响。

## 接口一览

| 方法与路径 | 说明 | Content-Type |
| --- | --- | --- |
| `GET /v1/current` | 返回当前完整快照 JSON | `application/json; charset=utf-8` |
| `GET /v1/events` | 建立 SSE 实时订阅，连接时立即发送完整快照 | `text/event-stream; charset=utf-8` |

公共响应头包含 `Cache-Control: no-store`（SSE 为 `no-cache, no-store`）、`X-Content-Type-Options: nosniff`、`Vary: Authorization`。

### 常见问题

| 现象 | 先检查什么 |
| --- | --- |
| 连接被拒绝，连 HTTP 状态码都没有 | 在设置页确认服务已启动，端口与命令一致。地址应是运行 SPW 的这台电脑上的 `127.0.0.1` |
| 能看到歌名，读不到歌词 | 查看 `$s.lyrics.status`，用一首在 SPW 中能看到歌词的歌曲重试 |
| 订阅后终端一直不返回提示符 | 收到第一条快照后保持连接是正常现象，按暂停验证是否收到事件 |
| 重置令牌后无法重连 | 重新复制令牌，更新请求头，再建立连接 |
| curl 能读，浏览器页面读不到 | 检查跨域和自定义请求头限制，先用上方安全约束核对接入方式 |

### 错误码

错误响应均为 JSON：`{"error":"<code>","message":"<说明>"}`。

| HTTP 状态 | `error` | 触发条件 |
| --- | --- | --- |
| `400` | `bad_request` | 携带 URL 查询参数（请勿将令牌放在 URL 中）或 `GET` 请求包含请求体 |
| `401` | `unauthorized` | 缺少、重复或无效的 `Authorization: Bearer` 令牌（附 `WWW-Authenticate: Bearer`） |
| `403` | `forbidden_host` | `Host` 请求头不是精确的 `127.0.0.1:<端口>` |
| `404` | `not_found` | 未知路径（仅在鉴权通过后返回） |
| `405` | `method_not_allowed` | 非 `GET` 请求（含 `OPTIONS`，返回 `Allow: GET`） |
| `413` | `payload_too_large` | `Content-Length` 超过请求体上限 |
| `429` | `too_many_connections` | 同时在线的 SSE 订阅达到上限（默认 8 个） |
| `431` | — | 请求头超过 8 KiB（由 HTTP 层直接拒绝） |
| `503` | `service_unavailable` | 服务正在关闭或暂不可用 |

## 限制与性能保护

- 全局最大并发 TCP 连接：32；最大并发 SSE 订阅：8。
- 最大请求头：8 KiB；`GET` 不接受请求体。
- 单个 SSE 客户端待发送积压上限：32 帧或 4 MiB；新 `snapshot` 会合并替代旧未发送的 `snapshot`/`playback`，连续未发送 `playback` 只保留最新一条；写超时 10 秒或仍超出上限时主动断开该慢客户端，不影响其他订阅者、播放或 UI。
- SSE 服务端心跳间隔 15 秒，空闲超时 60 秒。

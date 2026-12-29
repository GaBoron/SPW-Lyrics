# SPW Lyrics API 示例

先判断程序在哪里运行。独立进程通过 HTTP 读取一次状态，或通过 SSE 持续接收更新。运行在同一个 Java 进程里的插件通过 JMX 交换数据。协议字段、错误码与限制请以对应规范文档为准。

| 场景 | API | 规范文档 | 示例 |
| --- | --- | --- | --- |
| 外部应用读取歌词 | HTTP/SSE | [本地歌词](./local-lyrics-api.md) | [Python](https://github.com/GaBoron/SPW-Lyrics/blob/main/examples/local-lyrics-api/client.py) |
| 插件读取歌词、搜索或重新匹配 | JMX | [当前歌词](./current-lyrics-api.md) | [Java](https://github.com/GaBoron/SPW-Lyrics/blob/main/examples/current-lyrics-api/CurrentLyricsExample.java) |
| 音源发布状态与歌词 | JMX | [外部播放](./external-playback-api.md) | [Java](https://github.com/GaBoron/SPW-Lyrics/blob/main/examples/external-playback-api/ExternalPlaybackExample.java) |

## 运行前准备

- 只想用命令查看歌词，可以直接打开终端，跳到下面的 curl 示例。
- 要运行仓库里的 Python 或 Java 文件，请先下载仓库并解压，或者克隆到本地。打开同时包含 `api`、`docs` 和 `examples` 的文件夹，在这里启动 PowerShell。
- Python 和 Java 示例可以单独运行，只安装你要用的那一种环境即可。以下命令分别检查脚本路径、Python、Java 运行环境和 Java 编译器。

```powershell
Test-Path ./examples/local-lyrics-api/client.py
python --version
java -version
javac -version
```

第一条应返回 `True`。如果是 `False`，先检查终端是否进入了仓库根目录。运行 Python 示例使用 Python 3，Windows 上只有 `py` 命令时可将下文的 `python` 换成 `py -3`。Java 示例需要 JDK 17 或更高版本，只有 `java` 而找不到 `javac` 时请检查 JDK 安装和 PATH。

## Local Lyrics API v1（跨进程 HTTP/SSE）

先在 SPW Lyrics 设置中开启「允许外部应用读取歌词」，并在「本地歌词 API 设置」获取端口（默认 `47831`）与随机令牌。

### curl 快速验证

先在 SPW 播放一首有歌词的歌曲。按终端类型选一组命令，逐行运行。自定义端口时，请替换两条地址中的 `47831`。令牌只填设置页复制的内容，无需再加 `Bearer` 前缀。

#### PowerShell

```powershell
$env:SPW_LOCAL_API_TOKEN = Read-Host '粘贴令牌并按回车'
curl.exe -H "Authorization: Bearer $env:SPW_LOCAL_API_TOKEN" http://127.0.0.1:47831/v1/current
curl.exe -N -H "Authorization: Bearer $env:SPW_LOCAL_API_TOKEN" http://127.0.0.1:47831/v1/events
```

#### Bash

```bash
read -rsp '粘贴令牌并按回车: ' SPW_LOCAL_API_TOKEN; echo
export SPW_LOCAL_API_TOKEN
curl -sS -H "Authorization: Bearer $SPW_LOCAL_API_TOKEN" http://127.0.0.1:47831/v1/current
curl -N -sS -H "Authorization: Bearer $SPW_LOCAL_API_TOKEN" http://127.0.0.1:47831/v1/events
```

第一条 curl 命令返回一次 JSON 后退出。第二条会保持连接，先返回完整快照，再等待播放变化。试着暂停或切歌，观察 `playback` 和 `snapshot` 的区别。按 Ctrl+C 退出后再运行 Python 示例。

### 运行 Python 完整示例（仅标准库，零第三方依赖）

```powershell
$env:SPW_LOCAL_API_TOKEN = Read-Host '粘贴令牌并按回车'
# 可选：$env:SPW_LOCAL_API_PORT = "47831"
python examples/local-lyrics-api/client.py --once   # 单次读取 GET /v1/current
python examples/local-lyrics-api/client.py          # 持续订阅 GET /v1/events
```

### 看懂 Python 输出

示例会输出歌曲、格式和长度等摘要。以下节选使用[协议文档](./local-lyrics-api.md)里的示例数据，实际歌曲和数字随播放变化。

```text
[snapshot] rev=12 trackRev=3 示例歌曲 - 歌手 A / 歌手 B | format=ttml len=16 offsetMs=200 updating=False pos=54320ms
[playback] reason=seek state=playing pos=92500ms rate=1.0
```

- `[snapshot]` 表示收到了完整状态。`--once` 模式输出一次后就会退出。
- `[playback]` 表示收到播放变化，例子中的 `seek` 表示跳转。持续订阅时按 Ctrl+C 停止。
- `[clear]` 表示客户端清空了显示。先看后面的状态；若为 `disconnected`，检查 SPW 和本地服务是否仍在运行。
- `[http-error] status=401` 表示令牌未通过验证。重新在**当前终端**设置变量，然后再启动脚本。

## JMX API v1（JDK 17+，同 JVM SPW 插件）

接入插件时将 [api/CurrentLyrics.java](https://github.com/GaBoron/SPW-Lyrics/blob/main/api/CurrentLyrics.java) 或 [api/ExternalPlayback.java](https://github.com/GaBoron/SPW-Lyrics/blob/main/api/ExternalPlayback.java) 复制到自己项目的 `src/main/java/dev/gaboron/spw/api/`，保留版权声明并附带 [MIT 许可证](./license.md)。

> [!NOTE]
> 独立运行只能验证示例逻辑。要读取正在播放的歌曲，请把调用代码放进 SPW 插件中。

在仓库根目录运行所选示例的两条命令。第一条编译源码，成功时通常没有输出；第二条运行编译后的类。如果第一条报错，请先解决编译错误。

```powershell
# Current Lyrics API 示例
javac -encoding UTF-8 --release 17 -d "$env:TEMP\spw-api-examples" api/CurrentLyrics.java examples/current-lyrics-api/CurrentLyricsExample.java
java -cp "$env:TEMP\spw-api-examples" CurrentLyricsExample

# External Playback API 示例
javac -encoding UTF-8 --release 17 -d "$env:TEMP\spw-api-examples" api/ExternalPlayback.java examples/external-playback-api/ExternalPlaybackExample.java
java -cp "$env:TEMP\spw-api-examples" ExternalPlaybackExample
```

| 示例 | 独立运行的预期输出 | 下一步 |
| --- | --- | --- |
| `CurrentLyricsExample` | `[clear] status=unavailable` | 在插件刷新任务中调用 [读取逻辑](./current-lyrics-api.md#最小接入) |
| `ExternalPlaybackExample` | 以 `Published identity:` 开头的身份信息 | 把[发布与交还](./external-playback-api.md#最小接入)接到音源实际的播放回调 |

外部播放示例会在自己的进程里注册 JMX 对象，演示状态发布和交还，退出时注销。运行后 SPW 没有切歌是正常的。

### 读取结构化歌词与绑定按钮

[CurrentLyricsExample.java](https://github.com/GaBoron/SPW-Lyrics/blob/main/examples/current-lyrics-api/CurrentLyricsExample.java) 中的 `printLines` 分别读取原文、翻译、音译、声部和起止时间。以下三处调用共用一个实例。把它们放进对应回调，避免在刷新时反复触发搜索。

```java
// 插件创建时保存为字段
private final CurrentLyricsExample reader = new CurrentLyricsExample();

// 由现有的刷新任务调用
void onRefresh() { reader.poll(); }

// 仅在用户点击搜索时调用
boolean onSearchClick() { return reader.openSearchForCurrent(); }

// 仅在用户确认清除手动或本地覆盖并恢复自动匹配后调用
boolean onRematchConfirmed() { return reader.rematchCurrent(); }
```

两个按钮返回 `true` 表示请求已入队。独立运行没有宿主端点，无法在 SPW 打开窗口。切歌后请求被拒绝时，先刷新界面，别对新歌自动重试。

### 让调用方和音源在同一进程里通信

运行 [PlaybackExchangeExample.java](https://github.com/GaBoron/SPW-Lyrics/blob/main/examples/external-playback-api/PlaybackExchangeExample.java) 即可观察完整交换过程，不需要启动 SPW。

```powershell
javac -encoding UTF-8 --release 17 -d "$env:TEMP\spw-api-examples" api/ExternalPlayback.java examples/external-playback-api/PlaybackExchangeExample.java
java -cp "$env:TEMP\spw-api-examples" PlaybackExchangeExample
```

| 看哪里 | 能看到什么 |
| --- | --- |
| `main` | 模拟音源发布曲目，用 `setSourceLyrics` 设置已有的 LRC。异步取词时参考另一个示例中的 `identity` 和 `publishLyrics` |
| `connect` | 通过 JMX 检查协议版本，读取快照，用同一份快照的会话、选曲序号和 URI 发起请求 |
| `show` | 先读到音源原文，提交 TTML 后读到匹配结果，撤回后再次读到原文 |
| `Extras` | 读取模拟频谱（48000 Hz、16 个点）和后续歌曲，使用队列令牌 101 点歌 |
| `log` | 打印播放、暂停、跳转、音量、模式、队列、上一首和下一首共 8 条控制请求 |

示例固定连接自己注册的音源。控制回调只记录参数，不会真的切歌。真实播放器处理命令时请参考 [ExternalPlaybackExample.java](https://github.com/GaBoron/SPW-Lyrics/blob/main/examples/external-playback-api/ExternalPlaybackExample.java) 的 `handleControl` 和 `applyControl`，在切歌后重新读取身份。

### 选用哪个构造方法

同一个音源只选一种注册方式。下面的 `controls` 是控制回调，`extras` 提供队列或频谱。

```java
new ExternalPlayback("example.player");                   // 仅发布状态
new ExternalPlayback("example.player", controls);         // 同时接收控制命令
new ExternalPlayback("example.player", controls, extras); // 额外提供队列或频谱
```

实际使用时保存返回的实例，退出时调用 `close()`。不要把三行连续执行。

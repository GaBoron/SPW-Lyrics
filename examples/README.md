# SPW Lyrics API 示例

本目录提供三种接口的最小完整接入示例。协议字段、错误码与限制请以对应规范文档为准。

| 场景 | API | 规范文档 | 示例 |
| --- | --- | --- | --- |
| 外部应用读取歌词 | HTTP/SSE | [本地歌词](../docs/local-lyrics-api.md) | [Python](local-lyrics-api/client.py) |
| 插件读取歌词、搜索或重新匹配 | JMX | [当前歌词](../docs/current-lyrics-api.md) | [Java](current-lyrics-api/CurrentLyricsExample.java) |
| 音源发布状态与歌词 | JMX | [外部播放](../docs/external-playback-api.md) | [Java](external-playback-api/ExternalPlaybackExample.java) |

## Local Lyrics API v1（跨进程 HTTP/SSE）

先在 SPW Lyrics 设置中开启「允许外部应用读取歌词」，并在「本地歌词 API 设置」获取端口（默认 `47831`）与随机令牌。

### curl 快速验证

#### PowerShell

```powershell
$env:SPW_LOCAL_API_TOKEN = "<你的令牌>"
curl.exe -H "Authorization: Bearer $env:SPW_LOCAL_API_TOKEN" http://127.0.0.1:47831/v1/current
curl.exe -N -H "Authorization: Bearer $env:SPW_LOCAL_API_TOKEN" http://127.0.0.1:47831/v1/events
```

#### Bash

```bash
export SPW_LOCAL_API_TOKEN="<你的令牌>"
curl -sS -H "Authorization: Bearer $SPW_LOCAL_API_TOKEN" http://127.0.0.1:47831/v1/current
curl -N -sS -H "Authorization: Bearer $SPW_LOCAL_API_TOKEN" http://127.0.0.1:47831/v1/events
```

第一条 curl 命令返回一次 JSON 后退出。第二条会保持连接，先返回完整快照，再等待播放变化。试着暂停或切歌，观察 `playback` 和 `snapshot` 的区别。按 Ctrl+C 退出后再运行 Python 示例。

### 运行 Python 完整示例（仅标准库，零第三方依赖）

```powershell
$env:SPW_LOCAL_API_TOKEN = "<你的令牌>"
# 可选：$env:SPW_LOCAL_API_PORT = "47831"
python examples/local-lyrics-api/client.py --once   # 单次读取 GET /v1/current
python examples/local-lyrics-api/client.py          # 持续订阅 GET /v1/events
```

## JMX API v1（JDK 17+，同 JVM SPW 插件）

接入插件时将 [api/CurrentLyrics.java](../api/CurrentLyrics.java) 或 [api/ExternalPlayback.java](../api/ExternalPlayback.java) 复制到自己项目的 `src/main/java/dev/gaboron/spw/api/`，保留版权声明并附带 [MIT 许可证](../LICENSE)。

> [!NOTE]
> 独立运行只能验证示例逻辑。要读取正在播放的歌曲，请把调用代码放进 SPW 插件中。

在仓库根目录直接编译并运行示例（需 JDK 17+）：

```powershell
# Current Lyrics API 示例
javac --release 17 -d "$env:TEMP\spw-api-examples" api/CurrentLyrics.java examples/current-lyrics-api/CurrentLyricsExample.java
java -cp "$env:TEMP\spw-api-examples" CurrentLyricsExample

# External Playback API 示例
javac --release 17 -d "$env:TEMP\spw-api-examples" api/ExternalPlayback.java examples/external-playback-api/ExternalPlaybackExample.java
java -cp "$env:TEMP\spw-api-examples" ExternalPlaybackExample
```

独立进程运行示例时不会连接到 SPW 宿主，因此 `CurrentLyricsExample` 会输出空状态并清除歌词；`ExternalPlaybackExample` 会在当前进程内注册 MBean、演示发布/控制/心跳/交还并干净注销。

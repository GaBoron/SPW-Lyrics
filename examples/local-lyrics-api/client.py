"""本地歌词 API v1 示例，只使用 Python 标准库。

先按 examples/README.md 设置令牌，再从 main() 开始读。
加 --once 可读取一次；默认持续订阅，按 Ctrl+C 退出。
"""

from __future__ import annotations

import json
import os
import sys
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from typing import Any


@dataclass
class ClientState:
    # 会话标识区分插件的不同启动；三个序号分别跟踪快照、切歌和播放变化。
    session_id: str = ""
    revision: int = -1
    track_revision: int = -1
    track_key: str = ""
    playback_revision: int = -1
    # 播放进度是一份带采样时间的记录。收到下一条消息前，用本机时钟推算进度。
    active: bool = False
    playing: bool = False
    playback_state: str = "stopped"
    position_ms: int = 0
    playback_rate: float = 1.0
    duration_ms: int = 0
    sampled_at_ms: int = 0
    offset_ms: int = 0
    lyrics_available: bool = False
    lyrics_status: str = "unavailable"


def estimate_position_ms(state: ClientState, now_epoch_ms: int) -> int:
    # 只有播放中才推进时间。例如经过 2 秒、倍速为 1.5，进度应增加 3000 毫秒。
    if state.playing and state.playback_state == "playing":
        elapsed_ms = max(0, now_epoch_ms - state.sampled_at_ms)
        position = int(state.position_ms + elapsed_ms * state.playback_rate)
    else:
        position = state.position_ms
    # 未知时长用 0 表示，此时只限制下界，否则进度会一直卡在 0。
    if state.duration_ms > 0:
        return max(0, min(position, state.duration_ms))
    return max(0, position)


def effective_lyric_time_ms(state: ClientState, now_epoch_ms: int) -> int:
    # 偏移只扣一次。比如偏移为 +200 毫秒，播放到 1200 毫秒时才显示第 1000 毫秒的歌词。
    return estimate_position_ms(state, now_epoch_ms) - state.offset_ms


def clear_state(state: ClientState, reason: str) -> None:
    # 断线时清除旧曲目，避免重连期间继续显示或推进旧歌词。
    was_visible = state.active or state.lyrics_available or state.session_id != ""
    state.session_id = ""
    state.revision = -1
    state.track_revision = -1
    state.track_key = ""
    state.playback_revision = -1
    state.active = False
    state.playing = False
    state.playback_state = "stopped"
    state.position_ms = 0
    state.playback_rate = 1.0
    state.duration_ms = 0
    state.sampled_at_ms = 0
    state.offset_ms = 0
    state.lyrics_available = False
    state.lyrics_status = reason
    if was_visible:
        print(f"[clear] status={reason}")


def apply_snapshot(state: ClientState, payload: dict[str, Any], reset_baseline: bool = False) -> None:
    session_id = str(payload.get("sessionId", ""))
    revision = int(payload.get("revision", -1))
    # 同一会话内忽略迟到的旧快照。重连后的第一份快照始终有效。
    if not reset_baseline and session_id == state.session_id and revision < state.revision:
        return

    # 本地服务重启时会话可能不变，但播放序号可以从头开始。
    if reset_baseline or session_id != state.session_id:
        state.playback_revision = -1

    identity = payload.get("identity") or {}
    # 停止播放时 track 可以为 null，读取歌名之前先检查 active。
    track = payload.get("track")
    playback = payload.get("playback") or {}
    lyrics = payload.get("lyrics") or {}

    state.session_id = session_id
    state.revision = revision
    state.track_revision = int(payload.get("trackRevision", 0))
    state.track_key = str(identity.get("trackKey", ""))
    state.active = bool(payload.get("active", False)) and track is not None
    state.playback_state = str(playback.get("state", "stopped"))
    state.playing = bool(playback.get("playing", False))
    state.position_ms = int(playback.get("positionMs", 0))
    state.playback_rate = float(playback.get("playbackRate", 1.0))
    state.duration_ms = int((track or {}).get("durationMs", 0))
    state.sampled_at_ms = int(playback.get("sampledAtMs", 0))
    state.offset_ms = int(lyrics.get("offsetMs", 0))
    state.lyrics_available = bool(lyrics.get("available", False))
    state.lyrics_status = str(lyrics.get("status", "unavailable"))

    # 实际应用可在这里清空歌词控件。示例只向终端输出状态。
    if not state.active or not state.lyrics_available:
        print(f"[clear] rev={revision} trackRev={state.track_revision} status={state.lyrics_status}")
        return

    title = track.get("title", "")
    artist = track.get("artist", "")
    fmt = lyrics.get("format", "")
    # 想取整首歌词就看 body。优先保留原始 TTML，缺少时再用 SPL。
    body = lyrics.get("ttml") or lyrics.get("spl") or ""
    # 仍在匹配更好的版本时，当前正文可以继续使用。
    updating = bool(lyrics.get("updating", False))
    print(
        f"[snapshot] rev={revision} trackRev={state.track_revision} "
        f"{title} - {artist} | format={fmt} len={len(body)} "
        f"offsetMs={state.offset_ms} updating={updating} pos={state.position_ms}ms"
    )


def apply_playback(state: ClientState, payload: dict[str, Any]) -> None:
    # 先确认播放事件属于当前快照。A 切到 B 再回到 A，歌名相同，选曲序号却不同。
    if payload.get("sessionId") != state.session_id:
        return
    if int(payload.get("revision", -1)) != state.revision:
        return
    if int(payload.get("trackRevision", -1)) != state.track_revision:
        return
    pb_rev = int(payload.get("playbackRevision", -1))
    # 拖动进度条可能让位置变小，判断消息新旧要看序号，不能比较播放位置。
    if pb_rev < state.playback_revision:
        return

    # 播放事件不重复发送歌词，只更新时钟和播放状态。
    state.playback_revision = pb_rev
    state.playback_state = str(payload.get("state", state.playback_state))
    state.playing = bool(payload.get("playing", state.playing))
    state.position_ms = int(payload.get("positionMs", state.position_ms))
    state.playback_rate = float(payload.get("playbackRate", state.playback_rate))
    state.duration_ms = int(payload.get("durationMs", state.duration_ms))
    state.sampled_at_ms = int(payload.get("sampledAtMs", state.sampled_at_ms))

    lyric_time = effective_lyric_time_ms(state, int(time.time() * 1000))
    print(
        f"[playback] reason={payload.get('reason')} state={state.playback_state} "
        f"pos={state.position_ms}ms rate={state.playback_rate} lyricTime={lyric_time}ms"
    )


def fetch_current(base_url: str, token: str, state: ClientState) -> None:
    # 令牌放在请求头里。一次性请求会主动结束，可以一次读完整个响应。
    req = urllib.request.Request(
        f"{base_url}/v1/current",
        headers={"Authorization": f"Bearer {token}", "Accept": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=5) as resp:
        apply_snapshot(state, json.loads(resp.read().decode("utf-8")))


def read_events(response):
    """把 SSE 响应按空行拆成消息，返回事件名与内容；名称为 None 时，内容是重连等待秒数。"""
    event_name = "message"
    data_lines = []
    for raw in response:
        line = raw.decode("utf-8").rstrip("\r\n")
        if line.startswith(":"):
            # 心跳只是保活注释，不是 JSON，也不会引起歌词变化。
            continue
        if line.startswith("retry:"):
            # 服务端建议的重连间隔以毫秒为单位，可以单独出现在事件之外。
            value = line[6:].strip()
            if value.isdigit():
                yield None, int(value) / 1000.0
        elif line.startswith("event:"):
            event_name = line[6:].strip()
        elif line.startswith("data:"):
            data_lines.append(line[5:].lstrip(" "))
        elif line == "":
            # 一条消息可能有多行 data，读到空行才算收齐。
            if data_lines:
                yield event_name, "\n".join(data_lines)
            event_name = "message"
            data_lines.clear()


def subscribe_events(base_url: str, token: str, state: ClientState) -> None:
    retry_sec = 3.0
    while True:
        req = urllib.request.Request(
            f"{base_url}/v1/events",
            headers={"Authorization": f"Bearer {token}", "Accept": "text/event-stream"},
        )
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                # 每次连接都会收到完整快照。收到之前先忽略没有曲目上下文的播放变化。
                awaiting_snapshot = True
                for name, data in read_events(resp):
                    if name is None:
                        retry_sec = max(1.0, data)
                    elif name == "snapshot":
                        apply_snapshot(state, json.loads(data), reset_baseline=awaiting_snapshot)
                        awaiting_snapshot = False
                    elif name == "playback" and not awaiting_snapshot:
                        apply_playback(state, json.loads(data))
        except urllib.error.HTTPError as err:
            clear_state(state, "disconnected")
            print(f"[http-error] status={err.code}", file=sys.stderr)
            # 令牌或地址有误时停止重试，修正设置后再运行。
            if err.code in (401, 403):
                return
        except (OSError, ValueError) as err:
            clear_state(state, "disconnected")
            print(f"[reconnect] {err}", file=sys.stderr)
        else:
            # 服务端正常关闭连接时也要清屏，例如用户关闭了本地 API。
            clear_state(state, "disconnected")

        # 等待后再连接，避免服务尚未启动时不断发请求。
        time.sleep(retry_sec)


def main() -> int:
    # 从启动脚本的终端读取配置，避免把个人令牌写进源码。
    token = os.environ.get("SPW_LOCAL_API_TOKEN", "").strip()
    if not token:
        print("请先设置环境变量 SPW_LOCAL_API_TOKEN。", file=sys.stderr)
        return 1
    port = int(os.environ.get("SPW_LOCAL_API_PORT", "47831"))
    base_url = f"http://127.0.0.1:{port}"
    state = ClientState()
    try:
        if "--once" in sys.argv[1:]:
            fetch_current(base_url, token, state)
        else:
            subscribe_events(base_url, token, state)
    except urllib.error.HTTPError as err:
        print(f"[http-error] status={err.code}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 0
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

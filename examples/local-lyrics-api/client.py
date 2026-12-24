"""Minimal complete Local Lyrics API v1 client (Python 3 stdlib only)."""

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
    session_id: str = ""
    revision: int = -1
    track_revision: int = -1
    track_key: str = ""
    playback_revision: int = -1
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
    if state.playing and state.playback_state == "playing":
        elapsed_ms = max(0, now_epoch_ms - state.sampled_at_ms)
        position = int(state.position_ms + elapsed_ms * state.playback_rate)
    else:
        position = state.position_ms
    if state.duration_ms > 0:
        return max(0, min(position, state.duration_ms))
    return max(0, position)


def effective_lyric_time_ms(state: ClientState, now_epoch_ms: int) -> int:
    # Apply offsetMs exactly once during rendering; positive offset delays lyrics.
    return estimate_position_ms(state, now_epoch_ms) - state.offset_ms


def clear_state(state: ClientState, reason: str) -> None:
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
    if not reset_baseline and session_id == state.session_id and revision < state.revision:
        return

    if reset_baseline or session_id != state.session_id:
        state.playback_revision = -1

    identity = payload.get("identity") or {}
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

    if not state.active or not state.lyrics_available:
        print(f"[clear] rev={revision} trackRev={state.track_revision} status={state.lyrics_status}")
        return

    title = track.get("title", "")
    artist = track.get("artist", "")
    fmt = lyrics.get("format", "")
    body = lyrics.get("ttml") or lyrics.get("spl") or ""
    updating = bool(lyrics.get("updating", False))
    print(
        f"[snapshot] rev={revision} trackRev={state.track_revision} "
        f"{title} - {artist} | format={fmt} len={len(body)} "
        f"offsetMs={state.offset_ms} updating={updating} pos={state.position_ms}ms"
    )


def apply_playback(state: ClientState, payload: dict[str, Any]) -> None:
    if payload.get("sessionId") != state.session_id:
        return
    if int(payload.get("revision", -1)) != state.revision:
        return
    if int(payload.get("trackRevision", -1)) != state.track_revision:
        return
    pb_rev = int(payload.get("playbackRevision", -1))
    if pb_rev < state.playback_revision:
        return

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
    req = urllib.request.Request(
        f"{base_url}/v1/current",
        headers={"Authorization": f"Bearer {token}", "Accept": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=5) as resp:
        apply_snapshot(state, json.loads(resp.read().decode("utf-8")))


def subscribe_events(base_url: str, token: str, state: ClientState) -> None:
    retry_sec = 3.0
    while True:
        req = urllib.request.Request(
            f"{base_url}/v1/events",
            headers={"Authorization": f"Bearer {token}", "Accept": "text/event-stream"},
        )
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                # Local API restarts can keep sessionId while resetting playbackRevision to 0.
                state.playback_revision = -1
                awaiting_baseline = True
                event_name = "message"
                data_lines: list[str] = []
                while True:
                    raw = resp.readline()
                    if not raw:
                        break
                    line = raw.decode("utf-8").rstrip("\r\n")
                    if line == "":
                        if data_lines:
                            data = json.loads("\n".join(data_lines))
                            if event_name == "snapshot":
                                apply_snapshot(state, data, reset_baseline=awaiting_baseline)
                                awaiting_baseline = False
                            elif event_name == "playback" and not awaiting_baseline:
                                apply_playback(state, data)
                        event_name = "message"
                        data_lines.clear()
                    elif line.startswith(":"):
                        continue  # Heartbeat comment
                    elif line.startswith("retry:"):
                        value = line[6:].strip()
                        if value.isdigit():
                            retry_sec = max(1.0, int(value) / 1000.0)
                    elif line.startswith("event:"):
                        event_name = line[6:].strip()
                    elif line.startswith("data:"):
                        data_lines.append(line[5:].lstrip(" "))
        except urllib.error.HTTPError as err:
            clear_state(state, "disconnected")
            print(f"[http-error] status={err.code}", file=sys.stderr)
            if err.code in (401, 403):
                return
        except (OSError, ValueError) as err:
            clear_state(state, "disconnected")
            print(f"[reconnect] {err}", file=sys.stderr)
        else:
            clear_state(state, "disconnected")

        time.sleep(retry_sec)


def main() -> int:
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

"""Decode a synthetic FLAC with the same minimal binary the manager provisions."""

import base64
import platform
import shutil
import sys
from pathlib import Path

import numpy as np
import pytest

from spw_lyrics_worker.audio import decode_audio_pcm


def test_bundled_decoder_without_system_ffmpeg(tmp_path, monkeypatch):
    if platform.machine().lower() not in ("x86_64", "amd64") or sys.platform not in ("linux", "win32"):
        pytest.skip("no bundled decoder on this platform")
    root = Path(__file__).resolve().parents[4]
    relative = "windows-x64/ffmpeg.exe" if sys.platform == "win32" else "linux-x64/ffmpeg"
    source = root / "src/main/resources/native/ffmpeg" / relative
    decoder = tmp_path / source.name
    shutil.copyfile(source, decoder)
    decoder.chmod(0o700)
    monkeypatch.delenv("FFMPEG_PATH", raising=False)
    monkeypatch.setenv("PATH", "")
    monkeypatch.setenv("SPW_LT_BUNDLED_FFMPEG", str(decoder))

    # 10 ms, 1 kHz sine, mono 16 kHz. No encoder or audio library needed at test time.
    audio = tmp_path / "tone sample.flac"
    audio.write_bytes(base64.b64decode(
        "ZkxhQwAAACIEgASAAAB7AAB7A+gA8AAAAKBzTzzeDdWonA+ZvqGLta/ihAAADgYAAABmZm1wZWcA"
        "AAAA//hlCACfIU4AAAYfC1AOxw//DscLUAYf5jI3gTyd441oXW9LgVu+tQBc/1MgRhmiPRef6mQI"
        "wzRHovP9TIEYZoj0Xn+pkCMM0R6Lz/UyBGGaI9F5/qZAjDNEei8/1MgRhmiPRef6mQIwzRHovP9T"
        "IEYZoj0Xn+pkCC7m"
    ))
    pcm = decode_audio_pcm(audio, target_sr=16000, channels=1)
    assert pcm.dtype == np.float32
    assert pcm.shape == (1, 160)
    assert pcm[0, 4] == 4095 / 32768
    assert pcm[0, 12] == -4095 / 32768

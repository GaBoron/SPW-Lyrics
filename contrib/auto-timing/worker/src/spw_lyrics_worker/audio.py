"""Offline audio decoding (via FFmpeg pipe or stdlib wave) and resampling utilities."""

from __future__ import annotations

import os
import shutil
import subprocess
import wave
from pathlib import Path

import numpy as np
from scipy.signal import resample_poly


def find_ffmpeg() -> str | None:
    explicit = os.environ.get("FFMPEG_PATH", "").strip()
    if explicit and Path(explicit).is_file():
        return explicit
    bundled = os.environ.get("SPW_LT_BUNDLED_FFMPEG")
    if bundled and Path(bundled).is_file():
        return bundled
    return shutil.which("ffmpeg")


def decode_audio_pcm(
    audio_path: str | Path,
    target_sr: int = 44100,
    channels: int = 2,
) -> np.ndarray:
    """
    Decode a local audio file offline into float32 PCM shaped (channels, num_samples).
    Never touches host audio output devices.
    """
    path = Path(audio_path)
    if not path.is_file():
        raise FileNotFoundError(f"Audio file not found: {path}")

    ffmpeg = find_ffmpeg()
    if ffmpeg:
        # The small decoder shipped with SPW Lyrics has only the pcm_s16le encoder/muxer.
        bundled = ffmpeg == os.environ.get("SPW_LT_BUNDLED_FFMPEG")
        fmt = "s16le" if bundled else "f32le"
        cmd = [
            ffmpeg,
            "-nostdin",
            "-v",
            "error",
            "-i",
            str(path),
            "-vn",
            "-acodec",
            f"pcm_{fmt}",
            "-f",
            fmt,
            "-ac",
            str(channels),
            "-ar",
            str(target_sr),
            "pipe:1",
        ]
        creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        proc = subprocess.run(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            check=False,
            creationflags=creationflags,
        )
        if proc.returncode != 0:
            err = proc.stderr.decode("utf-8", errors="replace").strip()
            raise RuntimeError(f"FFmpeg decode failed ({proc.returncode}): {err}")
        raw = np.frombuffer(proc.stdout, dtype="<i2" if bundled else "<f4")
        if raw.size == 0:
            raise RuntimeError("FFmpeg produced empty PCM stream")
        usable = (raw.size // channels) * channels
        pcm = raw[:usable].reshape(-1, channels).T.astype(np.float32, order="C")
        if bundled:
            pcm /= 32768.0
        return pcm

    if path.suffix.lower() == ".wav":
        return _decode_wav_stdlib(path, target_sr=target_sr, channels=channels)

    raise RuntimeError("FFmpeg executable not found; install ffmpeg or set FFMPEG_PATH")


def _decode_wav_stdlib(path: Path, target_sr: int, channels: int) -> np.ndarray:
    with wave.open(str(path), "rb") as wf:
        src_ch = wf.getnchannels()
        src_width = wf.getsampwidth()
        src_sr = wf.getframerate()
        n_frames = wf.getnframes()
        frames = wf.readframes(n_frames)

    if src_width == 2:
        data = np.frombuffer(frames, dtype=np.int16).astype(np.float32) / 32768.0
    elif src_width == 4:
        data = np.frombuffer(frames, dtype=np.int32).astype(np.float32) / 2147483648.0
    elif src_width == 1:
        data = (np.frombuffer(frames, dtype=np.uint8).astype(np.float32) - 128.0) / 128.0
    else:
        raise RuntimeError(f"Unsupported WAV sample width: {src_width}")

    data = data.reshape(-1, src_ch).T
    if src_ch == 1 and channels == 2:
        data = np.vstack([data, data])
    elif src_ch > channels:
        data = data[:channels]

    if src_sr != target_sr:
        gcd = int(np.gcd(src_sr, target_sr))
        up = target_sr // gcd
        down = src_sr // gcd
        resampled = [resample_poly(ch, up, down).astype(np.float32) for ch in data]
        data = np.vstack(resampled)
    return data.astype(np.float32)


def to_mono_sr(pcm: np.ndarray, source_sr: int, target_sr: int) -> np.ndarray:
    """Convert (C, N) or (N,) audio to target_sr mono float32 array."""
    if pcm.ndim == 2:
        mono = np.mean(pcm, axis=0, dtype=np.float32)
    else:
        mono = pcm.astype(np.float32, copy=False)

    if source_sr == target_sr or mono.size == 0:
        return mono

    gcd = int(np.gcd(source_sr, target_sr))
    up = target_sr // gcd
    down = source_sr // gcd
    return resample_poly(mono, up, down).astype(np.float32)


def to_mono_16k(pcm: np.ndarray, source_sr: int) -> np.ndarray:
    """Convert (C, N) or (N,) audio to 16 kHz mono float32 array."""
    return to_mono_sr(pcm, source_sr=source_sr, target_sr=16000)


def compute_rms_envelope(mono_16k: np.ndarray, frame_ms: float = 20.0, sample_rate: int = 16000) -> np.ndarray:
    """Compute per-frame RMS energy envelope for offset estimation and sustain tail extension."""
    if mono_16k.size == 0:
        return np.zeros(0, dtype=np.float32)
    hop = max(1, int(round(sample_rate * (frame_ms / 1000.0))))
    n_frames = (mono_16k.size + hop - 1) // hop
    padded = np.pad(mono_16k, (0, n_frames * hop - mono_16k.size), mode="constant")
    frames = padded.reshape(n_frames, hop)
    return np.sqrt(np.mean(frames * frames, axis=1) + 1e-12).astype(np.float32)

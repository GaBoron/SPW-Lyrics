"""Window selection: global offset estimation, silence trimming and retry scoring."""

from __future__ import annotations

import numpy as np

from .ctc_aligner import AlignedCellTiming


def estimate_global_offset_ms(
    rms_env: np.ndarray,
    frame_ms: float,
    singing_ranges_ms: list[tuple[int, int]],
    max_shift_ms: int = 5000,
    step_ms: int = 50,
) -> int:
    """
    Estimate global timing offset (in ms) when line-synced lyrics were timed to a slightly
    shifted master (e.g., longer/shorter intro). Returns 0 if vocal activity is ambiguous.
    """
    if rms_env.size == 0 or not singing_ranges_ms:
        return 0

    threshold = max(float(np.percentile(rms_env, 35)) * 1.6, float(np.max(rms_env)) * 0.08)
    active = (rms_env >= threshold).astype(np.float32)
    n_frames = active.size

    # Build expected lyric mask at frame resolution
    mask = np.zeros(n_frames, dtype=np.float32)
    for start_ms, end_ms in singing_ranges_ms:
        sf = max(0, int(round(start_ms / frame_ms)))
        ef = min(n_frames, int(round(end_ms / frame_ms)))
        if ef > sf:
            mask[sf:ef] = 1.0

    if float(np.sum(mask)) < 5.0:
        return 0

    max_shift_frames = int(round(max_shift_ms / frame_ms))
    step_frames = max(1, int(round(step_ms / frame_ms)))

    scores: list[tuple[int, float]] = []
    for shift in range(-max_shift_frames, max_shift_frames + 1, step_frames):
        if shift >= 0:
            if shift >= n_frames:
                continue
            ov = float(np.dot(active[shift:], mask[: n_frames - shift]))
        else:
            ash = -shift
            if ash >= n_frames:
                continue
            ov = float(np.dot(active[: n_frames - ash], mask[ash:]))
        scores.append((shift, ov))

    if not scores:
        return 0

    best_shift, best_score = max(scores, key=lambda x: x[1])
    zero_score = next((s for sh, s in scores if sh == 0), 0.0)
    median_score = float(np.median([s for _, s in scores]))

    # Only apply shift if it meaningfully beats both 0-shift and median noise floor
    if best_score <= max(zero_score * 1.12, median_score * 1.25):
        return 0
    return int(round(best_shift * frame_ms))


def trim_window_silence_ms(
    rms_env: np.ndarray,
    frame_ms: float,
    win_start_ms: int,
    win_end_ms: int,
    lead_keep_ms: int = 300,
    trail_keep_ms: int = 400,
) -> tuple[int, int]:
    """
    Conservative VAD silence trimming anchored to the track-level noise floor.
    Skips trimming if the audio lacks clean silent dynamic range (e.g., unseparated accompaniment)
    so quiet singing openings are never clipped.
    """
    if rms_env.size == 0 or win_end_ms <= win_start_ms + 300:
        return win_start_ms, win_end_ms

    global_peak = float(np.max(rms_env))
    if global_peak <= 1e-6:
        return win_start_ms, win_end_ms

    global_noise = float(np.percentile(rms_env, 10))
    if global_noise >= global_peak * 0.12:
        return win_start_ms, win_end_ms

    sf = max(0, min(rms_env.size - 1, int(round(win_start_ms / frame_ms))))
    ef = max(sf + 1, min(rms_env.size, int(round(win_end_ms / frame_ms))))
    if ef - sf < 15:
        return win_start_ms, win_end_ms

    sub = rms_env[sf:ef]
    sub_peak = float(np.max(sub))
    if sub_peak <= 1e-6:
        return win_start_ms, win_end_ms

    thresh = min(sub_peak * 0.18, max(global_noise * 3.0, sub_peak * 0.03))
    active = np.where(sub >= thresh)[0]
    if active.size == 0:
        return win_start_ms, win_end_ms

    first_voiced_ms = win_start_ms + int(round(int(active[0]) * frame_ms))
    last_voiced_ms = win_start_ms + int(round((int(active[-1]) + 1) * frame_ms))

    new_start = max(win_start_ms, first_voiced_ms - lead_keep_ms) if (first_voiced_ms - win_start_ms) > 500 else win_start_ms
    new_end = min(win_end_ms, last_voiced_ms + trail_keep_ms) if (win_end_ms - last_voiced_ms) > 650 else win_end_ms

    if new_end - new_start < 300:
        return win_start_ms, win_end_ms
    return new_start, new_end


def score_line_confidence(
    cells: list[AlignedCellTiming],
    ctc_confidence: float,
    rms_env: np.ndarray,
    frame_ms: float,
) -> float:
    """Combine CTC likelihood confidence with vocal energy hit rate into a 0..100 score."""
    if not cells:
        return 0.0
    if rms_env.size == 0:
        return round(ctc_confidence, 1)

    thresh = max(float(np.percentile(rms_env, 25)) * 1.4, float(np.max(rms_env)) * 0.04)
    hits = 0
    for cell in cells:
        sf = max(0, min(rms_env.size - 1, int(round(cell.start_ms / frame_ms))))
        ef = max(sf + 1, min(rms_env.size, int(round(cell.end_ms / frame_ms))))
        if float(np.max(rms_env[sf:ef])) >= thresh:
            hits += 1
    hit_rate = hits / len(cells)
    combined = 0.72 * ctc_confidence + 0.28 * (hit_rate * 100.0)
    return float(max(10.0, min(99.5, round(combined, 1))))

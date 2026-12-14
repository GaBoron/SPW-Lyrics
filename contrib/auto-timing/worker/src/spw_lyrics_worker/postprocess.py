"""Post-processing: global offset estimation, vocal sustain tail extension, monotonic clamp & scoring."""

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


def _max_contiguous_silence_ms(
    rms_env: np.ndarray,
    frame_ms: float,
    start_ms: int,
    end_ms: int,
    thresh: float,
) -> int:
    if end_ms <= start_ms:
        return 0
    if rms_env.size == 0:
        return end_ms - start_ms
    sf = max(0, min(rms_env.size, int(round(start_ms / frame_ms))))
    ef = max(sf, min(rms_env.size, int(round(end_ms / frame_ms))))
    if ef <= sf:
        return end_ms - start_ms
    max_run = 0
    cur_run = 0
    for f in range(sf, ef):
        if rms_env[f] < thresh:
            cur_run += 1
            if cur_run > max_run:
                max_run = cur_run
        else:
            cur_run = 0
    return int(round(max_run * frame_ms))


def _extend_along_rms(
    start_extend_ms: int,
    hard_cap_ms: int,
    rms_env: np.ndarray,
    frame_ms: float,
    sustain_thresh: float,
    max_extra_ms: int = 1800,
) -> int:
    if rms_env.size == 0 or hard_cap_ms <= start_extend_ms:
        return min(hard_cap_ms, start_extend_ms)
    n_frames = rms_env.size
    start_f = max(0, min(n_frames - 1, int(round(start_extend_ms / frame_ms))))
    cap_f = max(start_f, min(n_frames, int(round(hard_cap_ms / frame_ms))))
    last_voiced_f = start_f
    silence_run = 0
    for f in range(start_f, cap_f):
        if rms_env[f] >= sustain_thresh:
            last_voiced_f = f + 1
            silence_run = 0
        else:
            silence_run += 1
            if silence_run >= 4:
                break
    extended_ms = int(round(last_voiced_f * frame_ms))
    return min(hard_cap_ms, max(start_extend_ms, min(extended_ms, start_extend_ms + max_extra_ms)))


def extend_sustain_tails(
    cells: list[AlignedCellTiming],
    rms_env: np.ndarray,
    frame_ms: float,
    line_end_cap_ms: int,
    min_cell_ms: int = 40,
    pause_after_flags: list[bool] | None = None,
) -> list[AlignedCellTiming]:
    """
    Bridge continuous legato singing cells seamlessly (0ms gap) while preserving only
    genuine phrase/breath pauses and extending sustained notes along vocal energy.
    """
    if not cells:
        return []

    n_frames = rms_env.size
    noise_floor = float(np.percentile(rms_env, 10)) if n_frames > 0 else 0.0
    peak_rms = float(np.max(rms_env)) if n_frames > 0 else 0.0
    sustain_thresh = min(peak_rms * 0.12, max(noise_floor * 2.5, peak_rms * 0.035))

    out: list[AlignedCellTiming] = []
    for idx, cell in enumerate(cells):
        is_last = idx == len(cells) - 1
        hard_cap = line_end_cap_ms if is_last else cells[idx + 1].start_ms
        hard_cap = max(cell.start_ms, hard_cap)
        base_end = max(cell.end_ms, min(hard_cap, cell.start_ms + min_cell_ms))

        if is_last:
            end_ms = _extend_along_rms(
                base_end,
                hard_cap,
                rms_env,
                frame_ms,
                sustain_thresh,
                max_extra_ms=1800,
            )
        else:
            gap_ms = max(0, hard_cap - base_end)
            pause_after = pause_after_flags[idx] if (pause_after_flags is not None and idx < len(pause_after_flags)) else False
            max_sil_ms = _max_contiguous_silence_ms(rms_env, frame_ms, base_end, hard_cap, sustain_thresh)
            keep_breath_gap = (pause_after and gap_ms >= 220 and max_sil_ms >= 140) or (gap_ms >= 380 and max_sil_ms >= 220)
            if not keep_breath_gap:
                # Legato bridge: continuous word-to-word sweep like native TTML
                end_ms = hard_cap
            else:
                end_ms = _extend_along_rms(
                    base_end,
                    hard_cap,
                    rms_env,
                    frame_ms,
                    sustain_thresh,
                    max_extra_ms=1800,
                )
                if hard_cap - end_ms < 90:
                    end_ms = hard_cap

        out.append(
            AlignedCellTiming(
                text=cell.text,
                start_ms=cell.start_ms,
                end_ms=max(cell.start_ms, end_ms),
                confidence=cell.confidence,
            )
        )
    return out


def smooth_karaoke_durations(
    cells: list[AlignedCellTiming],
    rms_env: np.ndarray | None = None,
    frame_ms: float = 20.0,
    pause_after_flags: list[bool] | None = None,
) -> list[AlignedCellTiming]:
    """
    Eliminate sub-threshold flash cells inside continuous legato runs by borrowing excess
    only from immediate left/right longer neighbors, leaving well-timed cells untouched.
    """
    if len(cells) <= 1:
        return list(cells)

    total_span = max(1, cells[-1].end_ms - cells[0].start_ms)
    avg_step = total_span / len(cells)
    base_min_dur = min(105, max(65, int(round(avg_step * 0.35))))

    # Partition into contiguous legato runs (0ms or <= 15ms gap without explicit phrase pause)
    runs: list[tuple[int, int]] = []
    run_start = 0
    for i in range(len(cells) - 1):
        pause_after = pause_after_flags[i] if (pause_after_flags is not None and i < len(pause_after_flags)) else False
        gap = cells[i + 1].start_ms - cells[i].end_ms
        if gap > 15 or pause_after:
            runs.append((run_start, i))
            run_start = i + 1
    runs.append((run_start, len(cells) - 1))

    out = list(cells)
    for rs, re_idx in runs:
        count = re_idx - rs + 1
        if count <= 1:
            continue
        run_span = max(0, out[re_idx].end_ms - out[rs].start_ms)
        if run_span <= 0:
            continue

        eff_min = min(base_min_dur, run_span // count)
        if eff_min <= 0:
            continue

        for _ in range(2):
            for k in range(rs, re_idx + 1):
                cur = out[k]
                dur = cur.end_ms - cur.start_ms
                if dur >= eff_min:
                    continue
                need = eff_min - dur
                left_avail = 0
                right_avail = 0
                if k > rs and out[k - 1].end_ms == cur.start_ms:
                    left_avail = max(0, (out[k - 1].end_ms - out[k - 1].start_ms) - eff_min)
                if k < re_idx and cur.end_ms == out[k + 1].start_ms:
                    right_avail = max(0, (out[k + 1].end_ms - out[k + 1].start_ms) - eff_min)
                total_avail = left_avail + right_avail
                if total_avail <= 0:
                    continue

                take = min(need, total_avail)
                if left_avail > 0 and right_avail > 0:
                    take_left = min(left_avail, int(round(take * (left_avail / total_avail))))
                    take_right = min(right_avail, take - take_left)
                    if take_left + take_right < take and left_avail > take_left:
                        take_left = min(left_avail, take - take_right)
                elif left_avail > 0:
                    take_left = min(left_avail, take)
                    take_right = 0
                else:
                    take_left = 0
                    take_right = min(right_avail, take)

                if take_left > 0:
                    prev = out[k - 1]
                    out[k - 1] = AlignedCellTiming(prev.text, prev.start_ms, prev.end_ms - take_left, prev.confidence)
                if take_right > 0:
                    nxt = out[k + 1]
                    out[k + 1] = AlignedCellTiming(nxt.text, nxt.start_ms + take_right, nxt.end_ms, nxt.confidence)
                out[k] = AlignedCellTiming(
                    cur.text,
                    cur.start_ms - take_left,
                    cur.end_ms + take_right,
                    cur.confidence,
                )

    return out


def clamp_line_monotonic(
    cells: list[AlignedCellTiming],
    min_start_ms: int = 0,
) -> list[AlignedCellTiming]:
    """Guarantee startMs >= 0, startMs <= endMs, and cell[i].endMs <= cell[i+1].startMs."""
    cursor = max(0, min_start_ms)
    fixed: list[AlignedCellTiming] = []
    for cell in cells:
        s = max(cursor, cell.start_ms)
        e = max(s, cell.end_ms)
        cursor = e
        fixed.append(AlignedCellTiming(text=cell.text, start_ms=s, end_ms=e, confidence=cell.confidence))
    return fixed


def snap_phrase_onsets_to_vocal(
    cells: list[AlignedCellTiming],
    rms_env: np.ndarray,
    frame_ms: float = 10.0,
    max_shift_ms: int = 260,
    min_cell_ms: int = 90,
) -> list[AlignedCellTiming]:
    """
    Trim HubertFA pre-vocal breath/aspiration lead on phrase-initial cells by snapping
    cell.start_ms forward to the first sustained vocal onset in the separated vocal track.
    """
    if not cells or rms_env.size == 0 or frame_ms <= 0:
        return list(cells)

    n_frames = rms_env.size
    global_peak = float(np.max(rms_env))
    if global_peak <= 1e-6:
        return list(cells)

    global_noise = float(np.percentile(rms_env, 10))
    if global_noise >= global_peak * 0.12:
        return list(cells)

    total_audio_ms = int(round(n_frames * frame_ms))
    out = list(cells)

    for idx, cell in enumerate(out):
        is_phrase_start = idx == 0 or (cell.start_ms - out[idx - 1].end_ms) >= 150
        if not is_phrase_start:
            continue

        f_start = max(0, min(n_frames - 1, int(round(cell.start_ms / frame_ms))))
        f_search_end = max(f_start + 1, min(n_frames, int(round(min(total_audio_ms, cell.end_ms + 300) / frame_ms))))
        cell_peak = float(np.max(rms_env[f_start:f_search_end]))
        if cell_peak < max(global_noise * 4.0, global_peak * 0.04):
            continue

        onset_thresh = max(global_noise * 5.0, min(cell_peak * 0.18, global_peak * 0.08))
        if rms_env[f_start] >= onset_thresh:
            continue

        avail_shift = min(max_shift_ms, max(0, (cell.end_ms - cell.start_ms) - min_cell_ms))
        if avail_shift < int(frame_ms):
            continue

        f_limit = min(n_frames - 1, int(round((cell.start_ms + avail_shift) / frame_ms)))
        snapped_start = cell.start_ms
        for f in range(f_start + 1, f_limit + 1):
            if rms_env[f] >= onset_thresh and (f + 1 >= n_frames or rms_env[f + 1] >= onset_thresh * 0.65):
                candidate = int(round(f * frame_ms)) - 10
                snapped_start = max(cell.start_ms, min(cell.end_ms - min_cell_ms, candidate))
                break

        if snapped_start > cell.start_ms:
            out[idx] = AlignedCellTiming(
                text=cell.text,
                start_ms=snapped_start,
                end_ms=cell.end_ms,
                confidence=cell.confidence,
            )

    return out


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

"""End-to-end 6-step forced alignment pipeline."""

from __future__ import annotations

import threading
from dataclasses import dataclass
from typing import Any, Callable

import numpy as np

from .audio import compute_rms_envelope, decode_audio_pcm, to_mono_16k, to_mono_sr
from .ctc_aligner import AlignedCellTiming, BaseForcedAligner, create_default_aligner
from .hubertfa_aligner import HubertFaOnnxAligner
from .models import (
    ensure_hubertfa_model,
    ensure_mdx_vocal_model,
    ensure_mms_fa_model,
    is_aligner_model_cached,
    is_hubertfa_cached,
    is_mdx_vocal_cached,
    is_mms_fa_cached,
    resolve_align_variant,
)
from .postprocess import (
    clamp_line_monotonic,
    estimate_global_offset_ms,
    extend_sustain_tails,
    score_line_confidence,
    smooth_karaoke_durations,
    snap_phrase_onsets_to_vocal,
    trim_window_silence_ms,
)
from .tokenizer import token_has_pause_after, tokenize_lyric_line
from .vocal_separator import MdxVocalSeparator


@dataclass
class PipelineProgress:
    stage: str
    percent: int


class AlignmentPipeline:
    """Coordinates decoding, optional vocal separation, offset calibration, windowed CTC alignment, and postprocessing."""

    def __init__(
        self,
        aligner_factory: Callable[[], BaseForcedAligner] | None = None,
        separator_factory: Callable[[], MdxVocalSeparator] = MdxVocalSeparator,
    ) -> None:
        self._custom_aligner_factory = aligner_factory
        self._separator_factory = separator_factory
        self._aligner: BaseForcedAligner | None = None
        self._aligner_variant: str | None = None
        self._hfa_aligner: HubertFaOnnxAligner | None = None
        self._separator: MdxVocalSeparator | None = None
        self._model_lock = threading.Lock()

    def _get_hfa_aligner(self, cancel_event: threading.Event | None = None) -> HubertFaOnnxAligner:
        model_dir = ensure_hubertfa_model(cancel_event=cancel_event)
        with self._model_lock:
            if self._hfa_aligner is None:
                self._hfa_aligner = HubertFaOnnxAligner(model_dir=model_dir)
            return self._hfa_aligner

    def _get_aligner(
        self,
        model_variant: str = "auto",
        cancel_event: threading.Event | None = None,
    ) -> BaseForcedAligner:
        if self._custom_aligner_factory is not None:
            with self._model_lock:
                if self._aligner is None:
                    self._aligner = self._custom_aligner_factory()
                return self._aligner

        clean_var = (model_variant or "auto").strip().lower()
        resolved = resolve_align_variant(clean_var)
        if clean_var == "auto" and self._aligner is not None:
            return self._aligner
        ensure_mms_fa_model(variant=clean_var, cancel_event=cancel_event)
        with self._model_lock:
            if self._aligner is None or self._aligner_variant != resolved:
                self._aligner = create_default_aligner(variant=clean_var)
                self._aligner_variant = resolved
            return self._aligner

    def _get_separator(self, cancel_event: threading.Event | None = None) -> MdxVocalSeparator:
        if self._separator is None and not is_mdx_vocal_cached():
            ensure_mdx_vocal_model(cancel_event=cancel_event)
        with self._model_lock:
            if self._separator is None:
                self._separator = self._separator_factory()
            return self._separator

    def run(
        self,
        audio_path: str,
        document: dict[str, Any],
        vocal_separation: bool = True,
        global_offset: bool = True,
        language_hint: str | None = None,
        model_variant: str = "auto",
        cancel_event: threading.Event | None = None,
        on_progress: Callable[[str, int], None] | None = None,
    ) -> dict[str, Any]:
        def report(stage: str, pct: int) -> None:
            if on_progress is not None:
                on_progress(stage, max(0, min(100, int(pct))))

        def check_cancel() -> None:
            if cancel_event is not None and cancel_event.is_set():
                raise InterruptedError("Alignment cancelled")

        clean_variant = (model_variant or "auto").strip().lower()
        use_hfa_primary = (
            self._custom_aligner_factory is None
            and (clean_variant == "hfa_singing" or (clean_variant == "auto" and is_hubertfa_cached()))
        )

        report("decoding", 5)
        check_cancel()
        need_high_sr = vocal_separation or use_hfa_primary
        target_sr = 44100 if need_high_sr else 16000
        target_ch = 2 if vocal_separation else 1
        pcm = decode_audio_pcm(audio_path, target_sr=target_sr, channels=target_ch)

        sep_used = False
        mono_44k: np.ndarray | None = None
        if vocal_separation:
            check_cancel()
            if self._separator is None and not is_mdx_vocal_cached():
                report("waiting_model", 0)
            else:
                report("separating", 12)
            check_cancel()
            separator = self._get_separator(cancel_event=cancel_event)
            report("separating", 12)
            vocals_44k = separator.separate(
                pcm,
                cancel_event=cancel_event,
                on_progress=lambda frac: report("separating", 12 + int(round(frac * 36))),
            )
            if use_hfa_primary:
                mono_44k = to_mono_sr(vocals_44k, source_sr=44100, target_sr=44100)
            mono_16k = to_mono_16k(vocals_44k, source_sr=44100)
            sep_used = True
        else:
            if use_hfa_primary:
                mono_44k = to_mono_sr(pcm, source_sr=target_sr, target_sr=44100)
            mono_16k = to_mono_16k(pcm, source_sr=target_sr)

        check_cancel()
        hfa_aligner: HubertFaOnnxAligner | None = None
        mms_aligner: BaseForcedAligner | None = None
        if use_hfa_primary:
            if self._hfa_aligner is None and not is_hubertfa_cached():
                report("waiting_model", 0)
            hfa_aligner = self._get_hfa_aligner(cancel_event=cancel_event)
        else:
            if (self._custom_aligner_factory is not None and self._aligner is None and not is_aligner_model_cached(clean_variant)) or (
                self._custom_aligner_factory is None and not is_aligner_model_cached(clean_variant)
            ):
                report("waiting_model", 0)
            mms_aligner = self._get_aligner(model_variant=clean_variant, cancel_event=cancel_event)

        frame_ms = 20.0
        rms_env = compute_rms_envelope(mono_16k, frame_ms=frame_ms, sample_rate=16000)
        onset_rms_env = (
            compute_rms_envelope(mono_16k, frame_ms=10.0, sample_rate=16000)
            if sep_used
            else None
        )
        audio_duration_ms = int(round((mono_16k.size / 16000.0) * 1000.0))

        headers, raw_lines = _source_on_audio_timeline(document)
        singing_indices = [
            i for i, ln in enumerate(raw_lines) if not ln.get("isMetadataLine", False) and _line_text(ln).strip()
        ]

        offset_ms = 0
        if global_offset and singing_indices:
            ranges = [
                (int(raw_lines[i].get("startMs", 0)), int(raw_lines[i].get("endMs", 0)))
                for i in singing_indices
            ]
            offset_ms = estimate_global_offset_ms(rms_env, frame_ms, ranges)

        report("aligning", 50)
        total_singing = max(1, len(singing_indices))
        processed_singing = 0
        used_engines: list[str] = []

        def ensure_mms_aligner() -> BaseForcedAligner:
            nonlocal mms_aligner
            if mms_aligner is None:
                fallback_variant = "auto" if clean_variant == "hfa_singing" else clean_variant
                if self._custom_aligner_factory is None and not is_mms_fa_cached(fallback_variant):
                    report("waiting_model", 0)
                mms_aligner = self._get_aligner(model_variant=fallback_variant, cancel_event=cancel_event)
            return mms_aligner

        def raw_bounds(idx: int) -> tuple[int, int]:
            ln = raw_lines[idx]
            rs = max(0, int(ln.get("startMs", 0)) + offset_ms)
            re_ms = max(rs + 300, int(ln.get("endMs", rs + 3000)) + offset_ms)
            return rs, re_ms

        def run_single_window(
            text: str,
            win_start: int,
            win_end: int,
            use_hfa: bool,
        ) -> tuple[list[AlignedCellTiming], float]:
            if sep_used:
                win_start, win_end = trim_window_silence_ms(rms_env, frame_ms, win_start, win_end)
            if use_hfa and hfa_aligner is not None:
                if mono_44k is not None and hfa_aligner.sample_rate == 44100:
                    s_44 = int(round(win_start * 44.1))
                    e_44 = int(round(win_end * 44.1))
                    cells, ctc_conf = hfa_aligner.align_window_at_sr(
                        mono_44k[s_44:e_44],
                        sample_rate=44100,
                        window_start_ms=win_start,
                        text=text,
                        language_hint=language_hint,
                    )
                else:
                    s_16 = int(round(win_start * 16.0))
                    e_16 = int(round(win_end * 16.0))
                    cells, ctc_conf = hfa_aligner.align_window_at_sr(
                        mono_16k[s_16:e_16],
                        sample_rate=16000,
                        window_start_ms=win_start,
                        text=text,
                        language_hint=language_hint,
                    )
                used_label = f"{hfa_aligner.engine_name} ({hfa_aligner.device_label})"
            else:
                aligner = ensure_mms_aligner()
                s_16 = int(round(win_start * 16.0))
                e_16 = int(round(win_end * 16.0))
                cells, ctc_conf = aligner.align_window(
                    mono_16k[s_16:e_16],
                    window_start_ms=win_start,
                    text=text,
                    language_hint=language_hint,
                )
                used_label = f"{aligner.engine_name} ({aligner.device_label})"
            if used_label not in used_engines:
                used_engines.append(used_label)
            return cells, ctc_conf

        def align_single_with_retry(
            idx: int,
            use_hfa: bool,
            wide_only: bool = False,
            baseline_pair: tuple[list[AlignedCellTiming], float] | None = None,
        ) -> tuple[list[AlignedCellTiming], float]:
            text = _line_text(raw_lines[idx]).strip()
            rs, re_ms = raw_bounds(idx)
            if not wide_only:
                w_start = max(0, rs - 800)
                w_end = min(audio_duration_ms, max(re_ms + 450, rs + 1500), rs + 22_000)
                if w_end <= w_start + 200:
                    w_end = min(audio_duration_ms, w_start + 2000)
                best_cells, best_conf = run_single_window(text, w_start, w_end, use_hfa)
            else:
                assert baseline_pair is not None
                best_cells, best_conf = baseline_pair

            if wide_only or _needs_wide_retry(best_cells, best_conf):
                wide_start = max(0, rs - 3_000)
                wide_end = min(audio_duration_ms, max(re_ms + 3_000, rs + 3_000), rs + 26_000)
                if wide_end <= wide_start + 200:
                    wide_end = min(audio_duration_ms, wide_start + 3000)
                retry_cells, retry_conf = run_single_window(text, wide_start, wide_end, use_hfa)
                best_score = score_line_confidence(best_cells, best_conf, rms_env, frame_ms)
                retry_score = score_line_confidence(retry_cells, retry_conf, rms_env, frame_ms)
                if retry_score > best_score:
                    return retry_cells, retry_conf
            return best_cells, best_conf

        chunks = _build_alignment_chunks(
            raw_lines=raw_lines,
            singing_indices=singing_indices,
            offset_ms=offset_ms,
            hfa_aligner=hfa_aligner,
            language_hint=language_hint,
        )

        raw_aligned_by_idx: dict[int, tuple[list[AlignedCellTiming], float]] = {}
        for chunk_indices, is_hfa_chunk in chunks:
            check_cancel()
            if is_hfa_chunk and hfa_aligner is not None and len(chunk_indices) >= 2:
                bounds = [raw_bounds(i) for i in chunk_indices]
                min_start = min(b[0] for b in bounds)
                max_end = max(b[1] for b in bounds)
                win_start = max(0, min_start - 1_500)
                win_end = min(audio_duration_ms, max_end + 1_500, win_start + 40_000)
                if win_end <= win_start + 200:
                    win_end = min(audio_duration_ms, win_start + 2000)
                if sep_used:
                    win_start, win_end = trim_window_silence_ms(rms_env, frame_ms, win_start, win_end)

                line_texts = [_line_text(raw_lines[i]).strip() for i in chunk_indices]
                if mono_44k is not None and hfa_aligner.sample_rate == 44100:
                    s_44 = int(round(win_start * 44.1))
                    e_44 = int(round(win_end * 44.1))
                    chunk_results = hfa_aligner.align_lines_chunk_at_sr(
                        mono_44k[s_44:e_44],
                        sample_rate=44100,
                        window_start_ms=win_start,
                        line_texts=line_texts,
                        language_hint=language_hint,
                    )
                else:
                    s_16 = int(round(win_start * 16.0))
                    e_16 = int(round(win_end * 16.0))
                    chunk_results = hfa_aligner.align_lines_chunk_at_sr(
                        mono_16k[s_16:e_16],
                        sample_rate=16000,
                        window_start_ms=win_start,
                        line_texts=line_texts,
                        language_hint=language_hint,
                    )
                used_label = f"{hfa_aligner.engine_name} ({hfa_aligner.device_label})"
                if used_label not in used_engines:
                    used_engines.append(used_label)

                for i, pair in zip(chunk_indices, chunk_results):
                    check_cancel()
                    c_cells, c_conf = pair
                    if _needs_wide_retry(c_cells, c_conf):
                        c_cells, c_conf = align_single_with_retry(
                            i,
                            use_hfa=True,
                            wide_only=True,
                            baseline_pair=(c_cells, c_conf),
                        )
                    raw_aligned_by_idx[i] = (c_cells, c_conf)
            else:
                for i in chunk_indices:
                    check_cancel()
                    raw_aligned_by_idx[i] = align_single_with_retry(i, use_hfa=is_hfa_chunk)

            processed_singing += len(chunk_indices)
            report("aligning", 50 + int(round((processed_singing / total_singing) * 42)))

        out_lines: list[dict[str, Any]] = []
        singing_confidences: list[float] = []
        singing_pos_by_idx = {line_idx: pos for pos, line_idx in enumerate(singing_indices)}
        prev_emitted_end_ms = 0

        for idx, line in enumerate(raw_lines):
            check_cancel()
            if line.get("isMetadataLine", False) or not _line_text(line).strip():
                out_lines.append(line)
                continue

            text = _line_text(line).strip()
            line_tokens = tokenize_lyric_line(text)
            pause_flags = [token_has_pause_after(t) for t in line_tokens]
            raw_start, raw_end = raw_bounds(idx)
            next_sing_start = _find_next_singing_start(raw_lines, idx, offset_ms)
            hard_line_cap = min(audio_duration_ms, next_sing_start if next_sing_start is not None else raw_end + 1_200)

            cells, ctc_conf = raw_aligned_by_idx.get(idx, ([], 40.0))
            pos = singing_pos_by_idx.get(idx, -1)
            acoustic_next_start: int | None = None
            if pos >= 0 and pos + 1 < len(singing_indices):
                next_idx = singing_indices[pos + 1]
                next_cells = raw_aligned_by_idx.get(next_idx, ([], 0.0))[0]
                cur_anchor = cells[0].start_ms if cells else raw_start
                if next_cells and next_cells[0].start_ms > cur_anchor + 250:
                    acoustic_next_start = min(audio_duration_ms, next_cells[0].start_ms)

            cap_ms = (
                acoustic_next_start
                if acoustic_next_start is not None
                else max(raw_start + 300, hard_line_cap)
            )
            if cells:
                cap_ms = max(cap_ms, prev_emitted_end_ms + 100, cells[0].start_ms + 250)
            cap_ms = min(audio_duration_ms, cap_ms)

            cells = _clamp_cells_within_cap(cells, cap_ms=cap_ms, min_tail_ms=60)
            cells = clamp_line_monotonic(cells, min_start_ms=prev_emitted_end_ms)
            cells = extend_sustain_tails(
                cells,
                rms_env,
                frame_ms,
                line_end_cap_ms=cap_ms,
                pause_after_flags=pause_flags if len(pause_flags) == len(cells) else None,
            )
            cells = smooth_karaoke_durations(
                cells,
                rms_env=rms_env,
                frame_ms=frame_ms,
                pause_after_flags=pause_flags if len(pause_flags) == len(cells) else None,
            )
            if sep_used and onset_rms_env is not None:
                cells = snap_phrase_onsets_to_vocal(cells, onset_rms_env, frame_ms=10.0)
            cells = clamp_line_monotonic(cells, min_start_ms=prev_emitted_end_ms)
            line_conf = score_line_confidence(cells, ctc_conf, rms_env, frame_ms)
            singing_confidences.append(line_conf)

            line_start = cells[0].start_ms if cells else raw_start
            line_end = cells[-1].end_ms if cells else raw_end
            prev_emitted_end_ms = max(prev_emitted_end_ms, line_end)
            out_lines.append(
                {
                    "startMs": line_start,
                    "endMs": max(line_start, line_end),
                    "cells": [
                        {"startMs": c.start_ms, "endMs": c.end_ms, "text": c.text}
                        for c in cells
                    ],
                    "translations": list(line.get("translations") or []),
                    "romanizations": list(line.get("romanizations") or []),
                    "confidence": line_conf,
                    "isMetadataLine": False,
                }
            )

        report("postprocessing", 95)
        overall_conf = (
            round(float(np.mean(singing_confidences)), 1) if singing_confidences else 100.0
        )
        if used_engines:
            engine_info = " + ".join(used_engines)
        elif hfa_aligner is not None:
            engine_info = f"{hfa_aligner.engine_name} ({hfa_aligner.device_label})"
        elif mms_aligner is not None:
            engine_info = f"{mms_aligner.engine_name} ({mms_aligner.device_label})"
        else:
            engine_info = "No-Align"
        if sep_used:
            engine_info += " + MDX"
        if offset_ms != 0:
            engine_info += f" | offset {offset_ms:+d}ms"

        result_doc = {
            "headers": headers,
            "lines": out_lines,
            "overallConfidence": overall_conf,
            "engineInfo": engine_info,
        }
        report("done", 100)
        return result_doc


def _source_on_audio_timeline(document: dict[str, Any]) -> tuple[dict[str, Any], list[dict[str, Any]]]:
    """Consume the source LRC offset before estimating any residual acoustic shift.

    The classifier preserves raw times. The worker returns absolute audio times,
    including pass-through credits, so the exporter must not re-emit the offset.
    """
    headers = dict(document.get("headers") or {})
    lines = list(document.get("lines") or [])
    offset = 0
    for key in list(headers):
        if key.lower() == "offset":
            try:
                offset = int(headers.pop(key))
            except (TypeError, ValueError):
                offset = 0
    # Reject out-of-range values just like LrcCodec.toLongOrNull().
    if not offset or not -(1 << 63) <= offset < (1 << 63):
        return headers, lines

    def shifted(item: dict[str, Any]) -> dict[str, Any]:
        result = item.copy()
        for field in ("startMs", "endMs"):
            if field in item:
                result[field] = max(0, int(item[field]) + offset)
        return result

    normalized = []
    for line in lines:
        result = shifted(line)
        if line.get("cells"):
            result["cells"] = [shifted(cell) for cell in line["cells"]]
        normalized.append(result)
    return headers, normalized


def _needs_wide_retry(cells: list[AlignedCellTiming], ctc_conf: float) -> bool:
    if ctc_conf < 58.0:
        return True
    if len(cells) >= 3:
        flash_count = sum(1 for c in cells if (c.end_ms - c.start_ms) < 60)
        if flash_count / len(cells) > 0.40:
            return True
    return False


def _build_alignment_chunks(
    raw_lines: list[dict[str, Any]],
    singing_indices: list[int],
    offset_ms: int,
    hfa_aligner: HubertFaOnnxAligner | None,
    language_hint: str | None = None,
    max_gap_ms: int = 4_000,
    max_span_ms: int = 30_000,
    max_tokens: int = 80,
) -> list[tuple[list[int], bool]]:
    """Group consecutive HubertFA-alignable singing lines into 25-32s phrase chunks."""
    if not singing_indices:
        return []
    if hfa_aligner is None:
        return [([idx], False) for idx in singing_indices]

    chunks: list[tuple[list[int], bool]] = []
    cur_indices: list[int] = []
    cur_min_start = 0
    cur_max_end = 0
    cur_prev_end = 0
    cur_tokens = 0

    for idx in singing_indices:
        text = _line_text(raw_lines[idx]).strip()
        if not hfa_aligner.can_align_line(text, language_hint=language_hint):
            if cur_indices:
                chunks.append((cur_indices, True))
                cur_indices = []
            chunks.append(([idx], False))
            continue

        rs = max(0, int(raw_lines[idx].get("startMs", 0)) + offset_ms)
        re_ms = max(rs + 300, int(raw_lines[idx].get("endMs", rs + 3000)) + offset_ms)
        tok_count = max(1, len(tokenize_lyric_line(text)))

        if not cur_indices:
            cur_indices = [idx]
            cur_min_start = rs
            cur_max_end = re_ms
            cur_prev_end = re_ms
            cur_tokens = tok_count
            continue

        gap = rs - cur_prev_end
        next_min = min(cur_min_start, rs)
        next_max = max(cur_max_end, re_ms)
        if (
            gap > max_gap_ms
            or (next_max - next_min) > max_span_ms
            or (cur_tokens + tok_count) > max_tokens
        ):
            chunks.append((cur_indices, True))
            cur_indices = [idx]
            cur_min_start = rs
            cur_max_end = re_ms
            cur_prev_end = re_ms
            cur_tokens = tok_count
        else:
            cur_indices.append(idx)
            cur_min_start = next_min
            cur_max_end = next_max
            cur_prev_end = re_ms
            cur_tokens += tok_count

    if cur_indices:
        chunks.append((cur_indices, True))
    return chunks


def _clamp_cells_within_cap(
    cells: list[AlignedCellTiming],
    cap_ms: int,
    min_tail_ms: int = 60,
) -> list[AlignedCellTiming]:
    """Prevent final words from drifting across the next line's start and getting crushed to <60ms."""
    if not cells or cap_ms <= 0:
        return cells
    n = len(cells)
    step_guard = min(min_tail_ms, max(10, cap_ms // max(1, n)))
    out: list[AlignedCellTiming] = []
    for i, c in enumerate(cells):
        remaining = n - i
        max_start = max(0, cap_ms - step_guard * remaining)
        s = min(c.start_ms, max_start)
        e = min(c.end_ms, cap_ms)
        e = max(s, e)
        out.append(AlignedCellTiming(text=c.text, start_ms=s, end_ms=e, confidence=c.confidence))
    return out


def _line_text(line: dict[str, Any]) -> str:
    cells = line.get("cells")
    if isinstance(cells, list) and cells:
        return "".join(str(c.get("text", "")) for c in cells)
    return str(line.get("text", ""))


def _find_next_singing_start(
    lines: list[dict[str, Any]],
    current_idx: int,
    offset_ms: int,
) -> int | None:
    for j in range(current_idx + 1, len(lines)):
        ln = lines[j]
        if not ln.get("isMetadataLine", False) and _line_text(ln).strip():
            return max(0, int(ln.get("startMs", 0)) + offset_ms)
    return None

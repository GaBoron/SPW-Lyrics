"""CTC Viterbi forced alignment and ONNX acoustic model backends (MMS-FA & SOFA)."""

from __future__ import annotations

import json
import math
from abc import ABC, abstractmethod
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from .models import create_ort_session, ensure_mms_fa_model, find_local_sofa_model
from .tokenizer import EncodedLineTokens, encode_line_for_vocab


@dataclass(frozen=True)
class AlignedCellTiming:
    text: str
    start_ms: int
    end_ms: int
    confidence: float


def _log_softmax(logits: np.ndarray) -> np.ndarray:
    max_val = np.max(logits, axis=-1, keepdims=True)
    shifted = logits - max_val
    log_sum = np.log(np.sum(np.exp(shifted), axis=-1, keepdims=True))
    return shifted - log_sum


def ctc_viterbi_align(
    log_probs: np.ndarray,
    token_ids: list[int],
    blank_id: int = 0,
) -> tuple[list[tuple[int, int, float]], float]:
    """
    Numerically stable log-domain CTC Viterbi forced alignment.
    Args:
        log_probs: shape (T, V) float32 log probabilities
        token_ids: length L target symbol IDs (each != blank_id)
        blank_id: CTC blank index (default 0)
    Returns:
        list of (start_frame, end_frame_exclusive, mean_log_prob) per token_id,
        and overall mean log probability across aligned symbol frames.
    """
    t_len, vocab_size = log_probs.shape
    l_len = len(token_ids)
    if l_len == 0 or t_len == 0:
        return [], -10.0

    # Expanded CTC state sequence: [blank, c0, blank, c1, ..., c_{L-1}, blank] -> S = 2L + 1
    states: list[int] = [blank_id]
    for tid in token_ids:
        safe_tid = tid if 0 <= tid < vocab_size else blank_id
        states.append(safe_tid)
        states.append(blank_id)
    s_len = len(states)

    neg_inf = -1e30
    dp = np.full((t_len, s_len), neg_inf, dtype=np.float64)
    back = np.full((t_len, s_len), -1, dtype=np.int32)

    dp[0, 0] = float(log_probs[0, states[0]])
    if s_len > 1:
        dp[0, 1] = float(log_probs[0, states[1]])

    for t in range(1, t_len):
        row = log_probs[t]
        prev = dp[t - 1]
        for s in range(s_len):
            emit = float(row[states[s]])
            best_score = prev[s]
            best_prev = s
            if s >= 1 and prev[s - 1] > best_score:
                best_score = prev[s - 1]
                best_prev = s - 1
            # Skip blank when consecutive target tokens differ
            if s >= 2 and states[s] != blank_id and states[s] != states[s - 2]:
                if prev[s - 2] > best_score:
                    best_score = prev[s - 2]
                    best_prev = s - 2
            if best_score > neg_inf * 0.5:
                dp[t, s] = best_score + emit
                back[t, s] = best_prev

    end_candidates = [s_len - 1]
    if s_len >= 2:
        end_candidates.append(s_len - 2)
    best_end = max(end_candidates, key=lambda idx: dp[t_len - 1, idx])
    if dp[t_len - 1, best_end] <= neg_inf * 0.5:
        # Emergency even fallback if sequence length > T
        step = max(1.0, t_len / max(1, l_len))
        spans = []
        for idx in range(l_len):
            sf = min(t_len - 1, int(round(idx * step)))
            ef = min(t_len, max(sf + 1, int(round((idx + 1) * step))))
            spans.append((sf, ef, -6.0))
        return spans, -6.0

    path = [0] * t_len
    cur = best_end
    for t in range(t_len - 1, -1, -1):
        path[t] = cur
        if t > 0:
            cur = int(back[t, cur])
            if cur < 0:
                cur = 0

    spans_out: list[tuple[int, int, float]] = []
    total_lp = 0.0
    total_frames = 0
    for idx in range(l_len):
        target_state = 2 * idx + 1
        frames = [t for t, s in enumerate(path) if s == target_state]
        if frames:
            sf = frames[0]
            ef = frames[-1] + 1
            mean_lp = float(np.mean([log_probs[t, states[target_state]] for t in frames]))
            total_lp += mean_lp * len(frames)
            total_frames += len(frames)
        else:
            prev_ef = spans_out[-1][1] if spans_out else 0
            sf = min(t_len - 1, prev_ef)
            ef = min(t_len, sf + 1)
            mean_lp = -5.0
        spans_out.append((sf, ef, mean_lp))

    overall_lp = (total_lp / total_frames) if total_frames > 0 else -5.0
    return spans_out, overall_lp


class BaseForcedAligner(ABC):
    engine_name: str
    device_label: str

    @abstractmethod
    def align_window(
        self,
        mono_16k: np.ndarray,
        window_start_ms: int,
        text: str,
        language_hint: str | None = None,
    ) -> tuple[list[AlignedCellTiming], float]:
        """Align a single lyric line inside a 16 kHz audio window."""


class MmsOnnxAligner(BaseForcedAligner):
    """ONNX Runtime forced aligner backed by onnx-community/mms-300m-1130-forced-aligner-ONNX."""

    def __init__(self, variant: str = "auto") -> None:
        files = ensure_mms_fa_model(variant=variant)
        self.vocab: dict[str, int] = json.loads(files.vocab_path.read_text(encoding="utf-8"))
        self.blank_id = int(self.vocab.get("<blank>", 0))
        self.model_variant = files.variant
        self.model_path = files.model_path
        self.session, self.device_label = create_ort_session(files.model_path)
        self.input_name = self.session.get_inputs()[0].name
        self.engine_name = f"MMS-FA-{files.variant}"

    def _infer_log_probs(self, waveform: np.ndarray) -> np.ndarray:
        mean = float(np.mean(waveform))
        var = float(np.var(waveform))
        normed = (waveform - mean) / math.sqrt(var + 1e-7)
        inp = normed.astype(np.float32)[np.newaxis, :]
        try:
            logits = self.session.run(None, {self.input_name: inp})[0][0]
        except Exception:
            # Fallback to CPUExecutionProvider on the already-downloaded model file
            self.session, self.device_label = create_ort_session(self.model_path, providers=["CPUExecutionProvider"])
            self.input_name = self.session.get_inputs()[0].name
            logits = self.session.run(None, {self.input_name: inp})[0][0]
        return _log_softmax(logits.astype(np.float32))

    def align_window(
        self,
        mono_16k: np.ndarray,
        window_start_ms: int,
        text: str,
        language_hint: str | None = None,
    ) -> tuple[list[AlignedCellTiming], float]:
        encoded: EncodedLineTokens = encode_line_for_vocab(text, self.vocab, language_hint=language_hint)
        if mono_16k.size < 320 or not encoded.token_ids:
            return _even_fallback(encoded, window_start_ms, int(round(mono_16k.size / 16.0))), 40.0

        log_probs = self._infer_log_probs(mono_16k)
        t_len = log_probs.shape[0]
        window_ms = (mono_16k.size / 16000.0) * 1000.0
        frame_ms = window_ms / max(1, t_len)

        char_spans, seq_lp = ctc_viterbi_align(log_probs, encoded.token_ids, blank_id=self.blank_id)
        cells: list[AlignedCellTiming] = []

        for idx, tok in enumerate(encoded.tokens):
            if tok.char_end > tok.char_start and tok.char_end <= len(char_spans):
                sub = char_spans[tok.char_start : tok.char_end]
                sf = sub[0][0]
                ef = sub[-1][1]
                lp = float(np.mean([s[2] for s in sub]))
                s_ms = window_start_ms + int(round(sf * frame_ms))
                e_ms = window_start_ms + int(round(ef * frame_ms))
                conf = _log_prob_to_confidence(lp)
            else:
                # Punctuation or unmapped symbol: attach immediately after previous cell
                prev_end = cells[-1].end_ms if cells else window_start_ms
                s_ms = prev_end
                e_ms = prev_end + 40
                conf = 75.0
            cells.append(
                AlignedCellTiming(
                    text=tok.text,
                    start_ms=s_ms,
                    end_ms=max(s_ms, e_ms),
                    confidence=conf,
                )
            )

        line_conf = _log_prob_to_confidence(seq_lp)
        return cells, line_conf


class SofaOnnxAligner(MmsOnnxAligner):
    """Optional local SOFA/HubertFA ONNX aligner loaded when models/sofa/model.onnx exists."""

    def __init__(self, model_path: Path, vocab_path: Path) -> None:
        self.vocab = json.loads(vocab_path.read_text(encoding="utf-8"))
        self.blank_id = int(self.vocab.get("<blank>", 0))
        self.model_variant = "sofa-onnx"
        self.session, self.device_label = create_ort_session(model_path)
        self.input_name = self.session.get_inputs()[0].name
        self.engine_name = "SOFA-ONNX"


def create_default_aligner(variant: str = "auto") -> BaseForcedAligner:
    sofa = find_local_sofa_model()
    if sofa is not None:
        try:
            return SofaOnnxAligner(sofa[0], sofa[1])
        except Exception:
            pass
    return MmsOnnxAligner(variant=variant)


def _log_prob_to_confidence(mean_lp: float) -> float:
    # Typical well-aligned CTC mean log-prob sits in [-2.5, -0.05]; poor sits < -5.5
    score = 100.0 * math.exp(max(-8.0, min(0.0, mean_lp)) * 0.28)
    return float(max(15.0, min(99.5, round(score, 1))))


def _even_fallback(
    encoded: EncodedLineTokens,
    window_start_ms: int,
    duration_ms: int,
) -> list[AlignedCellTiming]:
    if not encoded.tokens:
        return []
    safe_dur = max(len(encoded.tokens) * 80, duration_ms)
    step = safe_dur / len(encoded.tokens)
    out: list[AlignedCellTiming] = []
    for idx, tok in enumerate(encoded.tokens):
        s_ms = window_start_ms + int(round(idx * step))
        e_ms = window_start_ms + int(round((idx + 1) * step))
        out.append(AlignedCellTiming(text=tok.text, start_ms=s_ms, end_ms=max(s_ms, e_ms), confidence=35.0))
    return out

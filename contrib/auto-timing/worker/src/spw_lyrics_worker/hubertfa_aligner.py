"""HubertFA singing-voice ONNX forced aligner & decoder (adapted from wolfgitpr/HubertFA, Apache-2.0)."""

from __future__ import annotations

import json
import re
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from .audio import to_mono_sr
from .ctc_aligner import AlignedCellTiming, BaseForcedAligner
from .models import create_ort_session, ensure_hubertfa_model, get_hubertfa_dir
from .tokenizer import (
    detect_line_language,
    detect_token_language,
    get_japanese_romaji,
    get_mandarin_pinyin,
    tokenize_lyric_line,
)

_STRIP_EDGE_PUNCT = ".,?!;:()[]{}\"'`~…—-，。？！；：、（）「」『』《》【】“”‘’～· "
_JA_GEMINATE_CONSONANTS = set("kstpbcdgjz")


def _sigmoid(x: np.ndarray) -> np.ndarray:
    x_clip = np.clip(x, -60.0, 60.0)
    return 1.0 / (1.0 + np.exp(-x_clip))


def _softmax_axis0(x: np.ndarray) -> np.ndarray:
    shifted = x - np.max(x, axis=0, keepdims=True)
    ex = np.exp(shifted)
    return ex / np.maximum(np.sum(ex, axis=0, keepdims=True), 1e-12)


def _log_softmax_axis0(x: np.ndarray) -> np.ndarray:
    x_max = np.max(x, axis=0, keepdims=True)
    return x - x_max - np.log(np.maximum(np.sum(np.exp(x - x_max), axis=0, keepdims=True), 1e-12))


@dataclass(frozen=True)
class HubertFaWordSpan:
    word_idx: int
    start_sec: float
    end_sec: float
    confidence: float = 80.0


def _lp_to_confidence(mean_lp: float) -> float:
    x = max(-8.0, min(0.0, float(mean_lp)))
    score = 98.0 / (1.0 + float(np.exp(-(x + 2.95) * 1.45)))
    return float(max(15.0, min(99.5, round(score, 1))))


@dataclass(frozen=True)
class HubertFaEncodedLine:
    tokens: list[str]
    ph_seq: list[str]
    word_seq: list[str]
    ph_idx_to_word_idx: list[int]
    word_idx_to_token_idx: list[int]
    content_token_count: int
    mapped_token_count: int

    @property
    def coverage_ratio(self) -> float:
        if self.content_token_count <= 0:
            return 0.0
        return self.mapped_token_count / self.content_token_count


class HubertFaDecoder:
    """Pure-NumPy DP decoder with sub-frame phoneme-edge refinement (wolfgitpr/HubertFA)."""

    def __init__(self, vocab: dict, sample_rate: int = 44100, hop_size: int = 512) -> None:
        self.vocab = vocab
        self.vocab_map: dict[str, int] = dict(vocab["vocab"])
        self.vocab_size = int(vocab.get("vocab_size", len(self.vocab_map)))
        self.sample_rate = int(sample_rate)
        self.hop_size = int(hop_size)
        self.frame_length = self.hop_size / float(self.sample_rate)

    def decode(
        self,
        ph_frame_logits: np.ndarray,
        ph_edge_logits: np.ndarray,
        wav_length: float,
        ph_seq: list[str],
        word_seq: list[str],
        ph_idx_to_word_idx: list[int],
    ) -> tuple[list[HubertFaWordSpan], float]:
        if ph_frame_logits.ndim == 3:
            ph_frame_logits = ph_frame_logits[0]
        if ph_edge_logits.ndim == 2:
            ph_edge_logits = ph_edge_logits[0]

        if not word_seq or not ph_seq:
            return [], 35.0

        ph_seq_id = np.array([self.vocab_map[ph] for ph in ph_seq], dtype=np.int32)
        num_frames = int((wav_length * self.sample_rate + 0.5) / self.hop_size)
        T = min(ph_frame_logits.shape[1], ph_edge_logits.shape[0], max(1, num_frames))
        if T <= 1:
            return _even_word_spans(len(word_seq), wav_length), 40.0

        logits_t = ph_frame_logits[:, :T].astype(np.float32, copy=False)
        edge_t = ph_edge_logits[:T].astype(np.float32, copy=False)

        ph_mask = np.full(self.vocab_size, 1e9, dtype=np.float32)
        ph_mask[ph_seq_id] = 0.0
        ph_mask[0] = 0.0
        logits_adj = logits_t - ph_mask[:, np.newaxis]

        ph_prob_log = _log_softmax_axis0(logits_adj).astype(np.float32, copy=False)
        ph_edge_pred = np.clip(_sigmoid(edge_t), 0.0, 1.0).astype(np.float32, copy=False)
        edge_diff = np.concatenate((np.diff(ph_edge_pred, axis=0), np.array([0.0], dtype=np.float32)), axis=0)
        edge_prob = np.clip(
            ph_edge_pred + np.concatenate((np.array([0.0], dtype=np.float32), ph_edge_pred[:-1])),
            0.0,
            1.0,
        )

        decoded = self._viterbi_decode(ph_seq_id, ph_prob_log, edge_prob)
        if decoded is None:
            return _even_word_spans(len(word_seq), wav_length), 40.0

        ph_idx_seq, ph_time_int_pred, mean_aligned_lp, ph_pos_lps = decoded
        if not ph_idx_seq:
            return _even_word_spans(len(word_seq), wav_length), 40.0

        conf_score = _lp_to_confidence(mean_aligned_lp)

        idx_arr = np.clip(np.asarray(ph_time_int_pred, dtype=np.int32), 0, T - 1)
        ph_time_frac = np.clip(edge_diff[idx_arr] / 2.0, -0.5, 0.5)
        ph_time_pred = self.frame_length * np.concatenate(
            [idx_arr.astype(np.float32) + ph_time_frac, np.array([float(T)], dtype=np.float32)]
        )
        ph_time_pred = np.clip(ph_time_pred, 0.0, max(0.0, wav_length))

        word_bounds: dict[int, list[float]] = {}
        word_lps: dict[int, list[float]] = {}
        for i, ph_pos in enumerate(ph_idx_seq):
            if ph_seq[ph_pos] == "SP":
                continue
            w_idx = ph_idx_to_word_idx[ph_pos]
            if w_idx < 0:
                continue
            s_sec = float(ph_time_pred[i])
            e_sec = float(ph_time_pred[i + 1])
            if w_idx not in word_bounds:
                word_bounds[w_idx] = [s_sec, max(s_sec, e_sec)]
            else:
                word_bounds[w_idx][1] = max(word_bounds[w_idx][1], e_sec)
            lps = ph_pos_lps.get(int(ph_pos))
            if lps:
                word_lps.setdefault(w_idx, []).extend(lps)

        spans: list[HubertFaWordSpan] = []
        cursor = 0.0
        for w_idx in range(len(word_seq)):
            w_conf = _lp_to_confidence(float(np.mean(word_lps[w_idx]))) if word_lps.get(w_idx) else conf_score
            if w_idx in word_bounds:
                s_sec = max(cursor, word_bounds[w_idx][0])
                e_sec = max(s_sec, word_bounds[w_idx][1])
            else:
                s_sec = cursor
                e_sec = min(wav_length, s_sec + 0.05)
            cursor = e_sec
            spans.append(HubertFaWordSpan(word_idx=w_idx, start_sec=s_sec, end_sec=e_sec, confidence=w_conf))
        return spans, conf_score

    @staticmethod
    def _viterbi_decode(
        ph_seq_id: np.ndarray,
        ph_prob_log: np.ndarray,
        edge_prob: np.ndarray,
    ) -> tuple[list[int], list[int], float, dict[int, list[float]]] | None:
        T = ph_prob_log.shape[1]
        S = len(ph_seq_id)
        if S == 0 or T == 0:
            return None

        prob_log = ph_prob_log[ph_seq_id, :]  # [S, T]
        curr_ph_max_prob_log = np.full(S, -np.inf, dtype=np.float32)
        dp = np.full((S, T), -np.inf, dtype=np.float32)
        backtrack_s = np.full((S, T), -1, dtype=np.int32)

        dp[0, 0] = prob_log[0, 0]
        curr_ph_max_prob_log[0] = prob_log[0, 0]
        if ph_seq_id[0] == 0 and S > 1:
            dp[1, 0] = prob_log[1, 0]
            curr_ph_max_prob_log[1] = prob_log[1, 0]

        edge_prob_log = np.log(edge_prob + 1e-6).astype(np.float32)
        not_edge_prob_log = np.log(1.0 - edge_prob + 1e-6).astype(np.float32)
        mask_reset = ph_seq_id == 0
        prob3_pad_len = 2 if S >= 2 else 1
        i_vals_prob3 = np.arange(prob3_pad_len, S)
        idx_arr = np.clip(i_vals_prob3 - prob3_pad_len + 1, 0, S - 1)
        mask_cond_prob3 = (idx_arr >= S - 1) | (ph_seq_id[idx_arr] == 0)

        prob1 = np.empty(S, dtype=np.float32)
        prob2 = np.full(S, -np.inf, dtype=np.float32)
        prob3 = np.full(S, -np.inf, dtype=np.float32)
        t_over_s = float(T) / max(1.0, float(S))

        for t in range(1, T):
            prob_log_t = prob_log[:, t]
            edge_log_t = edge_prob_log[t]
            not_edge_log_t = not_edge_prob_log[t]
            dp_prev = dp[:, t - 1]

            prob1[:] = dp_prev + prob_log_t + not_edge_log_t
            if S > 1:
                prob2[1:] = dp_prev[: S - 1] + prob_log_t[: S - 1] + edge_log_t + curr_ph_max_prob_log[: S - 1] * t_over_s
            if S > prob3_pad_len:
                cand3 = (
                    dp_prev[: S - prob3_pad_len]
                    + prob_log_t[: S - prob3_pad_len]
                    + edge_log_t
                    + curr_ph_max_prob_log[: S - prob3_pad_len] * t_over_s
                )
                prob3[i_vals_prob3] = np.where(mask_cond_prob3, cand3, -np.inf)

            stacked = np.vstack((prob1, prob2, prob3))
            max_indices = np.argmax(stacked, axis=0)
            dp[:, t] = stacked[max_indices, np.arange(S)]
            backtrack_s[:, t] = max_indices

            mask_type0 = max_indices == 0
            np.maximum(curr_ph_max_prob_log, prob_log_t, out=curr_ph_max_prob_log, where=mask_type0)
            np.copyto(curr_ph_max_prob_log, prob_log_t, where=~mask_type0)
            curr_ph_max_prob_log[mask_reset] = 0.0

            if S > 1:
                prob2[1:] = -np.inf
            if S > prob3_pad_len:
                prob3[i_vals_prob3] = -np.inf

        if S == 1:
            s = 0
        else:
            s = S - 2 if (dp[-2, -1] > dp[-1, -1] and ph_seq_id[-1] == 0) else S - 1

        if not np.isfinite(dp[s, -1]):
            return None

        ph_idx_seq: list[int] = []
        ph_time_int: list[int] = []
        non_sp_lps: list[float] = []
        ph_pos_lps: dict[int, list[float]] = {}

        for t in range(T - 1, -1, -1):
            if ph_seq_id[s] != 0:
                lp = float(prob_log[s, t])
                non_sp_lps.append(lp)
                ph_pos_lps.setdefault(int(s), []).append(lp)
            bt = int(backtrack_s[s, t])
            if t > 0 and bt < 0:
                return None
            if bt != 0:
                ph_idx_seq.append(s)
                ph_time_int.append(t)
                if bt == 1:
                    s -= 1
                elif bt == 2:
                    s -= prob3_pad_len

        ph_idx_seq.reverse()
        ph_time_int.reverse()
        mean_lp = float(np.mean(non_sp_lps)) if non_sp_lps else -4.0
        return ph_idx_seq, ph_time_int, mean_lp, ph_pos_lps


def _even_word_spans(word_count: int, wav_length: float) -> list[HubertFaWordSpan]:
    if word_count <= 0:
        return []
    dur = max(0.05 * word_count, wav_length)
    step = dur / word_count
    return [
        HubertFaWordSpan(word_idx=i, start_sec=i * step, end_sec=(i + 1) * step)
        for i in range(word_count)
    ]


def _load_dictionary(dict_path: Path) -> dict[str, list[str]]:
    mapping: dict[str, list[str]] = {}
    if not dict_path.is_file():
        return mapping
    for line in dict_path.read_text(encoding="utf-8", errors="replace").splitlines():
        raw = line.strip()
        if not raw or "\t" not in raw:
            continue
        word, ph_str = raw.split("\t", 1)
        key = word.strip()
        phs = [p.strip() for p in ph_str.strip().split() if p.strip() and p.strip() != "SP"]
        if key and phs:
            mapping[key] = phs
    return mapping


def _resolve_dict_file(model_dir: Path, rel_hint: str) -> Path | None:
    name = Path(rel_hint).name
    candidates = [
        model_dir / rel_hint,
        model_dir / "dictionaries" / name,
        model_dir / name,
    ]
    for cand in candidates:
        if cand.is_file():
            return cand
    found = next(model_dir.rglob(name), None)
    return found


def _japanese_romaji_to_phonemes(romaji: str, ja_dict: dict[str, list[str]]) -> list[str]:
    clean = re.sub(r"[^a-z]", "", romaji.lower())
    if not clean:
        return []
    out: list[str] = []
    pos = 0
    n = len(clean)
    max_key_len = max((len(k) for k in ja_dict), default=4)

    while pos < n:
        # Handle sokuon (small tsu): 'tch' or doubled consonant
        if pos + 3 <= n and clean[pos : pos + 3] == "tch" and "cl" in ja_dict:
            out.extend(ja_dict["cl"])
            pos += 1
            continue
        if (
            pos + 1 < n
            and clean[pos] == clean[pos + 1]
            and clean[pos] in _JA_GEMINATE_CONSONANTS
            and "cl" in ja_dict
        ):
            out.extend(ja_dict["cl"])
            pos += 1
            continue

        matched = False
        for k_len in range(min(max_key_len, n - pos), 0, -1):
            sub = clean[pos : pos + k_len]
            if sub in ja_dict:
                out.extend(ja_dict[sub])
                pos += k_len
                matched = True
                break
        if matched:
            continue

        if clean[pos] == "m" and pos + 1 < n and clean[pos + 1] in "bpm" and "n" in ja_dict:
            out.extend(ja_dict["n"])
            pos += 1
            continue

        return []
    return out


class HubertFaOnnxAligner(BaseForcedAligner):
    """ONNX Runtime singing-voice forced aligner backed by wolfgitpr/HubertFA v0.0.7."""

    def __init__(self, model_dir: Path | None = None) -> None:
        base_dir = model_dir if model_dir is not None else ensure_hubertfa_model()
        self.model_dir = base_dir
        self.model_path = base_dir / "model.onnx"
        self.vocab = json.loads((base_dir / "vocab.json").read_text(encoding="utf-8"))
        self.config = json.loads((base_dir / "config.json").read_text(encoding="utf-8"))

        mel_cfg = self.config.get("mel_spec_config", {})
        self.sample_rate = int(mel_cfg.get("sample_rate", 44100))
        self.hop_size = int(mel_cfg.get("hop_size", 512))
        self.language_prefix = bool(self.vocab.get("language_prefix", True))
        self.vocab_map: dict[str, int] = dict(self.vocab["vocab"])

        dict_cfg = self.vocab.get("dictionaries") or {
            "zh": "dictionaries/opencpop-extension.txt",
            "ja": "dictionaries/japanese_dict_full.txt",
            "en": "dictionaries/ds_cmudict-07b.txt",
        }
        self.dicts: dict[str, dict[str, list[str]]] = {}
        for lang, rel in dict_cfg.items():
            resolved = _resolve_dict_file(base_dir, str(rel))
            self.dicts[lang] = _load_dictionary(resolved) if resolved is not None else {}

        self.decoder = HubertFaDecoder(self.vocab, sample_rate=self.sample_rate, hop_size=self.hop_size)
        self.session, self.device_label = create_ort_session(self.model_path)
        self.input_name = self.session.get_inputs()[0].name
        self.output_names = [o.name for o in self.session.get_outputs()]
        self.engine_name = "HubertFA-Singing"

    def _lookup_token_phonemes(self, tok: str, line_lang: str) -> list[str]:
        core = tok.strip(_STRIP_EDGE_PUNCT)
        if not core:
            return []

        tok_lang = detect_token_language(core, line_lang)
        raw_phs: list[str] = []
        used_lang = tok_lang

        if tok_lang == "zh":
            zh_dict = self.dicts.get("zh", {})
            py = get_mandarin_pinyin(core)
            for cand in (py, py.replace("ü", "v"), py.replace("ü", "u"), py.replace("v", "u")):
                if cand and cand in zh_dict:
                    raw_phs = zh_dict[cand]
                    break
        elif tok_lang == "ja":
            ja_dict = self.dicts.get("ja", {})
            has_trailing_sokuon = core.endswith(("っ", "ッ"))
            stem = core[:-1] if has_trailing_sokuon else core
            if stem:
                rom = get_japanese_romaji(stem)
                raw_phs = _japanese_romaji_to_phonemes(rom, ja_dict)
            if has_trailing_sokuon and "cl" in ja_dict and (raw_phs or not stem):
                raw_phs = list(raw_phs) + list(ja_dict["cl"])
        elif tok_lang == "en":
            en_dict = self.dicts.get("en", {})
            low = core.lower()
            if low in en_dict:
                raw_phs = en_dict[low]
            elif "-" in low:
                combined: list[str] = []
                ok = True
                for part in low.split("-"):
                    if part in en_dict:
                        combined.extend(en_dict[part])
                    else:
                        ok = False
                        break
                if ok:
                    raw_phs = combined
            elif "'" in low:
                stem = low.split("'", 1)[0]
                if stem in en_dict:
                    raw_phs = en_dict[stem]

        if not raw_phs:
            return []

        prefixed = [f"{used_lang}/{ph}" if (self.language_prefix and ph != "SP") else ph for ph in raw_phs]
        if all(ph in self.vocab_map for ph in prefixed):
            return prefixed
        return []

    def encode_line_to_phonemes(
        self,
        text: str,
        language_hint: str | None = None,
    ) -> HubertFaEncodedLine:
        line_lang = language_hint or detect_line_language(text)
        tokens = tokenize_lyric_line(text)
        ph_seq: list[str] = ["SP"]
        ph_idx_to_word_idx: list[int] = [-1]
        word_seq: list[str] = []
        word_idx_to_token_idx: list[int] = []

        content_count = 0
        mapped_count = 0

        for tok_idx, tok in enumerate(tokens):
            core = tok.strip(_STRIP_EDGE_PUNCT)
            if not core:
                continue
            content_count += 1
            phs = self._lookup_token_phonemes(tok, line_lang)
            if not phs:
                continue
            w_idx = len(word_seq)
            word_seq.append(tok)
            word_idx_to_token_idx.append(tok_idx)
            mapped_count += 1
            for ph in phs:
                ph_seq.append(ph)
                ph_idx_to_word_idx.append(w_idx)
            if ph_seq[-1] != "SP":
                ph_seq.append("SP")
                ph_idx_to_word_idx.append(-1)

        return HubertFaEncodedLine(
            tokens=tokens,
            ph_seq=ph_seq,
            word_seq=word_seq,
            ph_idx_to_word_idx=ph_idx_to_word_idx,
            word_idx_to_token_idx=word_idx_to_token_idx,
            content_token_count=content_count,
            mapped_token_count=mapped_count,
        )

    def can_align_line(self, text: str, language_hint: str | None = None) -> bool:
        enc = self.encode_line_to_phonemes(text, language_hint=language_hint)
        return enc.mapped_token_count > 0 and enc.coverage_ratio >= 0.5

    def _run_session(self, wav: np.ndarray) -> dict[str, np.ndarray]:
        inp = wav.astype(np.float32, copy=False)[np.newaxis, :]
        try:
            outputs = self.session.run(self.output_names, {self.input_name: inp})
        except Exception:
            self.session, self.device_label = create_ort_session(self.model_path, providers=["CPUExecutionProvider"])
            self.input_name = self.session.get_inputs()[0].name
            self.output_names = [o.name for o in self.session.get_outputs()]
            outputs = self.session.run(self.output_names, {self.input_name: inp})
        return dict(zip(self.output_names, outputs))

    def align_window_at_sr(
        self,
        mono_audio: np.ndarray,
        sample_rate: int,
        window_start_ms: int,
        text: str,
        language_hint: str | None = None,
    ) -> tuple[list[AlignedCellTiming], float]:
        enc = self.encode_line_to_phonemes(text, language_hint=language_hint)
        if not enc.tokens:
            return [], 40.0

        wav = to_mono_sr(mono_audio, source_sr=sample_rate, target_sr=self.sample_rate)
        wav_length = wav.size / float(self.sample_rate)
        if wav.size < int(0.05 * self.sample_rate) or not enc.word_seq:
            dur_ms = max(len(enc.tokens) * 120, int(round(wav_length * 1000.0)))
            step = dur_ms / len(enc.tokens)
            return [
                AlignedCellTiming(
                    text=t,
                    start_ms=window_start_ms + int(round(i * step)),
                    end_ms=window_start_ms + int(round((i + 1) * step)),
                    confidence=40.0,
                )
                for i, t in enumerate(enc.tokens)
            ], 40.0

        results = self._run_session(wav)
        word_spans, line_conf = self.decoder.decode(
            ph_frame_logits=results["ph_frame_logits"],
            ph_edge_logits=results["ph_edge_logits"],
            wav_length=wav_length,
            ph_seq=enc.ph_seq,
            word_seq=enc.word_seq,
            ph_idx_to_word_idx=enc.ph_idx_to_word_idx,
        )

        mapped_by_tok_idx: dict[int, tuple[int, int]] = {}
        for span in word_spans:
            if 0 <= span.word_idx < len(enc.word_idx_to_token_idx):
                tok_idx = enc.word_idx_to_token_idx[span.word_idx]
                s_ms = window_start_ms + int(round(span.start_sec * 1000.0))
                e_ms = window_start_ms + int(round(span.end_sec * 1000.0))
                mapped_by_tok_idx[tok_idx] = (s_ms, max(s_ms, e_ms))

        cells: list[AlignedCellTiming] = []
        for idx, tok in enumerate(enc.tokens):
            if idx in mapped_by_tok_idx:
                s_ms, e_ms = mapped_by_tok_idx[idx]
                cells.append(AlignedCellTiming(text=tok, start_ms=s_ms, end_ms=e_ms, confidence=line_conf))
            else:
                prev_end = cells[-1].end_ms if cells else window_start_ms
                cells.append(AlignedCellTiming(text=tok, start_ms=prev_end, end_ms=prev_end + 80, confidence=line_conf))

        return cells, line_conf

    def align_lines_chunk_at_sr(
        self,
        mono_audio: np.ndarray,
        sample_rate: int,
        window_start_ms: int,
        line_texts: list[str],
        language_hint: str | None = None,
    ) -> list[tuple[list[AlignedCellTiming], float]]:
        """Align a contiguous phrase chunk of multiple lines in one HubertFA forward/DP pass."""
        if not line_texts:
            return []
        if len(line_texts) == 1:
            return [
                self.align_window_at_sr(
                    mono_audio=mono_audio,
                    sample_rate=sample_rate,
                    window_start_ms=window_start_ms,
                    text=line_texts[0],
                    language_hint=language_hint,
                )
            ]

        encoded_lines = [
            self.encode_line_to_phonemes(text, language_hint=language_hint)
            for text in line_texts
        ]
        ph_seq: list[str] = ["SP"]
        ph_idx_to_word_idx: list[int] = [-1]
        word_seq: list[str] = []
        word_owner: list[tuple[int, int]] = []

        for line_idx, enc in enumerate(encoded_lines):
            local_w_to_global: dict[int, int] = {}
            for ph, local_w_idx in zip(enc.ph_seq, enc.ph_idx_to_word_idx):
                if ph == "SP":
                    if ph_seq[-1] != "SP":
                        ph_seq.append("SP")
                        ph_idx_to_word_idx.append(-1)
                    continue
                if local_w_idx < 0:
                    continue
                if local_w_idx not in local_w_to_global:
                    g_w_idx = len(word_seq)
                    word_seq.append(enc.word_seq[local_w_idx])
                    word_owner.append((line_idx, enc.word_idx_to_token_idx[local_w_idx]))
                    local_w_to_global[local_w_idx] = g_w_idx
                else:
                    g_w_idx = local_w_to_global[local_w_idx]
                ph_seq.append(ph)
                ph_idx_to_word_idx.append(g_w_idx)
            if ph_seq[-1] != "SP":
                ph_seq.append("SP")
                ph_idx_to_word_idx.append(-1)

        wav = to_mono_sr(mono_audio, source_sr=sample_rate, target_sr=self.sample_rate)
        wav_length = wav.size / float(self.sample_rate)
        if wav.size < int(0.05 * self.sample_rate) or not word_seq:
            total_toks = max(1, sum(len(enc.tokens) for enc in encoded_lines))
            dur_ms = max(total_toks * 120, int(round(wav_length * 1000.0)))
            step = dur_ms / total_toks
            cursor_idx = 0
            fallback_out: list[tuple[list[AlignedCellTiming], float]] = []
            for enc in encoded_lines:
                line_cells: list[AlignedCellTiming] = []
                for tok in enc.tokens:
                    s_ms = window_start_ms + int(round(cursor_idx * step))
                    e_ms = window_start_ms + int(round((cursor_idx + 1) * step))
                    line_cells.append(AlignedCellTiming(text=tok, start_ms=s_ms, end_ms=e_ms, confidence=40.0))
                    cursor_idx += 1
                fallback_out.append((line_cells, 40.0))
            return fallback_out

        results = self._run_session(wav)
        word_spans, chunk_conf = self.decoder.decode(
            ph_frame_logits=results["ph_frame_logits"],
            ph_edge_logits=results["ph_edge_logits"],
            wav_length=wav_length,
            ph_seq=ph_seq,
            word_seq=word_seq,
            ph_idx_to_word_idx=ph_idx_to_word_idx,
        )

        mapped_by_line: dict[int, dict[int, tuple[int, int, float]]] = {}
        line_confs_raw: dict[int, list[float]] = {}
        for span in word_spans:
            if 0 <= span.word_idx < len(word_owner):
                line_idx, tok_idx = word_owner[span.word_idx]
                s_ms = window_start_ms + int(round(span.start_sec * 1000.0))
                e_ms = window_start_ms + int(round(span.end_sec * 1000.0))
                mapped_by_line.setdefault(line_idx, {})[tok_idx] = (s_ms, max(s_ms, e_ms), span.confidence)
                line_confs_raw.setdefault(line_idx, []).append(span.confidence)

        out: list[tuple[list[AlignedCellTiming], float]] = []
        cursor_ms = window_start_ms
        for line_idx, enc in enumerate(encoded_lines):
            w_confs = line_confs_raw.get(line_idx)
            line_conf = round(float(np.mean(w_confs)), 1) if w_confs else chunk_conf
            line_mapped = mapped_by_line.get(line_idx, {})
            cells: list[AlignedCellTiming] = []
            for tok_idx, tok in enumerate(enc.tokens):
                if tok_idx in line_mapped:
                    s_ms, e_ms, w_conf = line_mapped[tok_idx]
                    cells.append(AlignedCellTiming(text=tok, start_ms=s_ms, end_ms=e_ms, confidence=w_conf))
                    cursor_ms = max(cursor_ms, e_ms)
                else:
                    s_ms = cells[-1].end_ms if cells else cursor_ms
                    e_ms = s_ms + 80
                    cells.append(AlignedCellTiming(text=tok, start_ms=s_ms, end_ms=e_ms, confidence=line_conf))
                    cursor_ms = max(cursor_ms, e_ms)
            out.append((cells, line_conf))
        return out

    def align_window(
        self,
        mono_16k: np.ndarray,
        window_start_ms: int,
        text: str,
        language_hint: str | None = None,
    ) -> tuple[list[AlignedCellTiming], float]:
        return self.align_window_at_sr(
            mono_audio=mono_16k,
            sample_rate=16000,
            window_start_ms=window_start_ms,
            text=text,
            language_hint=language_hint,
        )

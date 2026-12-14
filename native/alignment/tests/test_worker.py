"""Unit and local integration tests for spw_lyrics_worker."""

from __future__ import annotations

import base64
import json
from pathlib import Path

import numpy as np
import pytest

from spw_lyrics_worker.ctc_aligner import (
    AlignedCellTiming,
    BaseForcedAligner,
    ctc_viterbi_align,
)
from spw_lyrics_worker.pipeline import AlignmentPipeline
from spw_lyrics_worker.postprocess import estimate_global_offset_ms, score_line_confidence
from spw_lyrics_worker.tokenizer import encode_line_for_vocab, tokenize_lyric_line


SAMPLE_VOCAB = {
    "<blank>": 0,
    "<pad>": 1,
    "</s>": 2,
    "<unk>": 3,
    "'": 28,
    **{chr(ord("a") + i): 4 + i for i in range(26)},
}


def test_tokenizer_handles_zh_ja_ko_en_and_punctuation():
    ja = tokenize_lyric_line("しゃべりながらHello, 世界！")
    assert ja == ["しゃ", "べ", "り", "な", "が", "ら", "Hello, ", "世", "界！"]

    enc_zh = encode_line_for_vocab("你好，世界！", SAMPLE_VOCAB)
    assert enc_zh.language == "zh"
    assert [t.text for t in enc_zh.tokens] == ["你", "好，", "世", "界！"]
    assert len(enc_zh.token_ids) > 0

    enc_ko = encode_line_for_vocab("사랑해", SAMPLE_VOCAB)
    assert enc_ko.language == "ko"
    assert [t.text for t in enc_ko.tokens] == ["사", "랑", "해"]
    assert all(t.roman != "" for t in enc_ko.tokens)


def test_ctc_viterbi_align_finds_expected_frames_with_repeated_chars():
    # Sequence: "l", "l" (token IDs [15, 15]) -> blank must separate repeated IDs
    t_len = 12
    v_len = 32
    log_probs = np.full((t_len, v_len), -8.0, dtype=np.float32)
    log_probs[:, 0] = -0.2  # blank baseline
    # Put first 'l' around frames 2..3, blank at 4..5, second 'l' at 6..8
    log_probs[2:4, 15] = -0.05
    log_probs[2:4, 0] = -4.0
    log_probs[4:6, 0] = -0.02
    log_probs[6:9, 15] = -0.05
    log_probs[6:9, 0] = -4.0

    spans, overall_lp = ctc_viterbi_align(log_probs, [15, 15], blank_id=0)
    assert len(spans) == 2
    assert spans[0][0] <= 2 and spans[0][1] >= 3
    assert spans[1][0] >= 6 and spans[1][1] >= 8
    assert spans[0][1] < spans[1][0]
    assert overall_lp > -1.0


def test_window_offset_and_retry_score():
    frame_ms = 20.0
    rms = np.full(500, 0.005, dtype=np.float32)  # 10 seconds
    # Put actual singing energy shifted +1200ms relative to nominal [1000..3000], [4000..6000]
    rms[110:210] = 0.25  # 2200..4200 ms
    rms[260:360] = 0.25  # 5200..7200 ms
    offset = estimate_global_offset_ms(rms, frame_ms, [(1000, 3000), (4000, 6000)])
    assert 950 <= offset <= 1450

    cells = [
        AlignedCellTiming(text="你", start_ms=2200, end_ms=2450, confidence=92.0),
        AlignedCellTiming(text="好", start_ms=2500, end_ms=2700, confidence=90.0),
    ]
    score = score_line_confidence(cells, 90.0, rms, frame_ms)
    assert 80.0 <= score <= 99.5


class _StubAligner(BaseForcedAligner):
    engine_name = "StubAligner"
    device_label = "CPU"

    def align_window(
        self,
        mono_16k: np.ndarray,
        window_start_ms: int,
        text: str,
        language_hint: str | None = None,
    ):
        tokens = tokenize_lyric_line(text)
        cells = []
        cursor = window_start_ms + 800
        for tok in tokens:
            cells.append(AlignedCellTiming(text=tok, start_ms=cursor, end_ms=cursor + 200, confidence=91.0))
            cursor += 220
        return cells, 91.0


@pytest.mark.parametrize(
    ("offset", "source_start"),
    [("+500", 1000), ("-500", 2000), ("invalid", 1500), ("9" * 100, 1500)],
)
def test_source_offset_consumed_once_before_alignment(monkeypatch, offset, source_start):
    # The stub aligns to window start + 800 ms, exposing the actual window supplied.
    monkeypatch.setattr(
        "spw_lyrics_worker.pipeline.decode_audio_pcm",
        lambda *a, **kw: np.zeros((1, 64000), dtype=np.float32),
    )
    doc = {
        "headers": {"ti": "Demo", "offset": offset},
        "lines": [
            {
                "startMs": 200, "endMs": 800, "isMetadataLine": True,
                "cells": [{"startMs": 200, "endMs": 800, "text": "作词：Tester"}],
            },
            {
                "startMs": source_start, "endMs": 3000,
                "cells": [{"startMs": source_start, "endMs": 3000, "text": "你好"}],
                "translations": ["Hello"], "romanizations": ["ni hao"],
            },
        ],
    }
    pipeline = AlignmentPipeline(aligner_factory=_StubAligner)
    result = pipeline.run("demo.wav", doc, vocal_separation=False, global_offset=False)

    assert result["headers"] == {"ti": "Demo"}
    assert result["audioDurationMs"] == 4000
    assert len(np.frombuffer(base64.b64decode(result["rms"]), dtype="<f4")) == 200
    assert not result["onsetRms"]
    assert result["lines"][1]["pauseAfter"] == [False, False]
    credit, singing = result["lines"]
    assert singing["startMs"] == singing["cells"][0]["startMs"] == 1500
    assert singing["translations"] == ["Hello"]
    assert singing["romanizations"] == ["ni hao"]
    shift = 1500 - source_start
    assert credit["startMs"] == credit["cells"][0]["startMs"] == max(0, 200 + shift)
    assert credit["endMs"] == credit["cells"][0]["endMs"] == 800 + shift
    assert doc["headers"]["offset"] == offset
    assert doc["lines"][0]["cells"][0]["startMs"] == 200


def test_trim_window_silence_ms_cuts_long_instrumental_lead_and_tail():
    from spw_lyrics_worker.postprocess import trim_window_silence_ms

    frame_ms = 20.0
    rms = np.full(400, 0.002, dtype=np.float32)  # 8 seconds
    # Singing strictly between 3000ms and 5000ms (frames 150..250)
    rms[150:250] = 0.25
    ws, we = trim_window_silence_ms(rms, frame_ms, win_start_ms=0, win_end_ms=8000)
    assert 2500 <= ws <= 2850
    assert 5200 <= we <= 5500


def test_tokenizer_pause_flags_and_mms_pinyin_mapping():
    from spw_lyrics_worker.tokenizer import _mandarin_pinyin_to_mms_phonetic

    enc = encode_line_for_vocab("你好 世，界", SAMPLE_VOCAB)
    assert [t.has_pause_after for t in enc.tokens] == [False, True, True, False]
    assert _mandarin_pinyin_to_mms_phonetic("qing") == "qing"
    assert _mandarin_pinyin_to_mms_phonetic("xue") == "xue"
    assert _mandarin_pinyin_to_mms_phonetic("zhui") == "zhui"
    assert _mandarin_pinyin_to_mms_phonetic("lü") == "lu"


def test_hubertfa_decoder_finds_expected_phoneme_and_word_boundaries():
    from spw_lyrics_worker.hubertfa_aligner import HubertFaDecoder

    vocab = {
        "vocab": {"SP": 0, "zh/n": 1, "zh/i": 2, "zh/h": 3, "zh/ao": 4},
        "vocab_size": 5,
    }
    dec = HubertFaDecoder(vocab=vocab, sample_rate=44100, hop_size=512)
    T = 40
    ph_logits = np.full((1, 5, T), -6.0, dtype=np.float32)
    edge_logits = np.full((1, T), -5.0, dtype=np.float32)

    ph_logits[0, 0, 0:4] = 4.0      # SP
    ph_logits[0, 1, 4:10] = 4.0     # zh/n
    ph_logits[0, 2, 10:18] = 4.0    # zh/i
    ph_logits[0, 0, 18:22] = 4.0    # SP
    ph_logits[0, 3, 22:28] = 4.0    # zh/h
    ph_logits[0, 4, 28:36] = 4.0    # zh/ao
    ph_logits[0, 0, 36:40] = 4.0    # SP
    for b in (4, 10, 18, 22, 28, 36):
        edge_logits[0, b] = 5.0

    ph_seq = ["SP", "zh/n", "zh/i", "SP", "zh/h", "zh/ao", "SP"]
    word_seq = ["你", "好"]
    ph_to_w = [-1, 0, 0, -1, 1, 1, -1]
    wav_len = (T * 512) / 44100.0
    spans, conf = dec.decode(ph_logits, edge_logits, wav_len, ph_seq, word_seq, ph_to_w)
    assert len(spans) == 2
    assert spans[0].start_sec < spans[0].end_sec <= spans[1].start_sec < spans[1].end_sec
    assert 0.02 <= spans[0].start_sec <= 0.12
    assert spans[1].end_sec >= 0.35
    assert conf > 60.0

    # Short T < S safety fallback must never crash
    short_spans, short_conf = dec.decode(ph_logits[:, :, :2], edge_logits[:, :2], 0.02, ph_seq, word_seq, ph_to_w)
    assert len(short_spans) == 2
    assert short_conf == 40.0


def test_hubertfa_g2p_multilingual_and_coverage_fallback(tmp_path: Path, monkeypatch):
    from spw_lyrics_worker.hubertfa_aligner import HubertFaOnnxAligner

    hfa_dir = tmp_path / "hubertfa"
    dicts_dir = hfa_dir / "dictionaries"
    dicts_dir.mkdir(parents=True)
    (hfa_dir / "config.json").write_text(json.dumps({"mel_spec_config": {"sample_rate": 44100, "hop_size": 512}}), encoding="utf-8")
    (hfa_dir / "model.onnx").write_bytes(b"stub-onnx")
    vocab = {
        "vocab": {
            "SP": 0, "zh/n": 1, "zh/i": 2, "zh/sh": 3, "zh/iii": 4,
            "ja/cl": 5, "ja/k": 6, "ja/i": 7, "ja/t": 8, "ja/a": 9,
            "en/hh": 10, "en/ah": 11, "en/l": 12, "en/ow": 13,
        },
        "vocab_size": 14,
        "language_prefix": True,
        "dictionaries": {
            "zh": "dictionaries/opencpop-extension.txt",
            "ja": "dictionaries/japanese_dict_full.txt",
            "en": "dictionaries/ds_cmudict-07b.txt",
        },
    }
    (hfa_dir / "vocab.json").write_text(json.dumps(vocab), encoding="utf-8")
    (dicts_dir / "opencpop-extension.txt").write_text("ni\tn i\nshi\tsh iii\n", encoding="utf-8")
    (dicts_dir / "japanese_dict_full.txt").write_text("cl\tcl\nki\tk i\nta\tt a\n", encoding="utf-8")
    (dicts_dir / "ds_cmudict-07b.txt").write_text("hello\thh ah l ow\n", encoding="utf-8")

    class _FakeInput:
        name = "waveform"

    class _FakeOutput:
        def __init__(self, name):
            self.name = name

    class _FakeSess:
        def get_inputs(self):
            return [_FakeInput()]

        def get_outputs(self):
            return [_FakeOutput("ph_frame_logits"), _FakeOutput("ph_edge_logits")]

    monkeypatch.setattr("spw_lyrics_worker.hubertfa_aligner.create_ort_session", lambda *a, **kw: (_FakeSess(), "CPU"))
    aligner = HubertFaOnnxAligner(model_dir=hfa_dir)

    assert aligner.can_align_line("你 Hello 是") is True
    enc_mix = aligner.encode_line_to_phonemes("你 Hello!")
    assert enc_mix.word_seq == ["你 ", "Hello!"]
    assert "zh/n" in enc_mix.ph_seq and "en/hh" in enc_mix.ph_seq

    enc_ja = aligner.encode_line_to_phonemes("きった")
    assert "ja/cl" in enc_ja.ph_seq
    assert aligner.can_align_line("사랑해") is False


def test_trim_window_silence_skips_high_noise_floor_and_keeps_quiet_singing():
    from spw_lyrics_worker.postprocess import trim_window_silence_ms

    frame_ms = 20.0
    # Case 1: High-noise unseparated track (global_noise >= 0.12 * global_peak) must NOT be trimmed
    high_noise = np.full(400, 0.12, dtype=np.float32)
    high_noise[150:250] = 0.25
    assert trim_window_silence_ms(high_noise, frame_ms, 0, 8000) == (0, 8000)

    # Case 2: Separated vocal with soft opening (0.04) and louder climax (0.40) must NOT clip quiet singing
    clean_vocal = np.full(500, 0.0002, dtype=np.float32)  # true clean separated floor
    clean_vocal[100:250] = 0.04   # quiet verse opening (2.0s..5.0s)
    clean_vocal[250:350] = 0.40   # loud chorus ending (5.0s..7.0s)
    ws, we = trim_window_silence_ms(clean_vocal, frame_ms, 1500, 7500)
    assert ws <= 1800
    assert we >= 7300


def test_mdx_separator_uses_window_sum_scaling(tmp_path: Path, monkeypatch):
    from spw_lyrics_worker.vocal_separator import MdxVocalSeparator

    stub_model = tmp_path / "Kim_Vocal_2.onnx"
    stub_model.write_bytes(b"stub")

    class _FakeInput:
        name = "input"
        shape = [1, 4, 3072, 256]

    observed_max = []

    class _IdentityMdxSess:
        def get_inputs(self):
            return [_FakeInput()]

        def run(self, _out, feed):
            arr = feed["input"]
            observed_max.append(float(np.max(np.abs(arr))))
            return [arr]

    monkeypatch.setattr("spw_lyrics_worker.vocal_separator.create_ort_session", lambda *a, **kw: (_IdentityMdxSess(), "CPU"))
    sep = MdxVocalSeparator(model_path=stub_model)
    assert abs(sep.window_sum - (sep.n_fft * 0.5)) < 2.0

    # 2 seconds of 440 Hz tone at amplitude 0.25 -> identity ONNX output must reconstruct ~0.25 (not scaled by 3840x)
    t = np.arange(44100 * 2, dtype=np.float32) / 44100.0
    stereo = np.vstack([0.25 * np.sin(2 * np.pi * 440.0 * t), 0.25 * np.sin(2 * np.pi * 440.0 * t)]).astype(np.float32)
    out = sep.separate(stereo)
    assert observed_max and observed_max[0] > 50.0  # properly scaled up to torch.stft magnitude
    mid_rms_in = float(np.sqrt(np.mean(stereo[0, 10000:-10000] ** 2)))
    mid_rms_out = float(np.sqrt(np.mean(out[0, 10000:-10000] ** 2)))
    assert abs(mid_rms_out - mid_rms_in) < 0.03


def test_hubertfa_chunked_multiline_and_calibrated_confidence(tmp_path: Path, monkeypatch):
    from spw_lyrics_worker.hubertfa_aligner import HubertFaDecoder, HubertFaOnnxAligner, _lp_to_confidence

    # Calibrated confidence: sharp peak (~ -0.05.. -0.5) >= 85, poor noisy (-3.5) < 60
    assert _lp_to_confidence(-0.45) >= 88.0
    assert _lp_to_confidence(-3.5) < 55.0

    hfa_dir = tmp_path / "hfa_chunk"
    dicts_dir = hfa_dir / "dictionaries"
    dicts_dir.mkdir(parents=True)
    hop = 441  # 10ms per frame at 44.1 kHz
    (hfa_dir / "config.json").write_text(
        json.dumps({"mel_spec_config": {"sample_rate": 44100, "hop_size": hop}}),
        encoding="utf-8",
    )
    (hfa_dir / "model.onnx").write_bytes(b"stub")
    vocab = {
        "vocab": {"SP": 0, "zh/n": 1, "zh/i": 2, "zh/h": 3, "zh/ao": 4, "zh/sh": 5, "zh/iii": 6},
        "vocab_size": 7,
        "language_prefix": True,
        "dictionaries": {"zh": "dictionaries/opencpop-extension.txt"},
    }
    (hfa_dir / "vocab.json").write_text(json.dumps(vocab), encoding="utf-8")
    (dicts_dir / "opencpop-extension.txt").write_text("ni\tn i\nhao\th ao\nshi\tsh iii\n", encoding="utf-8")

    # Sequence across 2 lines: SP, ni, SP, hao, SP, shi, SP (160 frames = 1.6s)
    T = 160
    ph_logits = np.full((1, 7, T), -6.0, dtype=np.float32)
    edge_logits = np.full((1, T), -5.0, dtype=np.float32)
    ph_logits[0, 0, 0:15] = 4.0     # SP
    ph_logits[0, 1, 15:25] = 4.0    # n
    ph_logits[0, 2, 25:40] = 4.0    # i
    ph_logits[0, 0, 40:55] = 4.0    # SP
    ph_logits[0, 3, 55:65] = 4.0    # h
    ph_logits[0, 4, 65:85] = 4.0    # ao
    ph_logits[0, 0, 85:105] = 4.0   # SP
    ph_logits[0, 5, 105:120] = 4.0  # sh
    ph_logits[0, 6, 120:145] = 4.0  # iii
    ph_logits[0, 0, 145:160] = 4.0  # SP
    for b in (15, 25, 40, 55, 65, 85, 105, 120, 145):
        edge_logits[0, b] = 5.0

    class _ChunkSess:
        class _In:
            name = "waveform"
        class _Out:
            def __init__(self, name):
                self.name = name
        def get_inputs(self):
            return [self._In()]
        def get_outputs(self):
            return [self._Out("ph_frame_logits"), self._Out("ph_edge_logits")]
        def run(self, _out, _feed):
            return [ph_logits, edge_logits]

    monkeypatch.setattr("spw_lyrics_worker.hubertfa_aligner.create_ort_session", lambda *a, **kw: (_ChunkSess(), "CPU"))
    aligner = HubertFaOnnxAligner(model_dir=hfa_dir)
    audio = np.zeros(int(44100 * 1.6), dtype=np.float32)
    res = aligner.align_lines_chunk_at_sr(audio, sample_rate=44100, window_start_ms=1000, line_texts=["你好", "是"])
    assert len(res) == 2
    cells1, conf1 = res[0]
    cells2, conf2 = res[1]
    assert [c.text for c in cells1] == ["你", "好"]
    assert [c.text for c in cells2] == ["是"]
    assert 1100 <= cells1[0].start_ms <= 1250
    assert cells1[1].start_ms >= 1500
    assert cells2[0].start_ms >= 2000
    assert conf1 >= 85.0 and conf2 >= 85.0
    _ = HubertFaDecoder  # verify exported


def test_pipeline_no_domino_cascade_and_retries_wide_window(tmp_path: Path, monkeypatch):
    import wave

    wav_path = tmp_path / "retry.wav"
    t_arr = np.arange(16000 * 10) / 16000.0
    env = np.where((t_arr >= 0.7) & (t_arr <= 5.5), 1.0, 0.02)
    samples = (np.sin(2 * np.pi * 440.0 * t_arr) * 8000 * env).astype(np.int16)
    with wave.open(str(wav_path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(16000)
        wf.writeframes(samples.tobytes())

    monkeypatch.setattr("spw_lyrics_worker.audio.find_ffmpeg", lambda: None)

    recorded_windows: list[tuple[str, int, int]] = []

    class _RetryProbeAligner(BaseForcedAligner):
        engine_name = "ProbeAligner"
        device_label = "CPU"

        def align_window(self, mono_16k, window_start_ms, text, language_hint=None):
            win_end_ms = window_start_ms + int(round((mono_16k.size / 16000.0) * 1000.0))
            recorded_windows.append((text, window_start_ms, win_end_ms))
            tokens = tokenize_lyric_line(text)
            if text == "第一" and (win_end_ms - window_start_ms) < 4000:
                # Simulate narrow window missing drifted vocal -> low score & flash cells
                return [
                    AlignedCellTiming(t, window_start_ms + 100 + i * 20, window_start_ms + 115 + i * 20, 42.0)
                    for i, t in enumerate(tokens)
                ], 42.0
            if text == "第一":
                # Wide retry succeeds and even returns late tail 4800ms
                return [
                    AlignedCellTiming("第", window_start_ms + 900, window_start_ms + 1500, 92.0),
                    AlignedCellTiming("一", window_start_ms + 1500, 4800, 92.0),
                ], 92.0
            # Line 2: ensure window start was NOT pushed forward past 3200-800 by Line 1's 4800ms tail
            return [
                AlignedCellTiming(t, 3300 + i * 300, 3600 + i * 300, 90.0)
                for i, t in enumerate(tokens)
            ], 90.0

    pipeline = AlignmentPipeline(aligner_factory=lambda: _RetryProbeAligner())
    doc = {
        "headers": {},
        "lines": [
            {"startMs": 1000, "endMs": 2500, "cells": [{"startMs": 1000, "endMs": 2500, "text": "第一"}], "isMetadataLine": False},
            {"startMs": 3200, "endMs": 4500, "cells": [{"startMs": 3200, "endMs": 4500, "text": "第二"}], "isMetadataLine": False},
        ],
    }
    res = pipeline.run(str(wav_path), doc, vocal_separation=False, global_offset=False)
    # Line 1 was retried with wide window and kept high confidence
    assert any(txt == "第一" and (we - ws) >= 4500 for txt, ws, we in recorded_windows)
    assert res["lines"][0]["confidence"] >= 85.0
    # Line 2's initial window must start at 3200 - 800 = 2400ms (NO domino cascade from line 1!)
    line2_wins = [(ws, we) for txt, ws, we in recorded_windows if txt == "第二"]
    assert line2_wins and line2_wins[0][0] == 2400

"""Unit and HTTP integration tests for spw_lyrics_worker."""

from __future__ import annotations

import json
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

import numpy as np
import pytest

from spw_lyrics_worker.ctc_aligner import (
    AlignedCellTiming,
    BaseForcedAligner,
    ctc_viterbi_align,
)
from spw_lyrics_worker.pipeline import AlignmentPipeline
from spw_lyrics_worker.postprocess import (
    clamp_line_monotonic,
    estimate_global_offset_ms,
    extend_sustain_tails,
    score_line_confidence,
)
from spw_lyrics_worker.server import WorkerRuntime, start_server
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


def test_postprocess_offset_sustain_clamp_and_score():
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
    extended = extend_sustain_tails(cells, rms, frame_ms, line_end_cap_ms=4200)
    assert extended[0].end_ms <= extended[1].start_ms
    assert extended[1].end_ms > 3500  # sustained into vocal tail without crossing cap
    assert extended[1].end_ms <= 4200

    clamped = clamp_line_monotonic(
        [
            AlignedCellTiming("A", 500, 700, 80.0),
            AlignedCellTiming("B", 650, 600, 80.0),
        ]
    )
    assert clamped[0].end_ms <= clamped[1].start_ms
    assert clamped[1].start_ms <= clamped[1].end_ms

    score = score_line_confidence(extended, 90.0, rms, frame_ms)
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
        lambda *a, **kw: np.zeros((64000, 1), dtype=np.float32),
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
    credit, singing = result["lines"]
    assert singing["startMs"] == singing["cells"][0]["startMs"] == 1500
    assert singing["translations"] == ["Hello"]
    assert singing["romanizations"] == ["ni hao"]
    shift = 1500 - source_start
    assert credit["startMs"] == credit["cells"][0]["startMs"] == max(0, 200 + shift)
    assert credit["endMs"] == credit["cells"][0]["endMs"] == 800 + shift
    assert doc["headers"]["offset"] == offset
    assert doc["lines"][0]["cells"][0]["startMs"] == 200


def test_http_server_health_auth_and_align_end_to_end(tmp_path: Path, monkeypatch):
    # Create a tiny valid 4-second 16kHz mono WAV
    import wave

    wav_path = tmp_path / "demo.wav"
    samples = (np.sin(2 * np.pi * 440.0 * np.arange(16000 * 4) / 16000.0) * 8000).astype(np.int16)
    with wave.open(str(wav_path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(16000)
        wf.writeframes(samples.tobytes())

    monkeypatch.setattr("spw_lyrics_worker.audio.find_ffmpeg", lambda: None)
    pipeline = AlignmentPipeline(aligner_factory=lambda: _StubAligner())
    runtime = WorkerRuntime(token="secret-tok", pipeline=pipeline)
    server, rt, port = start_server(port=0, token="secret-tok", runtime=runtime)
    t = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.1}, daemon=True)
    t.start()
    try:
        # 1. Unauthorized rejected
        try:
            urllib.request.urlopen(f"http://127.0.0.1:{port}/health", timeout=3)
            assert False, "Expected 401"
        except urllib.error.HTTPError as exc:
            assert exc.code == 401

        # 2. Authorized health
        req = urllib.request.Request(
            f"http://127.0.0.1:{port}/health",
            headers={"Authorization": "Bearer secret-tok"},
        )
        health = json.loads(urllib.request.urlopen(req, timeout=3).read())
        assert health["status"] == "ok"

        # 3. Submit align task
        body = json.dumps(
            {
                "audioPath": str(wav_path),
                "vocalSeparation": False,
                "globalOffset": True,
                "document": {
                    "headers": {"ti": "Demo"},
                    "lines": [
                        {
                            "startMs": 0,
                            "endMs": 500,
                            "cells": [{"startMs": 0, "endMs": 500, "text": "作词：Tester"}],
                            "isMetadataLine": True,
                        },
                        {
                            "startMs": 500,
                            "endMs": 2500,
                            "cells": [{"startMs": 500, "endMs": 2500, "text": "你好世界"}],
                            "translations": ["Hello world"],
                            "romanizations": [],
                            "isMetadataLine": False,
                        },
                    ],
                },
            }
        ).encode("utf-8")
        req_align = urllib.request.Request(
            f"http://127.0.0.1:{port}/align",
            data=body,
            headers={"Authorization": "Bearer secret-tok", "Content-Type": "application/json"},
            method="POST",
        )
        submitted = json.loads(urllib.request.urlopen(req_align, timeout=5).read())
        task_id = submitted["taskId"]

        deadline = time.time() + 8.0
        final_info = None
        while time.time() < deadline:
            poll_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/tasks/{task_id}",
                headers={"Authorization": "Bearer secret-tok"},
            )
            info = json.loads(urllib.request.urlopen(poll_req, timeout=3).read())
            if info["status"] in ("done", "failed", "cancelled"):
                final_info = info
                break
            time.sleep(0.05)

        assert final_info is not None and final_info["status"] == "done", final_info
        doc = final_info["document"]
        assert doc["headers"]["ti"] == "Demo"
        assert doc["lines"][0]["isMetadataLine"] is True
        sing_line = doc["lines"][1]
        assert sing_line["translations"] == ["Hello world"]
        assert [c["text"] for c in sing_line["cells"]] == ["你", "好", "世", "界"]
        assert sing_line["cells"][0]["startMs"] <= sing_line["cells"][1]["startMs"]
    finally:
        server.shutdown()
        rt.shutdown()
        server.server_close()


def test_resolve_hf_endpoint_accepts_308_redirect(monkeypatch):
    from spw_lyrics_worker.models import resolve_hf_endpoint

    monkeypatch.delenv("HF_ENDPOINT", raising=False)

    def fake_urlopen(req, timeout=4.0):
        raise urllib.error.HTTPError(
            req.full_url,
            308,
            "Permanent Redirect",
            hdrs=None,
            fp=None,
        )

    monkeypatch.setattr("urllib.request.urlopen", fake_urlopen)
    assert resolve_hf_endpoint() == "https://hf-mirror.com"


def test_pipeline_reports_download_stage_when_model_uncached(tmp_path: Path, monkeypatch):
    import wave

    wav_path = tmp_path / "uncached.wav"
    samples = (np.sin(2 * np.pi * 440.0 * np.arange(16000 * 2) / 16000.0) * 6000).astype(np.int16)
    with wave.open(str(wav_path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(16000)
        wf.writeframes(samples.tobytes())

    monkeypatch.setattr("spw_lyrics_worker.audio.find_ffmpeg", lambda: None)
    monkeypatch.setattr("spw_lyrics_worker.pipeline.is_aligner_model_cached", lambda *a, **kw: False)

    progress_events: list[tuple[str, int]] = []
    pipeline = AlignmentPipeline(aligner_factory=lambda: _StubAligner())
    doc = {
        "headers": {},
        "lines": [
            {
                "startMs": 100,
                "endMs": 1500,
                "cells": [{"startMs": 100, "endMs": 1500, "text": "你好"}],
                "isMetadataLine": False,
            }
        ],
    }
    pipeline.run(
        str(wav_path),
        doc,
        vocal_separation=False,
        global_offset=False,
        on_progress=lambda stage, pct: progress_events.append((stage, pct)),
    )
    assert ("waiting_model", 0) in progress_events


def test_recommend_align_variant_by_vram():
    from spw_lyrics_worker.models import recommend_align_variant

    assert recommend_align_variant("CPU", 0) == "q4f16"
    assert recommend_align_variant("CPU", 8192) == "q4f16"
    assert recommend_align_variant("DirectML", 2048) == "q4f16"
    assert recommend_align_variant("DirectML", 4096) == "int8"
    assert recommend_align_variant("DirectML", 8176) == "fp16"
    assert recommend_align_variant("CUDA", 16384) == "fp32"


def test_stream_download_supports_progress_and_http_range_resume(tmp_path: Path):
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
    from spw_lyrics_worker.models import _set_download_state, _stream_download_file, get_model_download_snapshot

    payload = (b"0123456789ABCDEF" * 1024 * 64)  # 1 MiB deterministic blob

    class RangeHandler(BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):
            return

        def do_GET(self):
            rng = self.headers.get("Range")
            if rng and rng.startswith("bytes="):
                start = int(rng.split("=", 1)[1].split("-", 1)[0])
                chunk = payload[start:]
                self.send_response(206)
                self.send_header("Content-Range", f"bytes {start}-{len(payload) - 1}/{len(payload)}")
                self.send_header("Content-Length", str(len(chunk)))
                self.end_headers()
                self.wfile.write(chunk)
            else:
                self.send_response(200)
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

    srv = ThreadingHTTPServer(("127.0.0.1", 0), RangeHandler)
    t = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
    t.start()
    try:
        dest = tmp_path / "model_fp16.onnx"
        part = dest.with_name(dest.name + ".part")
        half = len(payload) // 2
        part.write_bytes(payload[:half])

        url = f"http://127.0.0.1:{srv.server_address[1]}/model_fp16.onnx"
        out = _stream_download_file(
            url=url,
            dest_path=dest,
            model_id="fp16",
            progress_label="高精度版 (FP16)",
        )
        assert out == dest
        assert dest.read_bytes() == payload
        assert not part.exists()
        snap = get_model_download_snapshot()
        assert snap["percent"] == 100
        assert snap["totalBytes"] == len(payload)
    finally:
        _set_download_state(False, model_id="", label="", downloaded=0, total=0)
        srv.shutdown()
        srv.server_close()


def test_http_server_models_catalog_endpoint():
    pipeline = AlignmentPipeline(aligner_factory=lambda: _StubAligner())
    runtime = WorkerRuntime(token="models-tok", pipeline=pipeline)
    server, rt, port = start_server(port=0, token="models-tok", runtime=runtime)
    t = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.1}, daemon=True)
    t.start()
    try:
        req = urllib.request.Request(
            f"http://127.0.0.1:{port}/models",
            headers={"Authorization": "Bearer models-tok"},
        )
        catalog = json.loads(urllib.request.urlopen(req, timeout=3).read())
        assert "device" in catalog
        assert len(catalog["items"]) == 6
        singing_items = [it for it in catalog["items"] if it["kind"] == "singing"]
        align_items = [it for it in catalog["items"] if it["kind"] == "align"]
        vocal_items = [it for it in catalog["items"] if it["kind"] == "vocal"]
        assert len(singing_items) == 1 and singing_items[0]["id"] == "hfa_singing"
        assert len(align_items) == 4
        assert len(vocal_items) == 1
        assert sum(1 for it in align_items if it["recommended"]) == 1
    finally:
        server.shutdown()
        rt.shutdown()
        server.server_close()


def test_start_model_download_marks_active_immediately_before_return(monkeypatch):
    from spw_lyrics_worker.models import _set_download_state

    entered = threading.Event()

    def slow_stub(model_id: str, cancel_event: threading.Event | None = None):
        entered.set()
        if cancel_event is not None:
            cancel_event.wait(timeout=5.0)
        raise InterruptedError("cancelled in test")

    monkeypatch.setattr("spw_lyrics_worker.server.download_model_by_id", slow_stub)

    pipeline = AlignmentPipeline(aligner_factory=lambda: _StubAligner())
    runtime = WorkerRuntime(token="dl-race-tok", pipeline=pipeline)
    server, rt, port = start_server(port=0, token="dl-race-tok", runtime=runtime)
    t = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.1}, daemon=True)
    t.start()
    try:
        req_start = urllib.request.Request(
            f"http://127.0.0.1:{port}/models/download",
            data=json.dumps({"modelId": "fp16"}).encode("utf-8"),
            headers={"Authorization": "Bearer dl-race-tok", "Content-Type": "application/json"},
            method="POST",
        )
        start_resp = json.loads(urllib.request.urlopen(req_start, timeout=3).read())
        assert start_resp["started"] is True
        assert start_resp["modelDownload"]["active"] is True
        assert start_resp["modelDownload"]["modelId"] == "fp16"

        req_health = urllib.request.Request(
            f"http://127.0.0.1:{port}/health",
            headers={"Authorization": "Bearer dl-race-tok"},
        )
        health = json.loads(urllib.request.urlopen(req_health, timeout=3).read())
        assert health["modelDownload"]["active"] is True
        assert health["modelDownload"]["modelId"] == "fp16"
        assert health["modelDownload"]["label"] == "高精度版 (FP16)"

        assert entered.wait(timeout=2.0)

        req_cancel = urllib.request.Request(
            f"http://127.0.0.1:{port}/models/download/cancel",
            data=b"{}",
            headers={"Authorization": "Bearer dl-race-tok", "Content-Type": "application/json"},
            method="POST",
        )
        cancel_resp = json.loads(urllib.request.urlopen(req_cancel, timeout=3).read())
        assert cancel_resp["cancelled"] is True
    finally:
        server.shutdown()
        rt.shutdown()
        server.server_close()
        _set_download_state(False, model_id="", label="", downloaded=0, total=0)


def test_trim_window_silence_ms_cuts_long_instrumental_lead_and_tail():
    from spw_lyrics_worker.postprocess import trim_window_silence_ms

    frame_ms = 20.0
    rms = np.full(400, 0.002, dtype=np.float32)  # 8 seconds
    # Singing strictly between 3000ms and 5000ms (frames 150..250)
    rms[150:250] = 0.25
    ws, we = trim_window_silence_ms(rms, frame_ms, win_start_ms=0, win_end_ms=8000)
    assert 2500 <= ws <= 2850
    assert 5200 <= we <= 5500


def test_legato_bridge_and_duration_smoothing_removes_gaps_and_flashes():
    from spw_lyrics_worker.postprocess import smooth_karaoke_durations

    frame_ms = 20.0
    rms = np.full(300, 0.002, dtype=np.float32)  # 6000ms
    # First phrase active 500..2600ms, silent breath 2600..3050ms, second phrase 3050..4600ms
    rms[25:130] = 0.2
    rms[153:230] = 0.2

    raw_cells = [
        AlignedCellTiming("好", 500, 540, 80.0),    # 40ms flash + 120ms gap
        AlignedCellTiming("久", 660, 740, 80.0),    # 80ms + 160ms gap
        AlignedCellTiming("不", 900, 2100, 80.0),   # long syllable + 100ms gap
        AlignedCellTiming("见 ", 2200, 2400, 80.0), # phrase end + 650ms gap (silent breath)
        AlignedCellTiming("飞", 3050, 3110, 80.0),  # 60ms flash + 140ms gap
        AlignedCellTiming("近", 3250, 4100, 80.0),
    ]
    pause_flags = [False, False, False, True, False, False]
    ext = extend_sustain_tails(raw_cells, rms, frame_ms, line_end_cap_ms=5000, pause_after_flags=pause_flags)
    # Intra-phrase gaps bridged to 0ms; real breath after "见 " preserved
    assert ext[0].end_ms == ext[1].start_ms
    assert ext[1].end_ms == ext[2].start_ms
    assert ext[2].end_ms == ext[3].start_ms
    assert ext[3].end_ms < ext[4].start_ms
    assert ext[4].end_ms == ext[5].start_ms

    smoothed = smooth_karaoke_durations(ext, rms_env=rms, frame_ms=frame_ms, pause_after_flags=pause_flags)
    assert smoothed[0].start_ms == 500
    assert smoothed[3].end_ms == ext[3].end_ms  # phrase boundary preserved
    assert smoothed[4].end_ms == smoothed[5].start_ms
    for c in smoothed:
        assert (c.end_ms - c.start_ms) >= 100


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


def test_safe_extract_hubertfa_zip_flattens_nested_root(tmp_path: Path, monkeypatch):
    import zipfile
    from spw_lyrics_worker.models import _safe_extract_hubertfa_zip, is_hubertfa_cached

    monkeypatch.setenv("SPW_LT_MODELS_DIR", str(tmp_path))
    zpath = tmp_path / "bundle.zip"
    with zipfile.ZipFile(zpath, "w") as zf:
        zf.writestr("__MACOSX/._model.onnx", b"junk")
        zf.writestr("1218_hfa_model_new_dict/model.onnx", b"onnx-bytes")
        zf.writestr("1218_hfa_model_new_dict/config.json", "{}")
        zf.writestr("1218_hfa_model_new_dict/vocab.json", "{}")
        zf.writestr("1218_hfa_model_new_dict/dictionaries/opencpop-extension.txt", "a\ta\n")

    dest = tmp_path / "hubertfa"
    dest.mkdir(parents=True)
    _safe_extract_hubertfa_zip(zpath, dest)
    assert is_hubertfa_cached() is True
    assert (dest / "dictionaries" / "opencpop-extension.txt").is_file()
    assert not (dest / "__MACOSX").exists()


def test_concurrent_hubertfa_download_is_single_flight_and_monotonic(tmp_path: Path, monkeypatch):
    import io
    import zipfile
    from concurrent.futures import ThreadPoolExecutor
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
    from spw_lyrics_worker.models import (
        _set_download_state,
        ensure_hubertfa_model,
        get_model_download_snapshot,
        is_hubertfa_cached,
    )

    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_STORED) as zf:
        zf.writestr("1218_hfa_model_new_dict/model.onnx", b"X" * (768 * 1024))
        zf.writestr("1218_hfa_model_new_dict/config.json", "{}")
        zf.writestr("1218_hfa_model_new_dict/vocab.json", "{}")
    zip_bytes = buf.getvalue()

    req_lock = threading.Lock()
    request_count = 0

    class ThrottledZipHandler(BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):
            return

        def do_GET(self):
            nonlocal request_count
            with req_lock:
                request_count += 1
            self.send_response(200)
            self.send_header("Content-Length", str(len(zip_bytes)))
            self.end_headers()
            step = 128 * 1024
            for pos in range(0, len(zip_bytes), step):
                self.wfile.write(zip_bytes[pos : pos + step])
                self.wfile.flush()
                time.sleep(0.06)

    srv = ThreadingHTTPServer(("127.0.0.1", 0), ThrottledZipHandler)
    srv_thread = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
    srv_thread.start()

    monkeypatch.setenv("SPW_LT_MODELS_DIR", str(tmp_path))
    monkeypatch.setattr(
        "spw_lyrics_worker.models.HUBERTFA_RELEASE_URLS",
        (f"http://127.0.0.1:{srv.server_address[1]}/1218_hfa_model_new_dict.zip",),
    )

    observed_percents: list[int] = []
    stop_sampling = threading.Event()

    def sample_progress():
        while not stop_sampling.is_set():
            snap = get_model_download_snapshot()
            if snap["active"]:
                observed_percents.append(snap["percent"])
            time.sleep(0.02)

    sampler = threading.Thread(target=sample_progress, daemon=True)
    sampler.start()
    try:
        with ThreadPoolExecutor(max_workers=2) as pool:
            f1 = pool.submit(ensure_hubertfa_model)
            f2 = pool.submit(ensure_hubertfa_model)
            r1 = f1.result(timeout=10)
            r2 = f2.result(timeout=10)
        stop_sampling.set()
        sampler.join(timeout=2)
        assert r1 == r2
        assert is_hubertfa_cached() is True
        assert request_count == 1
        assert len(observed_percents) > 0
        for a, b in zip(observed_percents, observed_percents[1:]):
            assert b >= a, f"Percent regressed in {observed_percents}"
    finally:
        stop_sampling.set()
        _set_download_state(False, model_id="", label="", downloaded=0, total=0)
        srv.shutdown()
        srv.server_close()


def test_cancel_active_stream_download_aborts_blocked_socket_immediately(tmp_path: Path, monkeypatch):
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
    from spw_lyrics_worker.models import _set_download_state

    headers_sent = threading.Event()
    release_server = threading.Event()

    class StalledStreamHandler(BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):
            return

        def do_GET(self):
            self.send_response(200)
            self.send_header("Content-Length", str(10 * 1024 * 1024))
            self.end_headers()
            self.wfile.write(b"1234")
            self.wfile.flush()
            headers_sent.set()
            release_server.wait(timeout=15.0)

    srv = ThreadingHTTPServer(("127.0.0.1", 0), StalledStreamHandler)
    srv_t = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
    srv_t.start()

    monkeypatch.setenv("SPW_LT_MODELS_DIR", str(tmp_path))
    monkeypatch.setattr(
        "spw_lyrics_worker.models.HUBERTFA_RELEASE_URLS",
        (f"http://127.0.0.1:{srv.server_address[1]}/1218_hfa_model_new_dict.zip",),
    )

    pipeline = AlignmentPipeline(aligner_factory=lambda: _StubAligner())
    runtime = WorkerRuntime(token="cancel-sock-tok", pipeline=pipeline)
    server, rt, port = start_server(port=0, token="cancel-sock-tok", runtime=runtime)
    t = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
    t.start()
    try:
        req_start = urllib.request.Request(
            f"http://127.0.0.1:{port}/models/download",
            data=json.dumps({"modelId": "hfa_singing"}).encode("utf-8"),
            headers={"Authorization": "Bearer cancel-sock-tok", "Content-Type": "application/json"},
            method="POST",
        )
        urllib.request.urlopen(req_start, timeout=3).read()
        assert headers_sent.wait(timeout=3.0)
        time.sleep(0.05)

        t0 = time.monotonic()
        req_cancel = urllib.request.Request(
            f"http://127.0.0.1:{port}/models/download/cancel",
            data=b"{}",
            headers={"Authorization": "Bearer cancel-sock-tok", "Content-Type": "application/json"},
            method="POST",
        )
        cancel_resp = json.loads(urllib.request.urlopen(req_cancel, timeout=3).read())
        elapsed = time.monotonic() - t0
        assert cancel_resp["cancelled"] is True
        assert elapsed < 2.0

        req_health = urllib.request.Request(
            f"http://127.0.0.1:{port}/health",
            headers={"Authorization": "Bearer cancel-sock-tok"},
        )
        health = json.loads(urllib.request.urlopen(req_health, timeout=3).read())
        assert health["modelDownload"]["active"] is False

        # Ensure download_executor slot releases promptly well under 30s timeout
        deadline = time.monotonic() + 2.5
        while time.monotonic() < deadline:
            if rt.download_cancel is None:
                break
            time.sleep(0.05)
        assert rt.download_cancel is None
    finally:
        release_server.set()
        server.shutdown()
        rt.shutdown()
        server.server_close()
        srv.shutdown()
        srv.server_close()
        _set_download_state(False, model_id="", label="", downloaded=0, total=0)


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


def test_snap_phrase_onsets_to_vocal_trims_pre_breath_lead_without_touching_on_time_lines():
    from spw_lyrics_worker.postprocess import snap_phrase_onsets_to_vocal

    frame_ms = 10.0
    rms = np.full(600, 0.001, dtype=np.float32)  # 6.0s clean noise floor
    # First phrase starts singing at 1150ms (frame 115), second sub-phrase starts at 3200ms (frame 320)
    rms[115:230] = 0.25
    rms[320:450] = 0.25

    cells = [
        AlignedCellTiming("如", 1000, 1500, 88.0),   # 150ms early breath lead -> should snap near 1140ms
        AlignedCellTiming("线 ", 1500, 2200, 88.0),  # legato non-initial -> untouched
        AlignedCellTiming("那", 3000, 3500, 88.0),   # post-gap (800ms >= 150ms), 200ms early -> snap near 3190ms
        AlignedCellTiming("么", 3500, 4000, 88.0),   # legato -> untouched
    ]
    snapped = snap_phrase_onsets_to_vocal(cells, rms, frame_ms=frame_ms)
    assert 1130 <= snapped[0].start_ms <= 1160
    assert snapped[1].start_ms == 1500
    assert 3180 <= snapped[2].start_ms <= 3210
    assert snapped[3].start_ms == 3500

    # Already on-time line must remain unchanged
    ontime = [AlignedCellTiming("飞", 1150, 1500, 90.0)]
    assert snap_phrase_onsets_to_vocal(ontime, rms, frame_ms=frame_ms)[0].start_ms == 1150

    # Noisy unseparated track must remain untouched
    noisy = np.full(600, 0.08, dtype=np.float32)
    noisy[115:230] = 0.25
    assert snap_phrase_onsets_to_vocal(cells, noisy, frame_ms=frame_ms)[0].start_ms == 1000


def test_http_server_shutdown_endpoint():
    pipeline = AlignmentPipeline(aligner_factory=lambda: _StubAligner())
    runtime = WorkerRuntime(token="stop-tok", pipeline=pipeline)
    server, rt, port = start_server(port=0, token="stop-tok", runtime=runtime)
    t = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
    t.start()
    try:
        req = urllib.request.Request(
            f"http://127.0.0.1:{port}/shutdown",
            data=b"{}",
            headers={"Authorization": "Bearer stop-tok", "Content-Type": "application/json"},
            method="POST",
        )
        resp = json.loads(urllib.request.urlopen(req, timeout=3).read())
        assert resp["shuttingDown"] is True
        t.join(timeout=3.0)
        assert not t.is_alive()
    finally:
        rt.shutdown()
        server.server_close()

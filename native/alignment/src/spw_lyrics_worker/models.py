"""Local-only model lookup. Kotlin installs and verifies artifacts before launch."""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

import onnxruntime as ort


def get_models_dir() -> Path:
    return Path(os.environ["SPW_LYRICS_MODELS"])


def detect_execution_providers() -> tuple[list[str], str]:
    """Return prioritized ONNX Runtime providers and a short human-readable device label."""
    available = list(ort.get_available_providers())
    prioritized: list[str] = []
    for candidate in ("CUDAExecutionProvider", "DmlExecutionProvider", "CPUExecutionProvider"):
        if candidate in available:
            prioritized.append(candidate)
    if not prioritized:
        prioritized = ["CPUExecutionProvider"]

    if "CUDAExecutionProvider" in prioritized:
        device = "CUDA"
    elif "DmlExecutionProvider" in prioritized:
        device = "DirectML"
    else:
        device = "CPU"
    return prioritized, device


def create_ort_session(
    model_path: Path,
    providers: list[str] | None = None,
    intra_op_threads: int | None = None,
) -> tuple[ort.InferenceSession, str]:
    """Create an InferenceSession, falling back to CPUExecutionProvider if GPU EP init fails."""
    if providers is None:
        providers, _ = detect_execution_providers()

    opts = ort.SessionOptions()
    opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    opts.intra_op_num_threads = intra_op_threads or min(4, os.cpu_count() or 1)
    if "DmlExecutionProvider" in providers:
        opts.enable_mem_pattern = False
        opts.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL

    last_error: Exception | None = None
    attempts: list[list[str]] = [providers]
    if providers != ["CPUExecutionProvider"]:
        attempts.append(["CPUExecutionProvider"])

    for ep_list in attempts:
        try:
            sess = ort.InferenceSession(str(model_path), sess_options=opts, providers=ep_list)
            active = sess.get_providers()
            label = (
                "CUDA"
                if "CUDAExecutionProvider" in active
                else ("DirectML" if "DmlExecutionProvider" in active else "CPU")
            )
            return sess, label
        except Exception as exc:  # pragma: no cover - fallback path
            last_error = exc
    raise RuntimeError(f"Failed to initialize ONNX Runtime session for {model_path.name}: {last_error}")


@dataclass(frozen=True)
class MmsModelFiles:
    model_path: Path
    vocab_path: Path
    variant: str


def ensure_mms_fa_model() -> MmsModelFiles:
    directory = get_models_dir()
    return MmsModelFiles(directory / "model_int8.onnx", directory / "vocab.json", "int8")


def ensure_mdx_vocal_model() -> Path:
    return get_models_dir() / "Kim_Vocal_2.onnx"


def get_hubertfa_dir() -> Path:
    return get_models_dir() / "hubertfa"


def is_hubertfa_cached() -> bool:
    return all((get_hubertfa_dir() / name).is_file() for name in ("model.onnx", "vocab.json", "config.json"))

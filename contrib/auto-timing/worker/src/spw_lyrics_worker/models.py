"""Model discovery, GPU VRAM detection, Hugging Face streaming downloader, and ONNX Runtime setup."""

from __future__ import annotations

import os
import shutil
import socket
import threading
import time
import urllib.error
import urllib.request
import zipfile
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import onnxruntime as ort

MMS_FA_REPO = "onnx-community/mms-300m-1130-forced-aligner-ONNX"
MDX_VOCAL_REPO = "Derur/UVR-models"
MDX_VOCAL_FILE = "Kim_Vocal_2.onnx"
HUBERTFA_ARCHIVE_NAME = "1218_hfa_model_new_dict.zip"
HUBERTFA_RELEASE_URLS: tuple[str, ...] = (
    f"https://github.com/wolfgitpr/HubertFA/releases/download/v0.0.7/{HUBERTFA_ARCHIVE_NAME}",
    f"https://gh-proxy.com/https://github.com/wolfgitpr/HubertFA/releases/download/v0.0.7/{HUBERTFA_ARCHIVE_NAME}",
    f"https://ghfast.top/https://github.com/wolfgitpr/HubertFA/releases/download/v0.0.7/{HUBERTFA_ARCHIVE_NAME}",
)


@dataclass(frozen=True)
class AlignModelSpec:
    id: str
    name: str
    filename: str
    size_mb: int
    vram_hint: str
    description: str


ALIGN_MODEL_SPECS: tuple[AlignModelSpec, ...] = (
    AlignModelSpec(
        id="q4f16",
        name="轻量版 (Q4F16)",
        filename="onnx/model_q4f16.onnx",
        size_mb=188,
        vram_hint="约 0.6 GB 显存 · 适合核显 / CPU / <4GB 显存",
        description="4-bit 量化，体积最小、下载最快",
    ),
    AlignModelSpec(
        id="int8",
        name="均衡版 (INT8)",
        filename="onnx/model_int8.onnx",
        size_mb=303,
        vram_hint="约 1.0 GB 显存 · 适合 4~6 GB 独显",
        description="8-bit 量化，速度与精度均衡",
    ),
    AlignModelSpec(
        id="fp16",
        name="高精度版 (FP16)",
        filename="onnx/model_fp16.onnx",
        size_mb=602,
        vram_hint="约 1.8 GB 显存 · 适合 6~12 GB 独显",
        description="半精度 GPU 加速，主流独显最佳精度",
    ),
    AlignModelSpec(
        id="fp32",
        name="旗舰全精度 (FP32)",
        filename="onnx/model.onnx",
        size_mb=1204,
        vram_hint="约 3.2 GB 显存 · 适合 ≥12 GB 大显存",
        description="原生 FP32 全精度，无量化精度损失",
    ),
)

VOCAL_MODEL_SPEC = AlignModelSpec(
    id="mdx_vocal",
    name="人声分离模型 (MDX)",
    filename=MDX_VOCAL_FILE,
    size_mb=64,
    vram_hint="约 0.5 GB 显存 · 显著提升重伴奏曲目精度",
    description="MDX-Net 轻量化人声提取，强烈推荐开启",
)

HFA_SINGING_SPEC = AlignModelSpec(
    id="hfa_singing",
    name="歌声专用版 (HubertFA 中/日/英)",
    filename="model.onnx",
    size_mb=245,
    vram_hint="约 1.2 GB 显存 · 中/日/英流行歌首选",
    description="专为歌唱人声训练，直接预测音素起止边界，扫光丝滑度与精度最佳",
)

_ALIGN_SPEC_MAP: dict[str, AlignModelSpec] = {s.id: s for s in ALIGN_MODEL_SPECS}

_download_slot_cond = threading.Condition()
_download_slot_busy = False
_global_cancel_event = threading.Event()
_active_resp_lock = threading.Lock()
_active_response: Any = None

_download_lock = threading.Lock()
_download_state: dict[str, Any] = {
    "active": False,
    "modelId": "",
    "label": "",
    "downloadedBytes": 0,
    "totalBytes": 0,
    "percent": 0,
    "speedMbPerSec": 0.0,
    "error": None,
}


def _set_download_state(
    active: bool,
    model_id: str | None = None,
    label: str | None = None,
    downloaded: int = 0,
    total: int = 0,
    speed_mb_s: float = 0.0,
    error: str | None = None,
) -> None:
    with _download_lock:
        if model_id is not None:
            _download_state["modelId"] = model_id
        if label is not None:
            _download_state["label"] = label
        _download_state["active"] = active
        _download_state["downloadedBytes"] = max(0, int(downloaded))
        _download_state["totalBytes"] = max(0, int(total))
        _download_state["speedMbPerSec"] = round(max(0.0, float(speed_mb_s)), 2)
        _download_state["error"] = error
        if total > 0:
            _download_state["percent"] = max(0, min(100, int(round((downloaded * 100.0) / total))))
        else:
            _download_state["percent"] = 0


def get_model_download_snapshot() -> dict[str, Any]:
    with _download_lock:
        dl = int(_download_state["downloadedBytes"])
        tot = int(_download_state["totalBytes"])
        return {
            "active": bool(_download_state["active"]),
            "modelId": str(_download_state["modelId"]),
            "label": str(_download_state["label"]),
            "downloadedBytes": dl,
            "totalBytes": tot,
            "percent": int(_download_state["percent"]),
            "downloadedMb": round(dl / (1024.0 * 1024.0), 1),
            "totalMb": round(tot / (1024.0 * 1024.0), 1),
            "speedMbPerSec": float(_download_state["speedMbPerSec"]),
            "error": _download_state["error"],
        }


def _is_cancelled(cancel_event: threading.Event | None) -> bool:
    return (cancel_event is not None and cancel_event.is_set()) or _global_cancel_event.is_set()


def request_cancel_active_download() -> bool:
    """Signal global download cancellation and forcibly close active HTTP socket so blocked reads unblock at once."""
    _global_cancel_event.set()
    with _active_resp_lock:
        resp = _active_response
    if resp is not None:
        raw = getattr(getattr(resp, "fp", None), "raw", None)
        sock = getattr(raw, "_sock", None) or getattr(resp, "_sock", None)
        if sock is not None:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except Exception:
                pass
            try:
                real_close = getattr(sock, "_real_close", None)
                if callable(real_close):
                    real_close()
                else:
                    sock.close()
            except Exception:
                pass

    with _download_lock:
        was_active = bool(_download_state["active"])
        if was_active:
            _download_state["active"] = False
            _download_state["speedMbPerSec"] = 0.0
            _download_state["error"] = "已取消下载"
    with _download_slot_cond:
        slot_busy = _download_slot_busy
        _download_slot_cond.notify_all()
    return was_active or slot_busy or (resp is not None)


@contextmanager
def _download_slot(cancel_event: threading.Event | None = None):
    """Serialize all active model downloads so concurrent callers never race on .part files or progress."""
    global _download_slot_busy
    with _download_slot_cond:
        while _download_slot_busy:
            if _is_cancelled(cancel_event):
                raise InterruptedError("下载已取消")
            _download_slot_cond.wait(timeout=0.2)
        _global_cancel_event.clear()
        _download_slot_busy = True
    try:
        yield
    finally:
        with _download_slot_cond:
            _download_slot_busy = False
            _global_cancel_event.clear()
            _download_slot_cond.notify_all()


def get_data_dir() -> Path:
    override = os.environ.get("SPW_LT_DATA_DIR")
    if override:
        return Path(override)
    return Path.home() / ".spw-lyrics-timing"


def get_models_dir() -> Path:
    override = os.environ.get("SPW_LT_MODELS_DIR")
    if override:
        return Path(override)
    return get_data_dir() / "models"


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


def _detect_windows_gpu_vram() -> tuple[str, int]:
    if os.name != "nt":
        return "", 0
    try:
        import winreg

        best_name = ""
        best_mb = 0
        root = winreg.OpenKey(
            winreg.HKEY_LOCAL_MACHINE,
            r"SYSTEM\CurrentControlSet\Control\Class\{4d36e968-e325-11ce-bfc1-08002be10318}",
        )
        with root:
            for idx in range(32):
                try:
                    sub = winreg.OpenKey(root, f"{idx:04d}")
                except OSError:
                    continue
                with sub:
                    try:
                        desc, _ = winreg.QueryValueEx(sub, "DriverDesc")
                    except OSError:
                        continue
                    mem_bytes = 0
                    for val_name in ("HardwareInformation.qwMemorySize", "HardwareInformation.MemorySize"):
                        try:
                            raw_val, _ = winreg.QueryValueEx(sub, val_name)
                            if isinstance(raw_val, bytes):
                                raw_val = int.from_bytes(raw_val, "little")
                            mem_bytes = max(mem_bytes, int(raw_val))
                        except OSError:
                            continue
                    mb = mem_bytes // (1024 * 1024)
                    if mb > best_mb:
                        best_mb = mb
                        best_name = str(desc)
        return best_name, best_mb
    except Exception:
        return "", 0


def detect_gpu_hardware() -> dict[str, Any]:
    _, device = detect_execution_providers()
    gpu_name, vram_mb = _detect_windows_gpu_vram()
    return {
        "gpuName": gpu_name,
        "vramMb": vram_mb,
        "device": device,
    }


def recommend_align_variant(device: str, vram_mb: int) -> str:
    if device == "CPU" or vram_mb < 4096:
        return "q4f16"
    if vram_mb < 6144:
        return "int8"
    if vram_mb < 12288:
        return "fp16"
    return "fp32"


def resolve_align_variant(variant: str = "auto") -> str:
    clean = (variant or "auto").strip().lower()
    if clean in _ALIGN_SPEC_MAP:
        return clean
    hw = detect_gpu_hardware()
    return recommend_align_variant(str(hw["device"]), int(hw["vramMb"]))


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
    if intra_op_threads and intra_op_threads > 0:
        opts.intra_op_num_threads = intra_op_threads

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


def resolve_hf_endpoint() -> str:
    """Resolve reachable Hugging Face endpoint, supporting HF_ENDPOINT and China mirror fallback."""
    explicit = os.environ.get("HF_ENDPOINT", "").strip()
    if explicit:
        return explicit.rstrip("/")

    for endpoint in ("https://hf-mirror.com", "https://huggingface.co"):
        try:
            req = urllib.request.Request(
                f"{endpoint}/api/models/{MMS_FA_REPO}",
                method="GET",
                headers={"User-Agent": "SPW-Lyrics-Timing-Worker/0.2"},
            )
            with urllib.request.urlopen(req, timeout=4.0) as resp:
                if 200 <= getattr(resp, "status", 200) < 400:
                    return endpoint
        except urllib.error.HTTPError as exc:
            if 200 <= exc.code < 400:
                return endpoint
        except Exception:
            continue
    return "https://huggingface.co"


def _candidate_endpoints(primary: str | None = None) -> list[str]:
    explicit = os.environ.get("HF_ENDPOINT", "").strip()
    if explicit:
        return [explicit.rstrip("/")]
    first = primary.rstrip("/") if primary else resolve_hf_endpoint()
    ordered = [first]
    for fallback in ("https://hf-mirror.com", "https://huggingface.co"):
        if fallback not in ordered:
            ordered.append(fallback)
    return ordered


def _parse_total_bytes(headers: Any, status: int, resume_offset: int) -> int:
    content_range = headers.get("Content-Range") if headers is not None else None
    if content_range and "/" in content_range:
        tail = content_range.rsplit("/", 1)[-1].strip()
        if tail.isdigit():
            return int(tail)
    content_len = headers.get("Content-Length") if headers is not None else None
    if content_len and str(content_len).isdigit():
        length = int(content_len)
        return (resume_offset + length) if status == 206 else length
    return 0


def _stream_download_file(
    url: str,
    dest_path: Path,
    model_id: str = "",
    progress_label: str = "",
    cancel_event: threading.Event | None = None,
    timeout_sec: float = 30.0,
) -> Path:
    dest_path.parent.mkdir(parents=True, exist_ok=True)
    part_path = dest_path.with_name(dest_path.name + ".part")
    resume_offset = part_path.stat().st_size if part_path.is_file() else 0

    for attempt in range(2):
        headers = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) SPW-Lyrics-Timing/0.2"}
        if resume_offset > 0:
            headers["Range"] = f"bytes={resume_offset}-"

        if _is_cancelled(cancel_event):
            raise InterruptedError("下载已取消")

        req = urllib.request.Request(url, headers=headers, method="GET")
        try:
            resp_ctx = urllib.request.urlopen(req, timeout=timeout_sec)
        except urllib.error.HTTPError as exc:
            if exc.code == 416 and resume_offset > 0:
                part_path.unlink(missing_ok=True)
                resume_offset = 0
                continue
            raise

        restart_clean = False
        with resp_ctx as resp:
            status = int(getattr(resp, "status", 200))
            effective_offset = resume_offset if status == 206 else 0
            total_bytes = _parse_total_bytes(resp.headers, status, effective_offset)

            if status == 206 and total_bytes > 0 and effective_offset >= total_bytes:
                if attempt == 0:
                    part_path.unlink(missing_ok=True)
                    resume_offset = 0
                    restart_clean = True
                else:
                    raise RuntimeError(f"局部缓存大小异常（{effective_offset} >= {total_bytes}），请重试下载")

            if not restart_clean:
                with _active_resp_lock:
                    global _active_response
                    _active_response = resp
                try:
                    mode = "ab" if status == 206 else "wb"
                    downloaded = effective_offset

                    if progress_label:
                        if _is_cancelled(cancel_event):
                            raise InterruptedError("下载已取消")
                        _set_download_state(
                            True,
                            model_id=model_id,
                            label=progress_label,
                            downloaded=downloaded,
                            total=total_bytes,
                            speed_mb_s=0.0,
                            error=None,
                        )

                    started_t = time.monotonic()
                    session_bytes = 0
                    last_report_t = started_t
                    chunk_size = 64 * 1024

                    with open(part_path, mode) as out_f:
                        while True:
                            if _is_cancelled(cancel_event):
                                raise InterruptedError("下载已取消")
                            try:
                                chunk = resp.read(chunk_size)
                            except Exception:
                                if _is_cancelled(cancel_event):
                                    raise InterruptedError("下载已取消")
                                raise
                            if _is_cancelled(cancel_event):
                                raise InterruptedError("下载已取消")
                            if not chunk:
                                break
                            out_f.write(chunk)
                            downloaded += len(chunk)
                            session_bytes += len(chunk)
                            now = time.monotonic()
                            if progress_label and (now - last_report_t >= 0.2 or (total_bytes > 0 and downloaded >= total_bytes)):
                                if _is_cancelled(cancel_event):
                                    raise InterruptedError("下载已取消")
                                elapsed = max(0.05, now - started_t)
                                speed_mb_s = (session_bytes / (1024.0 * 1024.0)) / elapsed
                                _set_download_state(
                                    True,
                                    model_id=model_id,
                                    label=progress_label,
                                    downloaded=downloaded,
                                    total=total_bytes,
                                    speed_mb_s=speed_mb_s,
                                    error=None,
                                )
                                last_report_t = now
                finally:
                    with _active_resp_lock:
                        if _active_response is resp:
                            _active_response = None

        if not restart_clean:
            break

    if total_bytes > 0 and downloaded < total_bytes:
        raise RuntimeError(f"下载未完成（已接收 {downloaded} / {total_bytes} 字节）")

    part_path.replace(dest_path)
    return dest_path


def _download_hf_file(
    repo_id: str,
    filename: str,
    local_dir: Path,
    endpoint: str | None = None,
    progress_label: str = "",
    model_id: str = "",
    cancel_event: threading.Event | None = None,
    clear_on_finish: bool = True,
) -> Path:
    dest_path = local_dir / filename
    if dest_path.is_file() and dest_path.stat().st_size > 0:
        return dest_path

    local_dir.mkdir(parents=True, exist_ok=True)
    if progress_label:
        _set_download_state(
            True,
            model_id=model_id,
            label=progress_label,
            downloaded=0,
            total=0,
            speed_mb_s=0.0,
            error=None,
        )

    last_err: Exception | None = None
    try:
        for ep in _candidate_endpoints(endpoint):
            if _is_cancelled(cancel_event):
                raise InterruptedError("下载已取消")
            url = f"{ep}/{repo_id}/resolve/main/{filename.lstrip('/')}"
            try:
                return _stream_download_file(
                    url=url,
                    dest_path=dest_path,
                    model_id=model_id,
                    progress_label=progress_label,
                    cancel_event=cancel_event,
                )
            except InterruptedError:
                raise
            except Exception as exc:
                last_err = exc
        raise RuntimeError(f"Failed to download {repo_id}/{filename}: {last_err}") from last_err
    finally:
        if progress_label and clear_on_finish:
            _set_download_state(
                False,
                model_id="",
                label="",
                downloaded=0,
                total=0,
                speed_mb_s=0.0,
                error="已取消下载" if _is_cancelled(cancel_event) else None,
            )


def _align_model_path(spec: AlignModelSpec) -> Path:
    return get_models_dir() / "mms-fa" / spec.filename


def is_mdx_vocal_cached() -> bool:
    p = get_models_dir() / "mdx" / MDX_VOCAL_FILE
    return p.is_file() and p.stat().st_size > 0


def is_mms_fa_cached(variant: str = "auto") -> bool:
    base_dir = get_models_dir() / "mms-fa"
    vocab_path = base_dir / "vocab.json"
    if not (vocab_path.is_file() and vocab_path.stat().st_size > 0):
        return False
    clean = (variant or "auto").strip().lower()
    if clean in _ALIGN_SPEC_MAP:
        p = _align_model_path(_ALIGN_SPEC_MAP[clean])
        return p.is_file() and p.stat().st_size > 0
    resolved = resolve_align_variant(clean)
    p = _align_model_path(_ALIGN_SPEC_MAP[resolved])
    if p.is_file() and p.stat().st_size > 0:
        return True
    return any(_align_model_path(s).is_file() and _align_model_path(s).stat().st_size > 0 for s in ALIGN_MODEL_SPECS)


def get_hubertfa_dir() -> Path:
    return get_models_dir() / "hubertfa"


def is_hubertfa_cached() -> bool:
    base_dir = get_hubertfa_dir()
    return all(
        (base_dir / name).is_file() and (base_dir / name).stat().st_size > 0
        for name in ("model.onnx", "config.json", "vocab.json")
    )


def is_aligner_model_cached(variant: str = "auto") -> bool:
    clean = (variant or "auto").strip().lower()
    if clean == HFA_SINGING_SPEC.id:
        return is_hubertfa_cached()
    if clean == "auto" and is_hubertfa_cached():
        return True
    return (find_local_sofa_model() is not None) or is_mms_fa_cached(variant=variant)


@dataclass(frozen=True)
class MmsModelFiles:
    model_path: Path
    vocab_path: Path
    variant: str


def _check_mms_fa_cached_unlocked(variant: str) -> MmsModelFiles | None:
    base_dir = get_models_dir() / "mms-fa"
    vocab_path = base_dir / "vocab.json"
    resolved_id = resolve_align_variant(variant)
    spec = _ALIGN_SPEC_MAP[resolved_id]
    model_path = _align_model_path(spec)

    if model_path.is_file() and model_path.stat().st_size > 0 and vocab_path.is_file() and vocab_path.stat().st_size > 0:
        return MmsModelFiles(model_path=model_path, vocab_path=vocab_path, variant=resolved_id)

    if (variant or "auto").strip().lower() == "auto" and vocab_path.is_file() and vocab_path.stat().st_size > 0:
        for alt in ALIGN_MODEL_SPECS:
            alt_path = _align_model_path(alt)
            if alt_path.is_file() and alt_path.stat().st_size > 0:
                return MmsModelFiles(model_path=alt_path, vocab_path=vocab_path, variant=alt.id)
    return None


def ensure_mms_fa_model(
    variant: str = "auto",
    cancel_event: threading.Event | None = None,
) -> MmsModelFiles:
    """Ensure selected MMS-FA ONNX model tier and vocab.json exist locally, downloading via HTTP stream if absent."""
    cached = _check_mms_fa_cached_unlocked(variant)
    if cached is not None:
        return cached

    with _download_slot(cancel_event):
        cached = _check_mms_fa_cached_unlocked(variant)
        if cached is not None:
            return cached

        base_dir = get_models_dir() / "mms-fa"
        vocab_path = base_dir / "vocab.json"
        resolved_id = resolve_align_variant(variant)
        spec = _ALIGN_SPEC_MAP[resolved_id]

        try:
            _set_download_state(
                True,
                model_id=resolved_id,
                label=spec.name,
                downloaded=0,
                total=0,
                speed_mb_s=0.0,
                error=None,
            )
            endpoint = resolve_hf_endpoint()
            if not (vocab_path.is_file() and vocab_path.stat().st_size > 0):
                vocab_path = _download_hf_file(
                    MMS_FA_REPO,
                    "vocab.json",
                    base_dir,
                    endpoint=endpoint,
                    progress_label="逐字对齐词表 (vocab.json)",
                    model_id=resolved_id,
                    cancel_event=cancel_event,
                    clear_on_finish=False,
                )

            downloaded_model = _download_hf_file(
                MMS_FA_REPO,
                spec.filename,
                base_dir,
                endpoint=endpoint,
                progress_label=spec.name,
                model_id=resolved_id,
                cancel_event=cancel_event,
                clear_on_finish=False,
            )
            return MmsModelFiles(model_path=downloaded_model, vocab_path=vocab_path, variant=resolved_id)
        finally:
            _set_download_state(
                False,
                model_id="",
                label="",
                downloaded=0,
                total=0,
                speed_mb_s=0.0,
                error="已取消下载" if _is_cancelled(cancel_event) else None,
            )


def ensure_mdx_vocal_model(cancel_event: threading.Event | None = None) -> Path:
    """Ensure MDX-Net Kim_Vocal_2.onnx exists locally, downloading if absent."""
    base_dir = get_models_dir() / "mdx"
    local_path = base_dir / MDX_VOCAL_FILE
    if local_path.is_file() and local_path.stat().st_size > 0:
        return local_path

    with _download_slot(cancel_event):
        if local_path.is_file() and local_path.stat().st_size > 0:
            return local_path
        endpoint = resolve_hf_endpoint()
        return _download_hf_file(
            MDX_VOCAL_REPO,
            MDX_VOCAL_FILE,
            base_dir,
            endpoint=endpoint,
            progress_label=VOCAL_MODEL_SPEC.name,
            model_id=VOCAL_MODEL_SPEC.id,
            cancel_event=cancel_event,
        )


def _safe_extract_hubertfa_zip(zip_path: Path, dest_dir: Path) -> None:
    tmp_dir = dest_dir / ".extract_tmp"
    if tmp_dir.exists():
        shutil.rmtree(tmp_dir, ignore_errors=True)
    tmp_dir.mkdir(parents=True, exist_ok=True)
    try:
        with zipfile.ZipFile(zip_path, "r") as zf:
            members = [
                m for m in zf.infolist()
                if not m.is_dir() and not m.filename.startswith("__MACOSX/") and "/__MACOSX/" not in m.filename
            ]
            if not members:
                raise RuntimeError("HubertFA 压缩包为空")

            # Locate prefix directory containing model.onnx
            prefix = ""
            for m in members:
                norm_name = m.filename.replace("\\", "/").lstrip("/")
                if norm_name.endswith("/model.onnx") or norm_name == "model.onnx":
                    prefix = norm_name[:-len("model.onnx")]
                    break

            dest_root = dest_dir.resolve()
            for m in members:
                norm_name = m.filename.replace("\\", "/").lstrip("/")
                if prefix and norm_name.startswith(prefix):
                    rel = norm_name[len(prefix):]
                else:
                    rel = norm_name
                rel = rel.lstrip("/")
                if not rel or ".." in Path(rel).parts:
                    continue
                target_tmp = (tmp_dir / rel).resolve()
                if not str(target_tmp).startswith(str(tmp_dir.resolve())):
                    raise RuntimeError(f"非法压缩包路径：{m.filename}")
                target_tmp.parent.mkdir(parents=True, exist_ok=True)
                with zf.open(m, "r") as src, open(target_tmp, "wb") as dst:
                    shutil.copyfileobj(src, dst)

        for extracted in tmp_dir.rglob("*"):
            if extracted.is_dir():
                continue
            rel = extracted.relative_to(tmp_dir)
            final_dest = (dest_dir / rel).resolve()
            if not str(final_dest).startswith(str(dest_root)):
                raise RuntimeError(f"非法目标路径：{rel}")
            final_dest.parent.mkdir(parents=True, exist_ok=True)
            extracted.replace(final_dest)
    finally:
        if tmp_dir.exists():
            shutil.rmtree(tmp_dir, ignore_errors=True)


def ensure_hubertfa_model(cancel_event: threading.Event | None = None) -> Path:
    """Ensure HubertFA singing ONNX bundle (model.onnx + config.json + vocab.json + dictionaries) exists locally."""
    base_dir = get_hubertfa_dir()
    if is_hubertfa_cached():
        return base_dir

    with _download_slot(cancel_event):
        if is_hubertfa_cached():
            return base_dir

        base_dir.mkdir(parents=True, exist_ok=True)
        zip_path = base_dir / HUBERTFA_ARCHIVE_NAME
        _set_download_state(
            True,
            model_id=HFA_SINGING_SPEC.id,
            label=HFA_SINGING_SPEC.name,
            downloaded=0,
            total=0,
            speed_mb_s=0.0,
            error=None,
        )

        last_err: Exception | None = None
        try:
            downloaded_zip: Path | None = None
            for url in HUBERTFA_RELEASE_URLS:
                if cancel_event is not None and cancel_event.is_set():
                    raise InterruptedError("下载已取消")
                try:
                    downloaded_zip = _stream_download_file(
                        url=url,
                        dest_path=zip_path,
                        model_id=HFA_SINGING_SPEC.id,
                        progress_label=HFA_SINGING_SPEC.name,
                        cancel_event=cancel_event,
                        timeout_sec=30.0,
                    )
                    break
                except InterruptedError:
                    raise
                except Exception as exc:
                    last_err = exc

            if downloaded_zip is None:
                raise RuntimeError(f"Failed to download HubertFA model: {last_err}") from last_err

            try:
                _safe_extract_hubertfa_zip(downloaded_zip, base_dir)
            except zipfile.BadZipFile as exc:
                zip_path.unlink(missing_ok=True)
                zip_path.with_name(zip_path.name + ".part").unlink(missing_ok=True)
                raise RuntimeError("模型压缩包损坏，已清理损坏缓存，请重试下载") from exc

            if not is_hubertfa_cached():
                raise RuntimeError("HubertFA 压缩包缺少 model.onnx / config.json / vocab.json")
            zip_path.unlink(missing_ok=True)
            return base_dir
        finally:
            _set_download_state(
                False,
                model_id="",
                label="",
                downloaded=0,
                total=0,
                speed_mb_s=0.0,
                error="已取消下载" if _is_cancelled(cancel_event) else None,
            )


def get_model_display_label(model_id: str) -> str:
    clean = (model_id or "").strip().lower()
    if clean == HFA_SINGING_SPEC.id:
        return HFA_SINGING_SPEC.name
    if clean == VOCAL_MODEL_SPEC.id:
        return VOCAL_MODEL_SPEC.name
    if clean in _ALIGN_SPEC_MAP:
        return _ALIGN_SPEC_MAP[clean].name
    raise ValueError(f"Unknown modelId: {model_id}")


def download_model_by_id(model_id: str, cancel_event: threading.Event | None = None) -> Path:
    clean = (model_id or "").strip().lower()
    if clean == HFA_SINGING_SPEC.id:
        return ensure_hubertfa_model(cancel_event=cancel_event)
    if clean == VOCAL_MODEL_SPEC.id:
        return ensure_mdx_vocal_model(cancel_event=cancel_event)
    if clean in _ALIGN_SPEC_MAP:
        return ensure_mms_fa_model(variant=clean, cancel_event=cancel_event).model_path
    raise ValueError(f"Unknown modelId: {model_id}")


def get_model_catalog(selected_align_id: str = "auto") -> dict[str, Any]:
    hw = detect_gpu_hardware()
    rec_id = recommend_align_variant(str(hw["device"]), int(hw["vramMb"]))
    clean_sel = (selected_align_id or "auto").strip().lower()
    hfa_cached = is_hubertfa_cached()
    if clean_sel == HFA_SINGING_SPEC.id:
        resolved_selected = HFA_SINGING_SPEC.id
    elif clean_sel == "auto" and hfa_cached:
        resolved_selected = HFA_SINGING_SPEC.id
    else:
        resolved_selected = resolve_align_variant(clean_sel)
    vocab_ok = (get_models_dir() / "mms-fa" / "vocab.json").is_file()

    items: list[dict[str, Any]] = [
        {
            "id": HFA_SINGING_SPEC.id,
            "kind": "singing",
            "name": HFA_SINGING_SPEC.name,
            "description": HFA_SINGING_SPEC.description,
            "sizeMb": HFA_SINGING_SPEC.size_mb,
            "vramHint": HFA_SINGING_SPEC.vram_hint,
            "recommended": True,
            "downloaded": hfa_cached,
        }
    ]
    for spec in ALIGN_MODEL_SPECS:
        p = _align_model_path(spec)
        items.append(
            {
                "id": spec.id,
                "kind": "align",
                "name": spec.name,
                "description": spec.description,
                "sizeMb": spec.size_mb,
                "vramHint": spec.vram_hint,
                "recommended": spec.id == rec_id,
                "downloaded": vocab_ok and p.is_file() and p.stat().st_size > 0,
            }
        )
    items.append(
        {
            "id": VOCAL_MODEL_SPEC.id,
            "kind": "vocal",
            "name": VOCAL_MODEL_SPEC.name,
            "description": VOCAL_MODEL_SPEC.description,
            "sizeMb": VOCAL_MODEL_SPEC.size_mb,
            "vramHint": VOCAL_MODEL_SPEC.vram_hint,
            "recommended": True,
            "downloaded": is_mdx_vocal_cached(),
        }
    )

    return {
        "gpuName": hw["gpuName"],
        "vramMb": hw["vramMb"],
        "device": hw["device"],
        "recommendedAlignId": HFA_SINGING_SPEC.id if hfa_cached else rec_id,
        "selectedAlignId": resolved_selected,
        "items": items,
        "modelDownload": get_model_download_snapshot(),
    }


def find_local_sofa_model() -> tuple[Path, Path] | None:
    """Check if user placed an optional local SOFA/HubertFA ONNX model under models/sofa/."""
    sofa_dir = get_models_dir() / "sofa"
    model = sofa_dir / "model.onnx"
    vocab = sofa_dir / "vocab.json"
    if model.is_file() and vocab.is_file():
        return model, vocab
    return None

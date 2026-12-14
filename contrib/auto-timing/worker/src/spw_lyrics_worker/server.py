"""Local loopback HTTP JSON sidecar server for SPW Lyrics Timing."""

from __future__ import annotations

import argparse
import json
import os
import secrets
import signal
import sys
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

from . import __version__
from .models import (
    _set_download_state,
    detect_execution_providers,
    detect_gpu_hardware,
    download_model_by_id,
    get_data_dir,
    get_model_catalog,
    get_model_display_label,
    get_model_download_snapshot,
    request_cancel_active_download,
)
from .pipeline import AlignmentPipeline


@dataclass
class TaskRecord:
    task_id: str
    status: str = "queued"  # queued | running | done | failed | cancelled
    stage: str = "queued"
    progress: int = 0
    document: dict[str, Any] | None = None
    error: str | None = None
    cancel_event: threading.Event = field(default_factory=threading.Event)
    created_at: float = field(default_factory=time.time)


class WorkerRuntime:
    def __init__(
        self,
        token: str,
        pipeline: AlignmentPipeline | None = None,
    ) -> None:
        self.token = token
        self.pipeline = pipeline or AlignmentPipeline()
        self.executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="spw-lt-align")
        self.download_executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="spw-lt-dl")
        self.lock = threading.Lock()
        self.tasks: dict[str, TaskRecord] = {}
        self.download_cancel: threading.Event | None = None
        self.selected_variant: str = "auto"
        self.providers, self.device_label = detect_execution_providers()
        self.gpu_info = detect_gpu_hardware()

    def start_model_download(self, model_id: str) -> dict[str, Any]:
        clean_id = (model_id or "").strip().lower()
        label = get_model_display_label(clean_id)
        cancel_ev = threading.Event()
        with self.lock:
            snap = get_model_download_snapshot()
            if snap["active"]:
                raise ValueError("已有模型正在下载，请稍候或先取消当前下载")
            self.download_cancel = cancel_ev
            _set_download_state(
                True,
                model_id=clean_id,
                label=label,
                downloaded=0,
                total=0,
                speed_mb_s=0.0,
                error=None,
            )
        self.download_executor.submit(self._run_model_download, clean_id, cancel_ev)
        return {"started": True, "modelId": clean_id, "modelDownload": get_model_download_snapshot()}

    def _run_model_download(self, model_id: str, cancel_ev: threading.Event) -> None:
        try:
            download_model_by_id(model_id, cancel_event=cancel_ev)
        except InterruptedError:
            _set_download_state(False, model_id=model_id, label="", downloaded=0, total=0, speed_mb_s=0.0, error="已取消下载")
        except Exception as exc:
            _set_download_state(False, model_id=model_id, label="", downloaded=0, total=0, speed_mb_s=0.0, error=f"{exc}")
        finally:
            with self.lock:
                if self.download_cancel is cancel_ev:
                    self.download_cancel = None

    def cancel_model_download(self) -> bool:
        triggered = False
        with self.lock:
            ev = self.download_cancel
            if ev is not None:
                ev.set()
                triggered = True
            for rec in self.tasks.values():
                if rec.status in ("queued", "running") and rec.stage == "waiting_model":
                    rec.cancel_event.set()
                    if rec.status == "queued":
                        rec.status = "cancelled"
                        rec.stage = "cancelled"
                    triggered = True
        if request_cancel_active_download():
            triggered = True
        return triggered

    def is_busy(self) -> bool:
        with self.lock:
            return any(t.status in ("queued", "running") for t in self.tasks.values())

    def submit(self, payload: dict[str, Any]) -> TaskRecord:
        audio_path = str(payload.get("audioPath", "")).strip()
        document = payload.get("document")
        if not audio_path or not isinstance(document, dict):
            raise ValueError("audioPath and document are required")

        vocal_separation = bool(payload.get("vocalSeparation", True))
        global_offset = bool(payload.get("globalOffset", True))
        language_hint = payload.get("languageHint")
        model_variant = str(payload.get("modelVariant", "auto") or "auto")
        if model_variant:
            self.selected_variant = model_variant

        task_id = uuid.uuid4().hex[:12]
        rec = TaskRecord(task_id=task_id)
        with self.lock:
            # Prune old completed records to bound memory
            if len(self.tasks) > 64:
                done_keys = [
                    k for k, v in self.tasks.items() if v.status in ("done", "failed", "cancelled")
                ]
                for k in done_keys[:32]:
                    self.tasks.pop(k, None)
            self.tasks[task_id] = rec

        self.executor.submit(
            self._run_task,
            rec,
            audio_path,
            document,
            vocal_separation,
            global_offset,
            language_hint,
            model_variant,
        )
        return rec

    def _run_task(
        self,
        rec: TaskRecord,
        audio_path: str,
        document: dict[str, Any],
        vocal_separation: bool,
        global_offset: bool,
        language_hint: str | None,
        model_variant: str = "auto",
    ) -> None:
        if rec.cancel_event.is_set():
            with self.lock:
                rec.status = "cancelled"
                rec.stage = "cancelled"
            return

        with self.lock:
            rec.status = "running"
            rec.stage = "decoding"

        def on_progress(stage: str, pct: int) -> None:
            with self.lock:
                if rec.status == "running":
                    rec.stage = stage
                    rec.progress = pct

        try:
            result = self.pipeline.run(
                audio_path=audio_path,
                document=document,
                vocal_separation=vocal_separation,
                global_offset=global_offset,
                language_hint=language_hint,
                model_variant=model_variant,
                cancel_event=rec.cancel_event,
                on_progress=on_progress,
            )
            with self.lock:
                if rec.cancel_event.is_set():
                    rec.status = "cancelled"
                    rec.stage = "cancelled"
                else:
                    rec.status = "done"
                    rec.stage = "done"
                    rec.progress = 100
                    rec.document = result
        except InterruptedError:
            with self.lock:
                rec.status = "cancelled"
                rec.stage = "cancelled"
        except Exception as exc:
            with self.lock:
                rec.status = "failed"
                rec.stage = "failed"
                rec.error = f"{type(exc).__name__}: {exc}"

    def get_task(self, task_id: str) -> dict[str, Any] | None:
        with self.lock:
            rec = self.tasks.get(task_id)
            if rec is None:
                return None
            out: dict[str, Any] = {
                "taskId": rec.task_id,
                "status": rec.status,
                "stage": rec.stage,
                "progress": rec.progress,
                "modelDownload": get_model_download_snapshot(),
            }
            if rec.document is not None:
                out["document"] = rec.document
                out["overallConfidence"] = rec.document.get("overallConfidence", 0.0)
                out["engineInfo"] = rec.document.get("engineInfo", "")
            if rec.error is not None:
                out["error"] = rec.error
            return out

    def cancel_task(self, task_id: str) -> bool:
        with self.lock:
            rec = self.tasks.get(task_id)
            if rec is None:
                return False
            rec.cancel_event.set()
            if rec.status == "queued":
                rec.status = "cancelled"
                rec.stage = "cancelled"
            return True

    def shutdown(self) -> None:
        with self.lock:
            if self.download_cancel is not None:
                self.download_cancel.set()
            for rec in self.tasks.values():
                rec.cancel_event.set()
        self.download_executor.shutdown(wait=False, cancel_futures=True)
        self.executor.shutdown(wait=False, cancel_futures=True)


def make_handler(runtime: WorkerRuntime) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, format: str, *args: Any) -> None:
            return

        def _send_json(self, code: int, body: dict[str, Any]) -> None:
            raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(raw)

        def _check_auth(self) -> bool:
            auth = self.headers.get("Authorization", "")
            if auth == f"Bearer {runtime.token}":
                return True
            self._send_json(401, {"error": "Unauthorized"})
            return False

        def do_GET(self) -> None:
            if not self._check_auth():
                return
            path = urlparse(self.path).path
            if path == "/health":
                self._send_json(
                    200,
                    {
                        "status": "ok",
                        "version": __version__,
                        "device": runtime.device_label,
                        "gpuName": runtime.gpu_info.get("gpuName", ""),
                        "vramMb": runtime.gpu_info.get("vramMb", 0),
                        "providers": runtime.providers,
                        "busy": runtime.is_busy(),
                        "modelDownload": get_model_download_snapshot(),
                    },
                )
                return

            if path == "/models":
                self._send_json(200, get_model_catalog(runtime.selected_variant))
                return

            if path.startswith("/tasks/"):
                task_id = path[len("/tasks/") :].strip("/")
                info = runtime.get_task(task_id)
                if info is None:
                    self._send_json(404, {"error": "Task not found"})
                else:
                    self._send_json(200, info)
                return

            self._send_json(404, {"error": "Not found"})

        def do_POST(self) -> None:
            if not self._check_auth():
                return
            path = urlparse(self.path).path
            if path == "/models/download":
                try:
                    length = int(self.headers.get("Content-Length", "0"))
                except ValueError:
                    self._send_json(400, {"error": "Invalid Content-Length"})
                    return
                if length <= 0 or length > 64 * 1024:
                    self._send_json(400, {"error": "Body size out of range"})
                    return
                try:
                    payload = json.loads(self.rfile.read(length).decode("utf-8"))
                    model_id = str(payload.get("modelId", "")).strip()
                    if not model_id:
                        raise ValueError("modelId is required")
                    res = runtime.start_model_download(model_id)
                    self._send_json(202, res)
                except ValueError as exc:
                    self._send_json(400, {"error": str(exc)})
                except Exception as exc:
                    self._send_json(500, {"error": f"{type(exc).__name__}: {exc}"})
                return

            if path == "/shutdown":
                try:
                    length = int(self.headers.get("Content-Length", "0"))
                    if 0 < length <= 64 * 1024:
                        self.rfile.read(length)
                except Exception:
                    pass
                self._send_json(200, {"shuttingDown": True})

                def _delayed_stop() -> None:
                    time.sleep(0.05)
                    try:
                        runtime.shutdown()
                    finally:
                        try:
                            self.server.shutdown()
                        except Exception:
                            pass

                threading.Thread(target=_delayed_stop, daemon=True, name="spw-lt-shutdown").start()
                return

            if path == "/models/download/cancel":
                try:
                    length = int(self.headers.get("Content-Length", "0"))
                    if 0 < length <= 64 * 1024:
                        self.rfile.read(length)
                except Exception:
                    pass
                self._send_json(200, {"cancelled": runtime.cancel_model_download()})
                return

            if path == "/align":
                try:
                    length = int(self.headers.get("Content-Length", "0"))
                except ValueError:
                    self._send_json(400, {"error": "Invalid Content-Length"})
                    return
                if length <= 0 or length > 8 * 1024 * 1024:
                    self._send_json(400, {"error": "Body size out of range"})
                    return
                try:
                    payload = json.loads(self.rfile.read(length).decode("utf-8"))
                    rec = runtime.submit(payload)
                    self._send_json(
                        202,
                        {
                            "taskId": rec.task_id,
                            "status": rec.status,
                            "stage": rec.stage,
                            "progress": rec.progress,
                        },
                    )
                except ValueError as exc:
                    self._send_json(400, {"error": str(exc)})
                except Exception as exc:
                    self._send_json(500, {"error": f"{type(exc).__name__}: {exc}"})
                return

            if path.startswith("/tasks/") and path.endswith("/cancel"):
                task_id = path[len("/tasks/") : -len("/cancel")].strip("/")
                if runtime.cancel_task(task_id):
                    self._send_json(200, {"taskId": task_id, "cancelled": True})
                else:
                    self._send_json(404, {"error": "Task not found"})
                return

            self._send_json(404, {"error": "Not found"})

    return Handler


def write_discovery_file(discovery_path: Path, port: int, token: str, device: str) -> None:
    discovery_path.parent.mkdir(parents=True, exist_ok=True)
    tmp = discovery_path.with_suffix(".tmp")
    payload = {
        "running": True,
        "host": "127.0.0.1",
        "port": port,
        "token": token,
        "pid": os.getpid(),
        "version": __version__,
        "device": device,
    }
    tmp.write_text(json.dumps(payload, indent=2), encoding="utf-8")
    tmp.replace(discovery_path)


def clear_discovery_file(discovery_path: Path, expected_token: str) -> None:
    try:
        if not discovery_path.is_file():
            return
        data = json.loads(discovery_path.read_text(encoding="utf-8"))
        if data.get("token") != expected_token:
            return
        payload = {"running": False, "port": 0, "token": "", "pid": 0}
        discovery_path.write_text(json.dumps(payload, indent=2), encoding="utf-8")
    except Exception:
        pass


def start_server(
    port: int = 18765,
    token: str | None = None,
    runtime: WorkerRuntime | None = None,
) -> tuple[ThreadingHTTPServer, WorkerRuntime, int]:
    tok = token or secrets.token_urlsafe(24)
    rt = runtime or WorkerRuntime(token=tok)
    server = ThreadingHTTPServer(("127.0.0.1", port), make_handler(rt))
    actual_port = int(server.server_address[1])
    return server, rt, actual_port


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="SPW Lyrics Timing Forced Alignment Worker")
    parser.add_argument("--port", type=int, default=18765, help="Loopback port (0 for ephemeral)")
    parser.add_argument("--token", type=str, default=None, help="Optional fixed Bearer token")
    args = parser.parse_args(argv)

    discovery_path = get_data_dir() / "worker.json"
    server, runtime, actual_port = start_server(port=args.port, token=args.token)
    write_discovery_file(discovery_path, actual_port, runtime.token, runtime.device_label)
    if sys.stdout is not None:
        try:
            print(
                f"[spw-lyrics-worker] Listening on http://127.0.0.1:{actual_port} (device={runtime.device_label})",
                flush=True,
            )
        except OSError:
            pass

    def handle_stop(*_: Any) -> None:
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGINT, handle_stop)
    if hasattr(signal, "SIGTERM"):
        signal.signal(signal.SIGTERM, handle_stop)

    try:
        server.serve_forever(poll_interval=0.5)
    finally:
        clear_discovery_file(discovery_path, runtime.token)
        runtime.shutdown()
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())

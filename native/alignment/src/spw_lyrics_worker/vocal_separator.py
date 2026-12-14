"""Lightweight MDX-Net ONNX vocal separator with DirectML / CUDA / CPU support."""

from __future__ import annotations

import threading
from pathlib import Path
from typing import Callable

import numpy as np
from scipy.signal import istft, stft
from scipy.signal.windows import hann

from .models import create_ort_session, ensure_mdx_vocal_model


class MdxVocalSeparator:
    """Separates clean vocals from stereo 44.1 kHz audio using an MDX-Net ONNX model."""

    def __init__(self, model_path: Path | None = None) -> None:
        self.model_path = model_path or ensure_mdx_vocal_model()
        self.session, self.device_label = create_ort_session(self.model_path)
        self.input_name = self.session.get_inputs()[0].name
        shape = self.session.get_inputs()[0].shape

        self.dim_f = int(shape[2]) if len(shape) >= 4 and isinstance(shape[2], int) else 3072
        self.dim_t = int(shape[3]) if len(shape) >= 4 and isinstance(shape[3], int) else 256
        # MDX Kim_Vocal_2 uses dim_f=3072 -> n_fft=7680 (3072*2 + 1536? Actually n_fft=7680 -> 3841 bins, trimmed to 3072)
        if self.dim_f == 3072:
            self.n_fft = 7680
        elif self.dim_f == 2048:
            self.n_fft = 6144
        else:
            self.n_fft = max(2048, (self.dim_f - 1) * 2)
        self.hop_length = 1024
        # Match PyTorch torch.stft periodic Hann window + unnormalized magnitude scale
        self.window = hann(self.n_fft, sym=False).astype(np.float32)
        self.window_sum = float(np.sum(self.window))

    def separate(
        self,
        stereo_44k: np.ndarray,
        cancel_event: threading.Event | None = None,
        on_progress: Callable[[float], None] | None = None,
    ) -> np.ndarray:
        """Return separated stereo vocal waveform shaped (2, num_samples)."""
        if stereo_44k.ndim == 1:
            stereo = np.vstack([stereo_44k, stereo_44k])
        elif stereo_44k.shape[0] == 1:
            stereo = np.vstack([stereo_44k[0], stereo_44k[0]])
        else:
            stereo = stereo_44k[:2]

        num_samples = stereo.shape[1]
        if num_samples == 0:
            return stereo

        # STFT on both channels -> (2, F_all, T_total) complex64
        _, _, spec_l = stft(
            stereo[0],
            fs=44100,
            window=self.window,
            nperseg=self.n_fft,
            noverlap=self.n_fft - self.hop_length,
            boundary="zeros",
            padded=True,
        )
        _, _, spec_r = stft(
            stereo[1],
            fs=44100,
            window=self.window,
            nperseg=self.n_fft,
            noverlap=self.n_fft - self.hop_length,
            boundary="zeros",
            padded=True,
        )

        # Scale scipy stft (which divides by window_sum) up to unnormalized PyTorch torch.stft scale
        spec_l = spec_l * self.window_sum
        spec_r = spec_r * self.window_sum

        # Keep first dim_f frequency bins and build 4-channel tensor [Re(L), Im(L), Re(R), Im(R)]
        f_bins = min(self.dim_f, spec_l.shape[0])
        total_frames = spec_l.shape[1]
        spec_4ch = np.zeros((4, self.dim_f, total_frames), dtype=np.float32)
        spec_4ch[0, :f_bins, :] = spec_l[:f_bins, :].real
        spec_4ch[1, :f_bins, :] = spec_l[:f_bins, :].imag
        spec_4ch[2, :f_bins, :] = spec_r[:f_bins, :].real
        spec_4ch[3, :f_bins, :] = spec_r[:f_bins, :].imag

        step = max(1, self.dim_t // 2)
        out_acc = np.zeros_like(spec_4ch)
        weight_acc = np.zeros((1, 1, total_frames), dtype=np.float32)
        fade = np.hanning(self.dim_t + 2)[1:-1].astype(np.float32).reshape(1, 1, self.dim_t)

        starts = list(range(0, max(1, total_frames - self.dim_t + 1), step))
        if not starts or starts[-1] + self.dim_t < total_frames:
            starts.append(max(0, total_frames - self.dim_t))

        for idx, start in enumerate(starts):
            if cancel_event is not None and cancel_event.is_set():
                raise InterruptedError("Vocal separation cancelled")

            end = min(total_frames, start + self.dim_t)
            chunk = np.zeros((1, 4, self.dim_f, self.dim_t), dtype=np.float32)
            valid = end - start
            chunk[0, :, :, :valid] = spec_4ch[:, :, start:end]

            pred = self.session.run(None, {self.input_name: chunk})[0][0]
            out_acc[:, :, start:end] += pred[:, :, :valid] * fade[:, :, :valid]
            weight_acc[:, :, start:end] += fade[:, :, :valid]

            if on_progress is not None:
                on_progress((idx + 1) / len(starts))

        weight_acc = np.maximum(weight_acc, 1e-6)
        out_4ch = out_acc / weight_acc

        vocal_l_spec = np.zeros_like(spec_l, dtype=np.complex64)
        vocal_r_spec = np.zeros_like(spec_r, dtype=np.complex64)
        vocal_l_spec[:f_bins, :] = (out_4ch[0, :f_bins, :] + 1j * out_4ch[1, :f_bins, :]) / self.window_sum
        vocal_r_spec[:f_bins, :] = (out_4ch[2, :f_bins, :] + 1j * out_4ch[3, :f_bins, :]) / self.window_sum

        _, voc_l = istft(
            vocal_l_spec,
            fs=44100,
            window=self.window,
            nperseg=self.n_fft,
            noverlap=self.n_fft - self.hop_length,
            boundary=True,
        )
        _, voc_r = istft(
            vocal_r_spec,
            fs=44100,
            window=self.window,
            nperseg=self.n_fft,
            noverlap=self.n_fft - self.hop_length,
            boundary=True,
        )

        out = np.vstack([voc_l[:num_samples], voc_r[:num_samples]]).astype(np.float32)
        if out.shape[1] < num_samples:
            out = np.pad(out, ((0, 0), (0, num_samples - out.shape[1])), mode="constant")
        return out

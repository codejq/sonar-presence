"""Transmit signal generation. Must stay identical to dsp/SignalGen.kt in the Android app."""
from __future__ import annotations

import numpy as np


def tukey(n: int, alpha: float) -> np.ndarray:
    """Tukey (tapered cosine) window. alpha=0 is rectangular, alpha=1 is Hann."""
    if n <= 1:
        return np.ones(n)
    if alpha <= 0:
        return np.ones(n)
    alpha = min(alpha, 1.0)
    w = np.ones(n)
    edge = alpha * (n - 1) / 2.0
    for i in range(n):
        if i < edge:
            w[i] = 0.5 * (1 - np.cos(np.pi * i / edge))
        elif i > (n - 1) - edge:
            w[i] = 0.5 * (1 - np.cos(np.pi * ((n - 1) - i) / edge))
    return w


def make_chirp_period(fs: float, f0: float, f1: float, chirp_samples: int,
                      period_samples: int, taper: float = 0.2) -> np.ndarray:
    """One period of the transmitted signal: a linear up-chirp f0->f1 followed by silence.

    The app plays this period on repeat (multiplied by the amplitude and a fade-in),
    so the transmitted stream is periodic with period `period_samples`.
    """
    if chirp_samples > period_samples:
        raise ValueError("chirp longer than period")
    if f1 >= fs / 2:
        raise ValueError("f1 must be below Nyquist")
    t = np.arange(chirp_samples) / fs
    T = chirp_samples / fs
    phase = 2 * np.pi * (f0 * t + (f1 - f0) * t * t / (2 * T))
    x = np.sin(phase) * tukey(chirp_samples, taper)
    out = np.zeros(period_samples)
    out[:chirp_samples] = x
    return out


def max_unambiguous_range(fs: float, period_samples: int, c: float = 343.0) -> float:
    return c * period_samples / fs / 2


def range_resolution(f0: float, f1: float, c: float = 343.0) -> float:
    return c / (2 * abs(f1 - f0))

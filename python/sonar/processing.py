"""Echo profile (range profile) computation. Mirrors dsp/EchoProcessor.kt.

Because the transmitted signal is periodic with period P, a circular cross-correlation of
any P consecutive received samples with one transmitted period gives the echo profile of
that frame, whatever the (unknown) offset between playback and recording. The strongest
peak is the direct speaker-to-mic path; we roll every profile so that peak sits at lag 0
and normalise its complex value to 1. After that, lag k means a round trip k samples
longer than the direct path, i.e. a reflector at about k * c / (2 fs) metres.
"""
from __future__ import annotations

import numpy as np

from . import SPEED_OF_SOUND


def band_mask(P: int, fs: float, f0: float, f1: float, margin_hz: float = 500.0) -> np.ndarray:
    """Positive-frequency bins inside the chirp band, times 2 (analytic signal)."""
    freqs = np.fft.fftfreq(P, 1.0 / fs)
    lo, hi = min(f0, f1) - margin_hz, max(f0, f1) + margin_hz
    m = ((freqs >= lo) & (freqs <= hi) & (freqs > 0)).astype(float)
    return 2.0 * m


def frame_signal(rx: np.ndarray, P: int, start: int = 0) -> np.ndarray:
    n = (len(rx) - start) // P
    if n <= 0:
        return np.zeros((0, P))
    return rx[start:start + n * P].reshape(n, P)


def echo_profiles(rx: np.ndarray, tx_period: np.ndarray, fs: float, f0: float, f1: float,
                  start: int = 0) -> np.ndarray:
    """Complex analytic circular cross-correlation per frame, shape (frames, P).

    Normalised so that a received copy of the transmitted period with gain g gives a peak
    of magnitude g.
    """
    P = len(tx_period)
    frames = frame_signal(np.asarray(rx, dtype=float), P, start)
    R = np.fft.fft(tx_period)
    energy = float(np.sum(tx_period ** 2))
    H = np.conj(R) * band_mask(P, fs, f0, f1) / energy
    X = np.fft.fft(frames, axis=1)
    return np.fft.ifft(X * H[None, :], axis=1)


def find_direct_path(profiles: np.ndarray) -> int:
    """Lag of the direct speaker-to-mic path (strongest average peak)."""
    return int(np.argmax(np.mean(np.abs(profiles), axis=0)))


def align_profiles(profiles: np.ndarray, lag: int | None = None, track: bool = True,
                   search: int = 8) -> tuple[np.ndarray, np.ndarray]:
    """Roll each profile so the direct path is at index 0 and normalise it to 1+0j.

    With track=True each frame re-finds its direct path within +-search samples of the
    global lag, which survives a dropped audio buffer. Returns (aligned, lags).
    """
    n, P = profiles.shape
    if lag is None:
        lag = find_direct_path(profiles)
    out = np.empty_like(profiles)
    lags = np.empty(n, dtype=int)
    for t in range(n):
        p = profiles[t]
        L = lag
        if track:
            idx = (lag + np.arange(-search, search + 1)) % P
            L = int(idx[np.argmax(np.abs(p[idx]))])
        q = np.roll(p, -L)
        d = q[0]
        out[t] = q / d if abs(d) > 1e-12 else q
        lags[t] = L
    return out, lags


def range_axis(P: int, fs: float, c: float = SPEED_OF_SOUND) -> np.ndarray:
    return np.arange(P) * c / (2.0 * fs)


def baseline(aligned: np.ndarray) -> np.ndarray:
    """Static echo profile of a session (mean of aligned complex profiles)."""
    return np.mean(aligned, axis=0)


def subtract_baseline(aligned: np.ndarray, base: np.ndarray) -> np.ndarray:
    return aligned - base[None, :]


def clutter_removal(aligned: np.ndarray, alpha: float = 0.05) -> np.ndarray:
    """Causal moving-target indicator: subtract an exponential moving average per range bin."""
    out = np.empty_like(aligned)
    bg = aligned[0].copy()
    for t in range(aligned.shape[0]):
        out[t] = aligned[t] - bg
        bg = (1 - alpha) * bg + alpha * aligned[t]
    return out


def to_db(x: np.ndarray, floor: float = 1e-12) -> np.ndarray:
    return 10 * np.log10(np.abs(x) ** 2 + floor)


def timing_offset(timing_rows: np.ndarray, fs: float) -> float | None:
    """Estimate rx_index - tx_index from the app's timing.csv (needs both timestamps).

    Columns: wall_ns, out_frame, out_time_ns, in_frame, in_time_ns. Returns the median
    estimate in samples, or None when no usable row exists. Only a cross-check: the
    direct-path peak is the primary alignment.
    """
    if timing_rows is None or len(timing_rows) == 0:
        return None
    rows = np.atleast_2d(timing_rows)
    ok = (rows[:, 2] > 0) & (rows[:, 4] > 0)
    if not np.any(ok):
        return None
    r = rows[ok]
    d = r[:, 3] - r[:, 1] + (r[:, 2] - r[:, 4]) * fs / 1e9
    return float(np.median(d))

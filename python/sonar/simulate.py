"""Synthetic sonar sessions for testing the pipeline and training a placeholder model.

Physics model (per frame, steady-state periodic transmission):
  rx_frame = sum_i a_i * delay(tx_period, tau_i(t)) + noise
with a fractional circular delay applied in the frequency domain, so each reflector also
gets the correct carrier phase rotation. Reflectors: the direct path, static clutter
(walls, furniture) and optionally a person. A still person breathes (a few millimetres at
0.15 to 0.45 Hz) and sways slightly; a moving person walks around the room.

This is a simplified model. It is good enough to verify the code and to give the app a
working placeholder model, not to replace real labelled recordings.
"""
from __future__ import annotations

import numpy as np

from . import SPEED_OF_SOUND
from .signal import make_chirp_period


def _loguniform(rng, lo, hi, size=None):
    return np.exp(rng.uniform(np.log(lo), np.log(hi), size))


def person_trajectory(label: str, n_frames: int, frame_dt: float, rng) -> tuple[np.ndarray, np.ndarray]:
    """Returns (range_m, amplitude) per frame, shape (n_frames, n_points)."""
    t = np.arange(n_frames) * frame_dt
    if label == "still":
        r0 = rng.uniform(0.5, 3.5)
        n_pts = rng.integers(1, 4)
        offs = rng.uniform(0, 0.25, n_pts)
        amp0 = _loguniform(rng, 1e-3, 2e-2) / max(r0, 0.5)
        br_amp = rng.uniform(0.001, 0.006)
        br_f = rng.uniform(0.15, 0.45)
        ph = rng.uniform(0, 2 * np.pi)
        sway = np.cumsum(rng.normal(0, 0.00015, n_frames))
        sway -= np.linspace(0, sway[-1], n_frames)  # keep it bounded
        base = r0 + br_amp * np.sin(2 * np.pi * br_f * t + ph) + sway
        # chest moves most, other points less
        r = r0 + offs[None, :] + (base[:, None] - r0) * np.linspace(1, 0.3, n_pts)[None, :]
        a = amp0 * rng.uniform(0.3, 1.0, n_pts)[None, :] * (1 + 0.05 * rng.normal(size=(n_frames, 1)))
        return r, np.broadcast_to(a, r.shape).copy()
    if label == "moving":
        n_pts = rng.integers(2, 5)
        r = np.empty(n_frames)
        r[0] = rng.uniform(0.5, 3.8)
        v = rng.uniform(0.2, 1.3) * rng.choice([-1, 1])
        for i in range(1, n_frames):
            if rng.random() < frame_dt / 1.5:  # change direction or speed every ~1.5 s
                v = rng.uniform(0.0, 1.3) * rng.choice([-1, 1])
            r[i] = r[i - 1] + v * frame_dt
            if r[i] < 0.4 or r[i] > 4.0:
                v = -v
                r[i] = np.clip(r[i], 0.4, 4.0)
        offs = rng.uniform(0, 0.35, n_pts)
        swing = 0.05 * np.sin(2 * np.pi * rng.uniform(0.8, 2.0) * t)[:, None] * rng.uniform(0, 1, n_pts)[None, :]
        rr = r[:, None] + offs[None, :] + swing
        amp0 = _loguniform(rng, 1e-3, 2e-2)
        a = amp0 / np.maximum(rr, 0.5) * rng.uniform(0.3, 1.0, n_pts)[None, :]
        a = a * (1 + 0.3 * rng.normal(size=a.shape)).clip(0.2, None)
        return rr, a
    return np.zeros((n_frames, 0)), np.zeros((n_frames, 0))


def simulate_session(label: str, n_frames: int = 400, fs: int = 48000, P: int = 2048,
                     f0: float = 18000, f1: float = 22000, chirp_samples: int = 480,
                     rng: np.random.Generator | None = None, start_offset: int | None = None,
                     noise: float | None = None) -> tuple[np.ndarray, np.ndarray, dict]:
    """Return (rx, tx_period, info). rx is a continuous time-domain recording."""
    rng = rng or np.random.default_rng()
    tx = make_chirp_period(fs, f0, f1, chirp_samples, P)
    R = np.fft.fft(tx)
    kk = np.fft.fftfreq(P) * P  # signed bin index -> real-valued impulse responses
    frame_dt = P / fs
    c = SPEED_OF_SOUND * (1 + rng.normal(0, 0.002))

    latency = rng.integers(64, 4000) if start_offset is None else start_offset
    gain = _loguniform(rng, 0.05, 0.8)

    # static clutter
    n_static = rng.integers(4, 20)
    s_r = rng.uniform(0.25, 8.0, n_static)
    s_a = _loguniform(rng, 1e-3, 4e-2, n_static) / np.maximum(s_r, 0.5)
    drift = rng.normal(0, 2e-5)  # slow speed-of-sound drift per second (temperature)

    # optional vibrating object in any label (fan, curtain): small, not a person
    vib = None
    if rng.random() < 0.3:
        vib = (rng.uniform(0.5, 4.0), _loguniform(rng, 1e-4, 3e-3), rng.uniform(5e-5, 3e-4),
               rng.uniform(1.0, 8.0))

    pr, pa = person_trajectory(label, n_frames, frame_dt, rng)
    sigma = noise if noise is not None else _loguniform(rng, 5e-5, 1e-3)
    dp_extra = rng.uniform(0, 1.0)  # direct path geometry, fraction of a sample

    rx = np.empty(n_frames * P)
    for t in range(n_frames):
        scale = 1 + drift * t * frame_dt
        delays = [latency + dp_extra]
        amps = [1.0]
        delays += list(latency + 2 * s_r * scale / c * fs)
        amps += list(s_a)
        if vib is not None:
            vr, va, vamp, vf = vib
            delays.append(latency + 2 * (vr + vamp * np.sin(2 * np.pi * vf * t * frame_dt)) / c * fs)
            amps.append(va)
        if pr.shape[1]:
            delays += list(latency + 2 * pr[t] / c * fs)
            amps += list(pa[t])
        d = np.asarray(delays)[:, None]
        a = np.asarray(amps)[:, None]
        Hf = np.sum(a * np.exp(-2j * np.pi * kk[None, :] * d / P), axis=0)
        frame = np.real(np.fft.ifft(R * Hf)) * gain
        rx[t * P:(t + 1) * P] = frame + rng.normal(0, sigma * gain, P)
    info = {"latency": int(latency), "label": label, "noise": float(sigma), "gain": float(gain)}
    return rx, tx, info


def delayed_echo_signal(tx_period: np.ndarray, n_periods: int, echoes: list[tuple[float, float]],
                        start: int = 0, noise: float = 0.0, rng=None) -> np.ndarray:
    """Exact time-domain test signal: periodic tx, each echo (delay_samples, gain) applied
    as a fractional delay over the whole stream, then cut starting at `start`."""
    rng = rng or np.random.default_rng(0)
    P = len(tx_period)
    total = (n_periods + 4) * P
    x = np.tile(tx_period, n_periods + 4)
    X = np.fft.fft(x)
    k = np.fft.fftfreq(total) * total
    y = np.zeros(total)
    for d, g in echoes:
        y += g * np.real(np.fft.ifft(X * np.exp(-2j * np.pi * k * d / total)))
    y = y[2 * P + start: 2 * P + start + n_periods * P]
    if noise:
        y = y + rng.normal(0, noise, len(y))
    return y

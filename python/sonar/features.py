"""Neural-net input features. Mirrors dsp/FeatureExtractor.kt exactly.

Input: aligned complex echo profiles (direct path at lag 0, normalised to 1).
For a window of T frames:
  1. crop lags [k0, k0 + pool*bins)          (about 0.23 m to 3.9 m at 48 kHz)
  2. subtract the window's mean profile       (keeps only what changes: motion, breathing)
  3. average |.|^2 over groups of `pool` lags (range pooling)
  4. db = 10*log10(power + 1e-12)
  5. x = (db - median(db over the whole window) + db_offset) / db_scale, clipped to [-clip, clip]
     Subtracting the median puts the noise floor at 0, so phone volume and mic gain
     do not change the input.
Output shape (T, bins). No empty-room calibration is needed.
"""
from __future__ import annotations

from dataclasses import dataclass, asdict

import numpy as np


@dataclass(frozen=True)
class FeatureConfig:
    window: int = 64        # frames per window (about 2.7 s at 48 kHz / 2048)
    k0: int = 64            # first lag used
    pool: int = 8           # lags per range bin
    bins: int = 128         # range bins
    db_offset: float = 0.0
    db_scale: float = 20.0
    clip: float = 5.0
    hop: int = 8            # frames between windows (inference rate)

    def to_dict(self) -> dict:
        return asdict(self)

    @staticmethod
    def from_dict(d: dict) -> "FeatureConfig":
        keys = FeatureConfig.__dataclass_fields__.keys()
        return FeatureConfig(**{k: d[k] for k in keys if k in d})


def window_features(aligned_window: np.ndarray, cfg: FeatureConfig = FeatureConfig()) -> np.ndarray:
    T = aligned_window.shape[0]
    end = cfg.k0 + cfg.pool * cfg.bins
    if aligned_window.shape[1] < end:
        raise ValueError(f"profile length {aligned_window.shape[1]} < required {end}")
    w = aligned_window[:, cfg.k0:end]
    d = w - w.mean(axis=0, keepdims=True)
    e = (np.abs(d) ** 2).reshape(T, cfg.bins, cfg.pool).mean(axis=2)
    db = 10.0 * np.log10(e + 1e-12)
    x = (db - np.median(db) + cfg.db_offset) / cfg.db_scale
    return np.clip(x, -cfg.clip, cfg.clip).astype(np.float32)


def session_windows(aligned: np.ndarray, cfg: FeatureConfig = FeatureConfig(),
                    skip_frames: int = 0) -> np.ndarray:
    """All windows of a session, shape (N, window, bins)."""
    out = []
    t = skip_frames
    while t + cfg.window <= aligned.shape[0]:
        out.append(window_features(aligned[t:t + cfg.window], cfg))
        t += cfg.hop
    if not out:
        return np.zeros((0, cfg.window, cfg.bins), dtype=np.float32)
    return np.stack(out)

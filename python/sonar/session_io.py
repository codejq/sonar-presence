"""Load and write recording sessions in the app's format.

A session folder holds:
  metadata.json      labels, signal parameters, device and audio-stream info
  rx.wav             microphone recording, mono float32
  tx_reference.wav   one transmitted period (the app plays it on repeat), mono float32
  timing.csv         wall_ns,out_frame,out_time_ns,in_frame,in_time_ns (optional)
"""
from __future__ import annotations

import json
import struct
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np
from scipy.io import wavfile

LABELS = ("empty", "still", "moving")


@dataclass
class Session:
    path: Path
    meta: dict
    rx: np.ndarray
    tx_period: np.ndarray
    fs: int
    f0: float
    f1: float
    timing: np.ndarray | None = field(default=None)

    @property
    def label(self) -> str:
        return self.meta.get("label", "")


def read_wav_float(path: Path) -> tuple[int, np.ndarray]:
    fs, x = wavfile.read(str(path))
    if x.dtype == np.int16:
        x = x.astype(np.float64) / 32768.0
    elif x.dtype == np.int32:
        x = x.astype(np.float64) / 2147483648.0
    else:
        x = x.astype(np.float64)
    if x.ndim > 1:
        x = x[:, 0]
    return int(fs), x


def write_wav_float32(path: Path, x: np.ndarray, fs: int) -> None:
    """Same byte layout as the app's C++ WavWriter (44-byte header, format 3)."""
    data = np.asarray(x, dtype="<f4").tobytes()
    header = b"RIFF" + struct.pack("<I", 36 + len(data)) + b"WAVE"
    header += b"fmt " + struct.pack("<IHHIIHH", 16, 3, 1, fs, fs * 4, 4, 32)
    header += b"data" + struct.pack("<I", len(data))
    Path(path).write_bytes(header + data)


def load_session(path: str | Path) -> Session:
    path = Path(path)
    meta = json.loads((path / "metadata.json").read_text())
    files = meta.get("files", {})
    fs, rx = read_wav_float(path / files.get("rx", "rx.wav"))
    _, tx = read_wav_float(path / files.get("tx_reference", "tx_reference.wav"))
    sig = meta.get("signal", {})
    timing = None
    tpath = path / files.get("timing", "timing.csv")
    if tpath.exists():
        try:
            t = np.loadtxt(tpath, delimiter=",", skiprows=1, ndmin=2)
            timing = t if t.size else None
        except ValueError:
            timing = None
    return Session(path, meta, rx, tx, fs, float(sig.get("f0_hz", 18000)),
                   float(sig.get("f1_hz", 22000)), timing)


def find_sessions(root: str | Path) -> list[Path]:
    return sorted(p.parent for p in Path(root).rglob("metadata.json"))


def write_session(path: str | Path, rx: np.ndarray, tx_period: np.ndarray, fs: int,
                  f0: float, f1: float, label: str, extra: dict | None = None) -> Path:
    """Write a session in the app's format (used for simulated data and tests)."""
    path = Path(path)
    path.mkdir(parents=True, exist_ok=True)
    write_wav_float32(path / "rx.wav", rx, fs)
    write_wav_float32(path / "tx_reference.wav", tx_period, fs)
    meta = {
        "schema_version": 1,
        "label": label,
        "signal": {"type": "fmcw_linear_chirp", "f0_hz": f0, "f1_hz": f1,
                   "period_samples": len(tx_period), "sample_rate": fs},
        "files": {"rx": "rx.wav", "tx_reference": "tx_reference.wav"},
    }
    if extra:
        meta.update(extra)
    (path / "metadata.json").write_text(json.dumps(meta, indent=2))
    return path

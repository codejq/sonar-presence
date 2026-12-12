#!/usr/bin/env python3
"""Write golden test vectors so the Kotlin DSP tests check that the app computes exactly
what Python computes (echo profiles, features, model output).

    python scripts/export_golden.py --model ../models/presence_model.spnn
"""
from __future__ import annotations

import argparse
import shutil
import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from sonar.features import FeatureConfig, window_features  # noqa: E402
from sonar.model import load_spnn, spnn_forward  # noqa: E402
from sonar.processing import align_profiles, echo_profiles  # noqa: E402
from sonar.session_io import write_wav_float32  # noqa: E402
from sonar.simulate import simulate_session  # noqa: E402

FS, P, F0, F1, CHIRP, TAPER = 48000, 2048, 18000.0, 22000.0, 480, 0.2
FRAMES, CALIB = 80, 8


def f32(path, arr):
    np.asarray(arr, dtype="<f4").tofile(path)


def main():
    here = Path(__file__).resolve().parents[2]
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", type=Path, default=here / "models" / "presence_model.spnn")
    ap.add_argument("--out", type=Path, default=here / "android/dsp/src/test/resources/golden")
    args = ap.parse_args()
    out = args.out
    out.mkdir(parents=True, exist_ok=True)
    cfg = FeatureConfig()

    rx, tx, info = simulate_session("still", n_frames=FRAMES, rng=np.random.default_rng(42),
                                    noise=2e-4)
    rx = rx.astype(np.float32).astype(np.float64)
    tx = tx.astype(np.float32).astype(np.float64)
    prof = echo_profiles(rx, tx, FS, F0, F1)
    aligned, lags = align_profiles(prof)
    crop = cfg.k0 + cfg.pool * cfg.bins
    a = aligned[CALIB:, :crop]
    feats = window_features(aligned[FRAMES - cfg.window:], cfg)
    meta, layers = load_spnn(args.model)
    probs = spnn_forward(layers, feats)

    f32(out / "tx.f32", tx)
    f32(out / "rx.f32", rx)
    f32(out / "aligned_re.f32", a.real)
    f32(out / "aligned_im.f32", a.imag)
    f32(out / "features.f32", feats)
    f32(out / "probs.f32", probs)
    write_wav_float32(out / "tx.wav", tx, FS)
    shutil.copy(args.model, out / "test_model.spnn")
    props = {"fs": FS, "period": P, "f0": F0, "f1": F1, "chirp": CHIRP, "taper": TAPER,
             "frames": FRAMES, "calib": CALIB, "crop": crop, "lag": int(lags[-1])}
    (out / "params.properties").write_text("".join(f"{k}={v}\n" for k, v in props.items()))
    print(f"wrote golden vectors to {out} (lag {lags[-1]}, probs {np.round(probs, 3)})")


if __name__ == "__main__":
    main()

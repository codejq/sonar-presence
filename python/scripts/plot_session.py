#!/usr/bin/env python3
"""Plot one recorded session.

    python scripts/plot_session.py SESSION_DIR [--baseline EMPTY_SESSION_DIR]
                                   [--model ../models/presence_model.spnn] [--out plot.png]

Panels: static echo profile, range-time map of what changes (motion and breathing),
range-time map against an empty-room baseline (if given) and the model's presence
probability over time (if a model is given).
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from sonar.features import FeatureConfig, window_features  # noqa: E402
from sonar.processing import (align_profiles, baseline, clutter_removal, echo_profiles,  # noqa: E402
                              range_axis, subtract_baseline, timing_offset, to_db)
from sonar.session_io import load_session  # noqa: E402


def aligned_of(session, skip_s=0.5):
    prof = echo_profiles(session.rx, session.tx_period, session.fs, session.f0, session.f1)
    skip = int(np.ceil(skip_s * session.fs / len(session.tx_period)))
    aligned, lags = align_profiles(prof[skip:])
    return aligned, lags


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("session", type=Path)
    ap.add_argument("--baseline", type=Path, help="empty-room session from the same phone position")
    ap.add_argument("--model", type=Path, help="presence_model.spnn to run over the session")
    ap.add_argument("--max-range", type=float, default=5.0)
    ap.add_argument("--out", type=Path, help="save to this PNG instead of showing a window")
    args = ap.parse_args()

    import matplotlib
    if args.out:
        matplotlib.use("Agg")
    import matplotlib.pyplot as plt

    s = load_session(args.session)
    P = len(s.tx_period)
    aligned, lags = aligned_of(s)
    r = range_axis(P, s.fs)
    kmax = min(P, int(np.searchsorted(r, args.max_range)) + 1)
    t = np.arange(len(aligned)) * P / s.fs
    print(f"{s.path.name}: label={s.label!r} fs={s.fs} P={P} frames={len(aligned)} "
          f"direct-path lag {np.median(lags):.0f} (spread {np.ptp(lags)})")
    est = timing_offset(s.timing, s.fs)
    if est is not None:
        print(f"timestamp-based offset {est:.1f} samples -> lag {est % P:.1f} (cross-check)")

    panels = 2 + bool(args.baseline) + bool(args.model)
    fig, axes = plt.subplots(panels, 1, figsize=(10, 3.2 * panels), constrained_layout=True)
    ax = axes[0]
    ax.plot(r[:kmax], to_db(np.mean(aligned, axis=0)[:kmax]))
    ax.set(title=f"{s.path.name} ({s.label}): static echo profile", xlabel="range (m)",
           ylabel="dB re direct path")
    ax.grid(alpha=0.3)

    def rt(ax, data, title):
        db = to_db(data[:, :kmax]).T
        floor = np.median(db)
        im = ax.imshow(db, aspect="auto", origin="lower", extent=[t[0], t[-1], r[0], r[kmax - 1]],
                       vmin=floor, vmax=floor + 35, cmap="viridis")
        ax.set(title=title, xlabel="time (s)", ylabel="range (m)")
        fig.colorbar(im, ax=ax, label="dB")

    rt(axes[1], clutter_removal(aligned, 0.1), "what changes (moving-target filter)")
    i = 2
    if args.baseline:
        b, _ = aligned_of(load_session(args.baseline))
        rt(axes[i], subtract_baseline(aligned, baseline(b)), f"difference from empty room ({args.baseline.name})")
        i += 1
    if args.model:
        from sonar.model import load_spnn, spnn_forward
        meta, layers = load_spnn(args.model)
        cfg = FeatureConfig.from_dict({k: float(v) if "." in v else int(v)
                                       for k, v in meta.items() if k in FeatureConfig.__dataclass_fields__})
        classes = meta.get("classes", "empty,still,moving").split(",")
        tt, probs = [], []
        for start in range(0, len(aligned) - cfg.window + 1, cfg.hop):
            probs.append(spnn_forward(layers, window_features(aligned[start:start + cfg.window], cfg)))
            tt.append(t[start + cfg.window - 1])
        probs = np.array(probs)
        ax = axes[i]
        for c in range(probs.shape[1]):
            ax.plot(tt, probs[:, c], label=classes[c])
        ax.plot(tt, 1 - probs[:, classes.index("empty")], "k--", label="presence")
        ax.set(title="model output", xlabel="time (s)", ylim=(-0.05, 1.05))
        ax.legend(loc="upper right")
        ax.grid(alpha=0.3)
        print("mean presence probability:", float(np.mean(1 - probs[:, classes.index("empty")])))
    if args.out:
        fig.savefig(args.out, dpi=110)
        print(f"saved {args.out}")
    else:
        plt.show()


if __name__ == "__main__":
    main()

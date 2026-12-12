#!/usr/bin/env python3
"""Write simulated sessions in the app's format, to try the tools without a phone.

    python scripts/simulate_sessions.py --out /tmp/sim --per-class 2
"""
import argparse
import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from sonar.session_io import write_session  # noqa: E402
from sonar.simulate import simulate_session  # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--per-class", type=int, default=2)
    ap.add_argument("--frames", type=int, default=400)
    ap.add_argument("--seed", type=int, default=7)
    a = ap.parse_args()
    rng = np.random.default_rng(a.seed)
    for label in ("empty", "still", "moving"):
        for i in range(a.per_class):
            rx, tx, info = simulate_session(label, n_frames=a.frames, rng=rng)
            p = write_session(a.out / f"sim_{label}_{i}", rx, tx, 48000, 18000.0, 22000.0, label,
                              {"simulated": True, "sim_info": info})
            print("wrote", p)


if __name__ == "__main__":
    main()

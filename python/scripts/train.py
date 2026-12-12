#!/usr/bin/env python3
"""Train the presence CNN and export it for the app.

Real data (recommended):
    python scripts/train.py --sessions /path/to/sessions --out models
Synthetic only (placeholder model, what ships in the app):
    python scripts/train.py --synthetic 80 --out models
Both: pass --sessions and --synthetic; the validation set is always real sessions when any exist.

Writes to --out: presence_model.keras, presence_model.tflite, presence_model.spnn,
training_report.txt. Copy presence_model.spnn into the app (see README) to use it.
"""
from __future__ import annotations

import argparse
import sys
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from sonar.features import FeatureConfig, session_windows  # noqa: E402
from sonar.model import CLASSES, build_model, export_spnn, export_tflite, load_spnn, spnn_forward  # noqa: E402
from sonar.processing import align_profiles, echo_profiles  # noqa: E402
from sonar.session_io import find_sessions, load_session  # noqa: E402
from sonar.simulate import simulate_session  # noqa: E402

FS, P, F0, F1, CHIRP = 48000, 2048, 18000.0, 22000.0, 480
SKIP_S = 0.5  # fade-in at the start of every recording


def windows_from_rx(rx, tx, fs, f0, f1, cfg):
    aligned = align_profiles(echo_profiles(rx, tx, fs, f0, f1))[0]
    skip = int(np.ceil(SKIP_S * fs / len(tx)))
    return session_windows(aligned, cfg, skip_frames=skip)


def _synth(args):
    label, seed, frames, cfg = args
    rng = np.random.default_rng(seed)
    rx, tx, _ = simulate_session(label, n_frames=frames, fs=FS, P=P, f0=F0, f1=F1,
                                 chirp_samples=CHIRP, rng=rng)
    return label, windows_from_rx(rx, tx, FS, F0, F1, cfg)


def load_real(root, cfg):
    groups = []
    for path in find_sessions(root):
        try:
            s = load_session(path)
        except Exception as e:  # noqa: BLE001
            print(f"skip {path}: {e}")
            continue
        if s.label not in CLASSES:
            print(f"skip {path.name}: label '{s.label}' not in {CLASSES}")
            continue
        if s.fs != FS or len(s.tx_period) != P:
            print(f"skip {path.name}: fs={s.fs} P={len(s.tx_period)} (model expects {FS}/{P})")
            continue
        w = windows_from_rx(s.rx, s.tx_period, s.fs, s.f0, s.f1, cfg)
        if len(w):
            groups.append((CLASSES.index(s.label), w, path.name))
    return groups


def confusion(y, p, n):
    m = np.zeros((n, n), dtype=int)
    for a, b in zip(y, p):
        m[a, b] += 1
    return m


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--sessions", type=Path, help="folder with recorded sessions")
    ap.add_argument("--synthetic", type=int, default=None, help="synthetic sessions per class")
    ap.add_argument("--frames", type=int, default=320, help="frames per synthetic session")
    ap.add_argument("--epochs", type=int, default=20)
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--out", type=Path, default=Path("models"))
    ap.add_argument("--assets", type=Path, help="also copy presence_model.spnn here (app assets)")
    args = ap.parse_args()

    import keras
    keras.utils.set_random_seed(args.seed)
    cfg = FeatureConfig()
    args.out.mkdir(parents=True, exist_ok=True)

    real = load_real(args.sessions, cfg) if args.sessions else []
    n_syn = args.synthetic if args.synthetic is not None else (0 if real else 80)
    synth = []
    if n_syn:
        jobs = [(lab, args.seed * 100000 + i * 3 + c, args.frames, cfg)
                for i in range(n_syn) for c, lab in enumerate(CLASSES)]
        with ProcessPoolExecutor() as ex:
            for lab, w in ex.map(_synth, jobs, chunksize=4):
                synth.append((CLASSES.index(lab), w, f"synthetic-{lab}"))
    if not real and not synth:
        sys.exit("no training data")

    rng = np.random.default_rng(args.seed)

    def split(groups, frac=0.2):
        idx = rng.permutation(len(groups))
        nv = max(1, int(len(groups) * frac)) if len(groups) > 1 else 0
        return [groups[i] for i in idx[nv:]], [groups[i] for i in idx[:nv]]

    if real:
        tr_real, va = split(real)
        tr = tr_real + synth
        source = f"{len(real)} real sessions" + (f" + {len(synth)} synthetic" if synth else "")
    else:
        tr, va = split(synth)
        source = f"{len(synth)} synthetic sessions (placeholder, not real data)"

    def stack(groups):
        X = np.concatenate([g[1] for g in groups])[..., None]
        y = np.concatenate([np.full(len(g[1]), g[0]) for g in groups])
        return X, y

    Xtr, ytr = stack(tr)
    Xva, yva = stack(va) if va else (Xtr[:0], ytr[:0])
    counts = np.bincount(ytr, minlength=3)
    cw = {i: len(ytr) / (3 * max(c, 1)) for i, c in enumerate(counts)}
    print(f"train windows {len(ytr)} {dict(zip(CLASSES, counts))}, val windows {len(yva)}")

    model = build_model(cfg)
    model.fit(Xtr, ytr, validation_data=(Xva, yva) if len(yva) else None,
              epochs=args.epochs, batch_size=64, class_weight=cw, verbose=2,
              callbacks=[keras.callbacks.EarlyStopping(patience=5, restore_best_weights=True,
                                                       monitor="val_loss" if len(yva) else "loss")])

    report = [f"data: {source}", f"train windows: {len(ytr)}, val windows: {len(yva)}"]
    if len(yva):
        pred = model.predict(Xva, verbose=0).argmax(1)
        acc = float((pred == yva).mean())
        pres_true, pres_pred = yva > 0, pred > 0
        report += [f"val accuracy (3 classes): {acc:.3f}",
                   f"val presence accuracy (person vs empty): {(pres_true == pres_pred).mean():.3f}",
                   "confusion (rows true, cols predicted) " + " ".join(CLASSES),
                   str(confusion(yva, pred, 3))]

    model.save(args.out / "presence_model.keras")
    export_tflite(model, args.out / "presence_model.tflite")
    meta = dict(cfg.to_dict())
    meta.update(classes=list(CLASSES), sample_rate=FS, period_samples=P, f0_hz=F0, f1_hz=F1,
                chirp_samples=CHIRP, taper=0.2, trained_on=source)
    export_spnn(model, args.out / "presence_model.spnn", meta)

    # verify both exports reproduce the Keras output
    sample = (Xva if len(Xva) else Xtr)[:32]
    ref = model.predict(sample, verbose=0)
    _, layers = load_spnn(args.out / "presence_model.spnn")
    d_spnn = max(np.abs(spnn_forward(layers, s[..., 0]) - r).max() for s, r in zip(sample, ref))
    import tensorflow as tf
    it = tf.lite.Interpreter(model_path=str(args.out / "presence_model.tflite"))
    it.allocate_tensors()
    i_in, i_out = it.get_input_details()[0]["index"], it.get_output_details()[0]["index"]
    d_tfl = 0.0
    for s, r in zip(sample, ref):
        it.set_tensor(i_in, s[None].astype(np.float32))
        it.invoke()
        d_tfl = max(d_tfl, float(np.abs(it.get_tensor(i_out)[0] - r).max()))
    report += [f"export check, max |prob diff| vs Keras: spnn {d_spnn:.2e}, tflite {d_tfl:.2e}"]
    text = "\n".join(report)
    print(text)
    (args.out / "training_report.txt").write_text(text + "\n")
    if args.assets:
        args.assets.mkdir(parents=True, exist_ok=True)
        (args.assets / "presence_model.spnn").write_bytes((args.out / "presence_model.spnn").read_bytes())
        print(f"copied model to {args.assets}")


if __name__ == "__main__":
    main()

import numpy as np
import pytest

from sonar.features import FeatureConfig, session_windows, window_features
from sonar.processing import align_profiles, echo_profiles
from sonar.session_io import load_session, write_session, find_sessions
from sonar.simulate import simulate_session

FS, P, F0, F1 = 48000, 2048, 18000.0, 22000.0


def _windows(label, seed, n=200):
    rng = np.random.default_rng(seed)
    rx, tx, _ = simulate_session(label, n_frames=n, rng=rng, noise=3e-4)
    aligned = align_profiles(echo_profiles(rx, tx, FS, F0, F1))[0]
    return session_windows(aligned)


def test_feature_shape_and_range():
    w = _windows("still", 0)
    cfg = FeatureConfig()
    assert w.shape[1:] == (cfg.window, cfg.bins)
    assert w.dtype == np.float32
    assert np.all(np.abs(w) <= cfg.clip)


def test_static_scene_gives_low_features():
    # a perfectly static scene has nothing left after removing the window mean
    aligned = np.tile(np.exp(1j * np.linspace(0, 9, P)), (64, 1))
    x = window_features(aligned)
    assert np.abs(x).max() < 1e-3  # everything sits at the noise floor (0 after median removal)


@pytest.mark.parametrize("seed", [1, 2, 3])
def test_simulated_classes_are_separable_by_energy(seed):
    e = {lab: _windows(lab, seed).mean() for lab in ("empty", "still", "moving")}
    assert e["empty"] < e["still"]
    assert e["empty"] < e["moving"]


def test_session_roundtrip(tmp_path):
    rx, tx, _ = simulate_session("moving", n_frames=50, rng=np.random.default_rng(5))
    write_session(tmp_path / "s1", rx, tx, FS, F0, F1, "moving", {"room": "lab"})
    s = load_session(tmp_path / "s1")
    assert s.fs == FS and s.label == "moving" and s.meta["room"] == "lab"
    assert np.allclose(s.rx, rx.astype(np.float32))
    assert np.allclose(s.tx_period, tx.astype(np.float32))
    assert find_sessions(tmp_path) == [tmp_path / "s1"]

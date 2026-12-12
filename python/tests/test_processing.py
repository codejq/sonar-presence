import numpy as np
import pytest

from sonar import SPEED_OF_SOUND
from sonar.processing import (align_profiles, clutter_removal, echo_profiles, range_axis,
                              subtract_baseline, baseline, timing_offset)
from sonar.signal import make_chirp_period, tukey
from sonar.simulate import delayed_echo_signal

FS, P, F0, F1, L = 48000, 2048, 18000.0, 22000.0, 480


@pytest.fixture(scope="module")
def tx():
    return make_chirp_period(FS, F0, F1, L, P)


def test_tukey_edges():
    w = tukey(100, 0.2)
    assert w[0] == pytest.approx(0.0)
    assert w[-1] == pytest.approx(0.0)
    assert w[50] == pytest.approx(1.0)
    assert np.allclose(w, w[::-1])


def test_chirp_spectrum_in_band(tx):
    spec = np.abs(np.fft.rfft(tx)) ** 2
    f = np.fft.rfftfreq(P, 1 / FS)
    inband = spec[(f >= F0 - 500) & (f <= F1 + 500)].sum()
    assert inband / spec.sum() > 0.99  # nothing audible below 17.5 kHz


@pytest.mark.parametrize("start", [0, 123, 1999])
def test_direct_path_and_echo_ranges(tx, start):
    latency = 700.3
    echoes = [(latency, 1.0), (latency + 140.0, 0.05), (latency + 560.5, 0.02)]
    rx = delayed_echo_signal(tx, 40, echoes, start=start, noise=1e-3)
    prof = echo_profiles(rx, tx, FS, F0, F1)
    aligned, lags = align_profiles(prof)
    mag = np.abs(aligned).mean(axis=0)
    assert mag[0] == pytest.approx(1.0, rel=1e-6)
    # echoes are found within one sample of where they were put
    for extra, g in [(140.0, 0.05), (560.5, 0.02)]:
        k = int(round(extra))
        win = mag[k - 6:k + 7]
        assert abs((k - 6 + np.argmax(win)) - extra) <= 1.0
        assert win.max() == pytest.approx(g, rel=0.15)
    r = range_axis(P, FS)
    assert r[140] == pytest.approx(140 * SPEED_OF_SOUND / (2 * FS))


def test_profile_gain_normalisation(tx):
    rx = delayed_echo_signal(tx, 10, [(300.0, 0.3)])
    prof = echo_profiles(rx, tx, FS, F0, F1)
    assert np.abs(prof).max(axis=1).mean() == pytest.approx(0.3, rel=0.02)


def test_alignment_tracks_dropped_samples(tx):
    rx = delayed_echo_signal(tx, 30, [(500.0, 1.0), (700.0, 0.05)])
    rx = np.concatenate([rx[:10 * P], rx[10 * P + 3:]])  # lose 3 samples (an input glitch)
    prof = echo_profiles(rx, tx, FS, F0, F1)
    aligned, lags = align_profiles(prof, track=True)
    assert set(np.unique(lags)) <= {497, 500}  # later content arrives 3 samples early
    mag = np.abs(aligned[15:]).mean(axis=0)
    assert abs(np.argmax(mag[150:250]) + 150 - 200) <= 1


def test_baseline_subtraction_reveals_new_reflector(tx):
    static = [(800.0, 1.0), (900.0, 0.08), (1300.0, 0.05)]
    empty = delayed_echo_signal(tx, 30, static, noise=1e-4)
    person = delayed_echo_signal(tx, 30, static + [(1050.0, 0.004)], noise=1e-4,
                                 rng=np.random.default_rng(1))
    base = baseline(align_profiles(echo_profiles(empty, tx, FS, F0, F1))[0])
    occ = align_profiles(echo_profiles(person, tx, FS, F0, F1))[0]
    diff = np.abs(subtract_baseline(occ, base)).mean(axis=0)
    k = int(np.argmax(diff[20:]) + 20)
    assert abs(k - 250) <= 1
    assert diff[k] > 10 * np.median(diff[20:])


def test_clutter_removal_highlights_motion(tx):
    n = 60
    frames = []
    for t in range(n):
        ech = [(600.0, 1.0), (750.0, 0.05), (900.0 + 0.8 * t, 0.01)]  # mover drifts outward
        frames.append(delayed_echo_signal(tx, 1, ech, rng=np.random.default_rng(t)))
    rx = np.concatenate(frames)
    aligned = align_profiles(echo_profiles(rx, tx, FS, F0, F1))[0]
    mti = np.abs(clutter_removal(aligned, alpha=0.1))[20:]
    static_bin, moving_bins = 150, slice(300 + 16, 300 + 48)
    assert mti[:, moving_bins].max() > 20 * mti[:, static_bin].max()


def test_timing_offset_formula():
    fs = 48000
    # tx frame 1000 presented at t=1.000 s, rx frame 5000 captured at t=1.050 s
    rows = np.array([[0, 1000, 1_000_000_000, 5000, 1_050_000_000]], dtype=float)
    # tx sample n leaves at 1.0 + (n-1000)/fs; captured at rx index m with
    # 1.05 + (m-5000)/fs = same time  ->  m - n = 5000 - 1000 - 0.05*fs
    assert timing_offset(rows, fs) == pytest.approx(4000 - 2400)

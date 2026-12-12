"""Small CNN that classifies a range-time feature window as empty / still / moving.

Exports:
  * Keras model (.keras) for retraining
  * TFLite (.tflite) for TFLite/LiteRT users
  * SPNN (.spnn), a tiny binary weight file read by the app's pure-Kotlin inference
    (dsp/CnnModel.kt). The app uses SPNN so on-device inference has no native ML runtime
    dependency and is unit-tested on the JVM against this file's numpy reference.

SPNN v1 layout, little-endian:
  b"SPNN", int32 version=1, int32 meta_len, meta (UTF-8 "key=value" lines), int32 n_layers,
  then per layer int32 type and:
    1 conv2d 3x3 'same': int32 kh, kw, in_c, out_c, relu; float32 W[kh,kw,in,out]; float32 b[out]
    2 maxpool: int32 pool                     (stride = pool, 'valid')
    3 global max pool
    4 dense: int32 in, out, act (0 none, 1 relu, 2 softmax); float32 W[in,out]; float32 b[out]
"""
from __future__ import annotations

import struct
from pathlib import Path

import numpy as np

from .features import FeatureConfig

CLASSES = ("empty", "still", "moving")


def build_model(cfg: FeatureConfig = FeatureConfig(), n_classes: int = 3):
    import keras
    from keras import layers
    inp = keras.Input((cfg.window, cfg.bins, 1), name="features")
    x = inp
    for ch in (8, 16, 32):
        x = layers.Conv2D(ch, 3, padding="same", activation="relu")(x)
        x = layers.MaxPooling2D(2)(x)
    x = layers.Conv2D(32, 3, padding="same", activation="relu")(x)
    x = layers.GlobalMaxPooling2D()(x)
    x = layers.Dropout(0.3)(x)
    out = layers.Dense(n_classes, activation="softmax", name="probs")(x)
    model = keras.Model(inp, out)
    model.compile(optimizer=keras.optimizers.Adam(1e-3),
                  loss="sparse_categorical_crossentropy", metrics=["accuracy"])
    return model


def export_tflite(model, path: Path) -> None:
    import tensorflow as tf
    try:
        conv = tf.lite.TFLiteConverter.from_keras_model(model)
        data = conv.convert()
    except Exception:  # Keras 3 fallback through a SavedModel
        import tempfile
        with tempfile.TemporaryDirectory() as d:
            model.export(d, format="tf_saved_model")
            data = tf.lite.TFLiteConverter.from_saved_model(d).convert()
    Path(path).write_bytes(data)


def _meta_text(meta: dict) -> bytes:
    lines = []
    for k, v in meta.items():
        if isinstance(v, (list, tuple)):
            v = ",".join(str(i) for i in v)
        lines.append(f"{k}={v}")
    return ("\n".join(lines) + "\n").encode("utf-8")


def export_spnn(model, path: Path, meta: dict) -> None:
    import keras
    out = bytearray(b"SPNN") + struct.pack("<i", 1)
    m = _meta_text(meta)
    out += struct.pack("<i", len(m)) + m
    body = bytearray()
    n = 0
    for layer in model.layers:
        if isinstance(layer, keras.layers.Conv2D):
            W, b = [np.asarray(w, dtype="<f4") for w in layer.get_weights()]
            kh, kw, ci, co = W.shape
            if layer.padding != "same" or tuple(layer.strides) != (1, 1):
                raise ValueError("only stride-1 'same' convolutions are supported")
            relu = 1 if layer.activation.__name__ == "relu" else 0
            body += struct.pack("<iiiiii", 1, kh, kw, ci, co, relu) + W.tobytes() + b.tobytes()
        elif isinstance(layer, keras.layers.MaxPooling2D):
            if layer.pool_size[0] != layer.pool_size[1] or layer.padding != "valid":
                raise ValueError("only square 'valid' max pooling is supported")
            body += struct.pack("<ii", 2, layer.pool_size[0])
        elif isinstance(layer, keras.layers.GlobalMaxPooling2D):
            body += struct.pack("<i", 3)
        elif isinstance(layer, keras.layers.Dense):
            W, b = [np.asarray(w, dtype="<f4") for w in layer.get_weights()]
            act = {"linear": 0, "relu": 1, "softmax": 2}[layer.activation.__name__]
            body += struct.pack("<iiii", 4, W.shape[0], W.shape[1], act) + W.tobytes() + b.tobytes()
        elif isinstance(layer, (keras.layers.InputLayer, keras.layers.Dropout)):
            continue
        else:
            raise ValueError(f"unsupported layer {layer.__class__.__name__}")
        n += 1
    out += struct.pack("<i", n) + body
    Path(path).write_bytes(bytes(out))


def load_spnn(path: Path) -> tuple[dict, list]:
    data = Path(path).read_bytes()
    assert data[:4] == b"SPNN"
    pos = 4
    (ver,) = struct.unpack_from("<i", data, pos); pos += 4
    assert ver == 1
    (ml,) = struct.unpack_from("<i", data, pos); pos += 4
    meta = dict(line.split("=", 1) for line in data[pos:pos + ml].decode().splitlines() if line)
    pos += ml
    (n,) = struct.unpack_from("<i", data, pos); pos += 4
    layers = []

    def floats(count):
        nonlocal pos
        a = np.frombuffer(data, dtype="<f4", count=count, offset=pos).astype(np.float32)
        pos += 4 * count
        return a

    for _ in range(n):
        (t,) = struct.unpack_from("<i", data, pos); pos += 4
        if t == 1:
            kh, kw, ci, co, relu = struct.unpack_from("<iiiii", data, pos); pos += 20
            W = floats(kh * kw * ci * co).reshape(kh, kw, ci, co)
            layers.append(("conv", W, floats(co), relu))
        elif t == 2:
            (p,) = struct.unpack_from("<i", data, pos); pos += 4
            layers.append(("maxpool", p))
        elif t == 3:
            layers.append(("gmax",))
        elif t == 4:
            ni, no, act = struct.unpack_from("<iii", data, pos); pos += 12
            W = floats(ni * no).reshape(ni, no)
            layers.append(("dense", W, floats(no), act))
        else:
            raise ValueError(f"bad layer type {t}")
    return meta, layers


def spnn_forward(layers: list, x: np.ndarray) -> np.ndarray:
    """Numpy reference forward pass for one input of shape (H, W) or (H, W, C)."""
    a = x.astype(np.float32)
    if a.ndim == 2:
        a = a[:, :, None]
    for L in layers:
        if L[0] == "conv":
            _, W, b, relu = L
            kh, kw, ci, co = W.shape
            H, Wd, _ = a.shape
            pad = np.pad(a, ((kh // 2, kh // 2), (kw // 2, kw // 2), (0, 0)))
            out = np.zeros((H, Wd, co), dtype=np.float32) + b
            for i in range(kh):
                for j in range(kw):
                    out += pad[i:i + H, j:j + Wd, :] @ W[i, j]
            a = np.maximum(out, 0) if relu else out
        elif L[0] == "maxpool":
            p = L[1]
            H, Wd, C = a.shape
            a = a[:H // p * p, :Wd // p * p].reshape(H // p, p, Wd // p, p, C).max(axis=(1, 3))
        elif L[0] == "gmax":
            a = a.max(axis=(0, 1))
        elif L[0] == "dense":
            _, W, b, act = L
            a = a @ W + b
            if act == 1:
                a = np.maximum(a, 0)
            elif act == 2:
                e = np.exp(a - a.max())
                a = e / e.sum()
    return a

"""The numpy motion reader: shapes, refusals and the scored-file check (no model or torch needed).

The port itself was checked against the trained torch module on the pod (relative error 8.3e-7)."""
import os
import sys
import tempfile

import numpy as np
import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
from eyes import motion_tokens as mt  # noqa: E402


def random_weights(seed=0, dim=mt.DIM):
    r = np.random.default_rng(seed)
    w, ff = mt.WIDTH, mt.FF
    g = lambda *s: (r.standard_normal(s) * 0.02).astype(np.float32)
    weights = {"input_norm.weight": np.ones(dim, np.float32), "input_norm.bias": np.zeros(dim, np.float32),
               "input_projection.weight": g(w, dim), "input_projection.bias": g(w),
               "time": g(mt.FRAMES, 1, w), "place": g(1, mt.PER_FRAME, w), "queries": g(mt.QUERIES, w),
               "output_norm.weight": np.ones(w, np.float32), "output_norm.bias": np.zeros(w, np.float32),
               "output_projection.weight": g(dim, w), "output_projection.bias": np.zeros(dim, np.float32),
               "classifier.weight": g(4, w), "classifier.bias": g(4)}
    for i in range(mt.LAYERS):
        p = "layers.%d." % i
        for n in ("norm1", "norm2", "norm3"):
            weights[p + n + ".weight"], weights[p + n + ".bias"] = np.ones(w, np.float32), np.zeros(w, np.float32)
        for a in ("self_attn", "multihead_attn"):
            weights[p + a + ".in_proj_weight"], weights[p + a + ".in_proj_bias"] = g(3 * w, w), g(3 * w)
            weights[p + a + ".out_proj.weight"], weights[p + a + ".out_proj.bias"] = g(w, w), g(w)
        weights[p + "linear1.weight"], weights[p + "linear1.bias"] = g(ff, w), g(ff)
        weights[p + "linear2.weight"], weights[p + "linear2.bias"] = g(w, ff), g(w)
    return weights


def test_reader_writes_eight_tokens_per_clip():
    reader = mt.MotionReader(random_weights())
    frames = np.random.default_rng(1).standard_normal((2, 4, 64, mt.DIM)).astype(np.float16)
    out = reader(frames)
    assert out.shape == (2, 8, mt.DIM) and out.dtype == np.float32 and np.isfinite(out).all()
    # each clip is read on its own
    assert np.allclose(reader(frames[:1]), out[:1], atol=1e-5)
    # fewer places than trained (a non-square crop's token grid) still reads
    assert reader(frames[:, :, :49]).shape == (2, 8, mt.DIM)


def test_reader_depends_on_frame_order():
    reader = mt.MotionReader(random_weights())
    frames = np.random.default_rng(2).standard_normal((1, 4, 64, mt.DIM)).astype(np.float32)
    assert not np.allclose(reader(frames), reader(frames[:, ::-1]))


def test_reader_refuses_wrong_shapes_and_weights():
    reader = mt.MotionReader(random_weights())
    with pytest.raises(ValueError):
        reader(np.zeros((1, 3, 64, mt.DIM), np.float32))
    with pytest.raises(ValueError):
        reader(np.zeros((1, 4, 65, mt.DIM), np.float32))
    bad = random_weights()
    del bad["queries"]
    with pytest.raises(ValueError):
        mt.MotionReader(bad)


def test_load_refuses_a_file_that_is_not_the_scored_one():
    with tempfile.NamedTemporaryFile(suffix=".safetensors") as f:
        f.write(b"not the reader")
        f.flush()
        with pytest.raises(ValueError, match="not the scored one"):
            mt.MotionReader.load(f.name)


def test_square_crop_takes_the_centre():
    x = np.arange(4 * 6 * 3, dtype=np.uint8).reshape(4, 6, 3)
    c = mt.square_crop(x)
    assert c.shape == (4, 4, 3) and (c == x[:, 1:5]).all()

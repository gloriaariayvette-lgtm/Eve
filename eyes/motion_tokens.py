"""Motion tokens for his eyes (V2, scored on the RunPod Nov 30; PREREG-POD-VISION-1, all five bars passed).

What it is: a small reader (8 queries, 512 wide, 2 pre-norm decoder layers, about 12.4 M parameters) that looks at
his own native frame tokens for the last four frames, each with a learned time embedding, and writes 8 extra
"motion" tokens in his embedding space. They go into his turn as one more image group after the frames:
``... 00:01 <|image>frame 4<image|> Motion: <|image>8 motion tokens<image|>``. His mind is frozen and unchanged;
his frames enter exactly as they do today.

Scored result (synthetic moving-shape clips, scored once against bars written first):
  final 256 clips   .969 with motion tokens, .715 his frames alone, .8125 the order-shuffled sham
  reversed in time  .953
  new shapes        .746 vs .684 (discs and triangles on noise, never trained on)
  stills colours    1.00 vs 1.00 (motion tokens do not hurt a still question)

This file is the reader in one implementation that runs on two array libraries: numpy (CPU; used by the tests
and to check the port against the trained torch module) and mlx (the Studio's native runtime). The torch module
it was trained as is ``TorchMotionAdapter`` below, byte for byte the scored architecture.

Nothing here downloads, starts a service or changes his runtime. ``ops/patches/native-video-motion-tokens.patch``
is the written (not applied) change to his video service that would use it, opt-in per question.
"""
import hashlib
import math

import numpy as np

# The scored checkpoint (results/V2/hybrid-best.safetensors on the pod, fp32, 49,581,536 bytes).
SCORED_SHA256 = "48476652c29714c51c0b1a0582d48877ea5466c7a504e3fdbcaf1aaacb2e2006"
FRAMES = 4            # the reader was trained on four frames, about two seconds apart end to end (2 fps)
PER_FRAME = 64        # native tokens per frame it was trained on: a square frame at 70 soft tokens gives 8 x 8
WIDTH, HEADS, QUERIES, LAYERS, DIM, FF = 512, 8, 8, 2, 3840, 2048
EPS = 1e-5            # torch's LayerNorm default, which every norm in the trained module used
LABEL = " Motion: "  # the text before the motion group, exactly as trained


def sha256_file(path):
    d = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(8 << 20), b""):
            d.update(block)
    return d.hexdigest()


class _Numpy:
    """The few array operations the reader needs, on numpy (float32)."""

    name = "numpy"

    def __init__(self):
        self._erf = np.vectorize(math.erf, otypes=[np.float32])

    def array(self, x):
        return np.asarray(x, dtype=np.float32)

    def softmax(self, x):
        x = x - x.max(-1, keepdims=True)
        e = np.exp(x)
        return e / e.sum(-1, keepdims=True)

    def gelu(self, x):  # exact (erf) GELU, torch's 'gelu'
        return 0.5 * x * (1.0 + self._erf(x / np.float32(math.sqrt(2.0))))

    def rsqrt(self, x):
        return 1.0 / np.sqrt(x)

    def transpose(self, x, axes):
        return np.transpose(x, axes)

    def reshape(self, x, shape):
        return np.reshape(x, shape)

    def broadcast(self, x, shape):
        return np.broadcast_to(x, shape)


class _MLX:
    """The same operations on mlx (the Studio). Imported only when asked for."""

    name = "mlx"

    def __init__(self):
        import mlx.core as mx
        self.mx = mx

    def array(self, x):
        return self.mx.array(np.asarray(x, dtype=np.float32))

    def softmax(self, x):
        return self.mx.softmax(x, axis=-1)

    def gelu(self, x):
        return 0.5 * x * (1.0 + self.mx.erf(x / math.sqrt(2.0)))

    def rsqrt(self, x):
        return self.mx.rsqrt(x)

    def transpose(self, x, axes):
        return self.mx.transpose(x, axes)

    def reshape(self, x, shape):
        return self.mx.reshape(x, shape)

    def broadcast(self, x, shape):
        return self.mx.broadcast_to(x, shape)


def backend(name="numpy"):
    if name == "numpy":
        return _Numpy()
    if name == "mlx":
        return _MLX()
    raise ValueError("backend must be numpy or mlx")


class MotionReader:
    """The trained reader, as plain arrays. ``weights`` maps the torch state-dict names to arrays."""

    def __init__(self, weights, xp=None):
        self.xp = xp or backend("numpy")
        need = {"input_norm.weight", "input_norm.bias", "input_projection.weight", "input_projection.bias", "time",
                "place", "queries", "output_norm.weight", "output_norm.bias", "output_projection.weight",
                "output_projection.bias"}
        missing = sorted(need - set(weights))
        if missing:
            raise ValueError("not the motion reader's weights; missing " + ", ".join(missing))
        self.w = {k: self.xp.array(v) for k, v in weights.items() if not k.startswith("classifier.")}
        if tuple(self.w["place"].shape) != (1, PER_FRAME, WIDTH) or tuple(self.w["time"].shape) != (FRAMES, 1, WIDTH):
            raise ValueError("unexpected time or place shape")

    @classmethod
    def load(cls, path, xp=None, expected_sha256=SCORED_SHA256):
        if expected_sha256 is not None and sha256_file(path) != expected_sha256:
            raise ValueError("motion reader checkpoint is not the scored one (sha256 differs)")
        from safetensors.numpy import load_file
        return cls(load_file(str(path)), xp)

    # --- pieces, each the torch module's own maths ---
    def _norm(self, x, name):
        mean = x.mean(-1, keepdims=True)
        var = ((x - mean) ** 2).mean(-1, keepdims=True)
        return (x - mean) * self.xp.rsqrt(var + EPS) * self.w[name + ".weight"] + self.w[name + ".bias"]

    def _linear(self, x, name):
        return x @ self.xp.transpose(self.w[name + ".weight"], (1, 0)) + self.w[name + ".bias"]

    def _attention(self, x, memory, name):
        xp, w = self.xp, self.w
        wi, bi = w[name + ".in_proj_weight"], w[name + ".in_proj_bias"]
        q = x @ xp.transpose(wi[:WIDTH], (1, 0)) + bi[:WIDTH]
        k = memory @ xp.transpose(wi[WIDTH:2 * WIDTH], (1, 0)) + bi[WIDTH:2 * WIDTH]
        v = memory @ xp.transpose(wi[2 * WIDTH:], (1, 0)) + bi[2 * WIDTH:]
        b, lq, lk, hd = x.shape[0], x.shape[1], memory.shape[1], WIDTH // HEADS
        q = xp.transpose(xp.reshape(q, (b, lq, HEADS, hd)), (0, 2, 1, 3))
        k = xp.transpose(xp.reshape(k, (b, lk, HEADS, hd)), (0, 2, 3, 1))
        v = xp.transpose(xp.reshape(v, (b, lk, HEADS, hd)), (0, 2, 1, 3))
        a = xp.softmax((q @ k) * (1.0 / math.sqrt(hd)))
        o = xp.reshape(xp.transpose(a @ v, (0, 2, 1, 3)), (b, lq, WIDTH))
        return o @ xp.transpose(w[name + ".out_proj.weight"], (1, 0)) + w[name + ".out_proj.bias"]

    def _layer(self, q, memory, i):
        p = "layers.%d." % i
        h = self._norm(q, p + "norm1")
        q = q + self._attention(h, h, p + "self_attn")
        q = q + self._attention(self._norm(q, p + "norm2"), memory, p + "multihead_attn")
        h = self._linear(self.xp.gelu(self._linear(self._norm(q, p + "norm3"), p + "linear1")), p + "linear2")
        return q + h

    def __call__(self, frames):
        """``frames``: [B, 4, 64, 3840] native frame tokens (any float dtype). Returns [B, 8, 3840] float32."""
        xp, w = self.xp, self.w
        if xp.name == "numpy":
            n = np.asarray(frames, dtype=np.float32)
        else:
            n = frames if isinstance(frames, xp.mx.array) else xp.mx.array(np.asarray(frames, dtype=np.float32))
            n = n.astype(xp.mx.float32)
        b, t, p, d = n.shape
        if t != FRAMES or p > PER_FRAME or d != DIM:
            raise ValueError("expected [batch, 4, <=64, 3840] native frame tokens")
        m = self._linear(self._norm(n, "input_norm"), "input_projection") + w["time"][:t] + w["place"][:, :p]
        m = xp.reshape(m, (b, t * p, WIDTH))
        q = xp.broadcast(w["queries"][None], (b, QUERIES, WIDTH))
        for i in range(LAYERS):
            q = self._layer(q, m, i)
        return self._linear(self._norm(q, "output_norm"), "output_projection")


def square_crop(rgb):
    """The centre square of a frame. The reader was trained on square frames (64 native tokens each); a camera
    frame of another shape is cropped to its centre square and encoded once more at 70 soft tokens for the motion
    reader only. What his mind sees of the frame does not change."""
    x = np.asarray(rgb)
    h, w = x.shape[:2]
    s = min(h, w)
    top, left = (h - s) // 2, (w - s) // 2
    return np.ascontiguousarray(x[top:top + s, left:left + s])


def TorchMotionAdapter():
    """The trained module exactly as scored (src/vision_runs.py MotionAdapter on the pod). Needs torch."""
    import torch
    import torch.nn as nn

    class MotionAdapter(nn.Module):
        def __init__(self, dim=DIM, width=WIDTH, frames=FRAMES, per_frame=PER_FRAME, queries=QUERIES, layers=LAYERS):
            super().__init__()
            self.input_norm = nn.LayerNorm(dim); self.input_projection = nn.Linear(dim, width)
            self.time = nn.Parameter(torch.randn(frames, 1, width) * .02)
            self.place = nn.Parameter(torch.randn(1, per_frame, width) * .02)
            self.queries = nn.Parameter(torch.randn(queries, width) * .02)
            self.layers = nn.ModuleList([nn.TransformerDecoderLayer(width, 8, 2048, dropout=0., activation='gelu',
                                         batch_first=True, norm_first=True) for _ in range(layers)])
            self.output_norm = nn.LayerNorm(width); self.output_projection = nn.Linear(width, dim)
            self.classifier = nn.Linear(width, 4)
            nn.init.zeros_(self.output_projection.bias)

        def forward(self, n):  # n: [B, frames, per_frame, dim]
            B, T, P, D = n.shape
            m = (self.input_projection(self.input_norm(n.float())) + self.time[:T] + self.place[:, :P]).reshape(B, T * P, -1)
            q = self.queries[None].expand(B, -1, -1)
            for layer in self.layers:
                q = layer(q, m)
            q = self.output_norm(q)
            return self.output_projection(q), self.classifier(q.mean(1))

    return MotionAdapter()

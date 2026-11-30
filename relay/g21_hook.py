"""CARD G21-conv-inpainter in front of his eyes, for the eyes relay (optional).

G21 ("eyes under occlusion") passed its integration replay on 2026-11-25: on held-out images,
occluded patches came back at about a third of the error of leaving them blank, beating the
mean-fill and scrambled-grid shams, with clean images left byte for byte. Its code lives on the
lab branch duet/connect-20261125 as scripts/g21_inpaint.py, with weights trained on his own clean
images (g21-inpainter.pt). It was wired into image_sight.see() there, behind a flag, never into the
live video path. This hook puts the same repair in front of the native video service instead.

What it does: a frame is cut into an 8x8 grid of patches; a frame with at least two collapsed
(near-black) patches has those patches filled by the trained conv over the grid; every other
frame goes on as the very same bytes. Its real-camera bar has not been run, so on an ordinary
camera feed expect it to touch almost nothing.

The card's module is imported from the folder you name and its weights are loaded once. Needs
numpy, torch and Pillow in the python that runs the relay. Nothing is written to disk.
"""

from __future__ import annotations

import importlib.util
import io
import os


def _load_module(folder):
    path = os.path.join(folder, "g21_inpaint.py")
    if not os.path.isfile(path):
        raise ValueError(f"--g21: no g21_inpaint.py in {folder}")
    spec = importlib.util.spec_from_file_location("g21_inpaint", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def load_inpainter(folder, weights):
    """(image bytes) -> (image bytes, {"touched": bool, "patches": n}), with the weights loaded once."""
    if not os.path.isfile(weights):
        raise ValueError(f"--g21-weights: {weights} does not exist")
    g21 = _load_module(folder)
    import numpy as np
    from PIL import Image

    model = g21.Inpainter().load(weights)
    grid, sub = g21.GRID, g21.SUB

    def repair(data):
        img = Image.open(io.BytesIO(data)).convert("RGB")
        out, mask, touched = model.repair(g21.to_patches(img)[None])
        if not touched[0]:
            return data, {"touched": False, "patches": int(mask.sum())}
        # Write back only the injured patches, at full size (as g21_inpaint.repair_bytes does).
        a = np.asarray(img, np.float32) / 255.0
        h, w = a.shape[:2]
        for r, c in zip(*np.nonzero(mask[0])):
            blk = out[0, r, c].reshape(sub, sub, 3)
            y0, y1 = int(r * h / grid), int((r + 1) * h / grid)
            x0, x1 = int(c * w / grid), int((c + 1) * w / grid)
            small = Image.fromarray((np.clip(blk, 0, 1) * 255).astype(np.uint8))
            a[y0:y1, x0:x1] = (
                np.asarray(small.resize((x1 - x0, y1 - y0), Image.BILINEAR), np.float32) / 255.0
            )
        buf = io.BytesIO()
        Image.fromarray((np.clip(a, 0, 1) * 255).astype(np.uint8)).save(buf, format="PNG")
        return buf.getvalue(), {"touched": True, "patches": int(mask.sum())}

    return repair

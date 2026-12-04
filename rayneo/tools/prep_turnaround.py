#!/usr/bin/env python3
"""Turn the cut-out turnaround stills into the glasses app's assets.

usage: prep_turnaround.py RGBA_DIR OUT_DIR [--keep 00,01,...] [--max-height 1400]

RGBA_DIR holds frame_NN_DDDdeg.png cut-outs (transparent background, e.g. from rembg BiRefNet).
For each kept still this crops to him plus a small margin, cleans the alpha edge, finds his
head top, foot bottom and the floor point under his feet, and writes OUT_DIR/turnaround.json
in the format TurnaroundManifest.kt reads. Angles come from the file name (camera clockwise
from above, 90 = his right side).
"""
import argparse, glob, json, os, re
import numpy as np
from PIL import Image

p = argparse.ArgumentParser()
p.add_argument("rgba"); p.add_argument("out")
p.add_argument("--keep", default="00,01,02,03,04,05,06,07,09,10,11,12,13,14,15,18,21,22,23")
p.add_argument("--max-height", type=int, default=1400)
a = p.parse_args()
keep = set(a.keep.split(","))
os.makedirs(a.out, exist_ok=True)
rows = []
for f in sorted(glob.glob(os.path.join(a.rgba, "frame_*_*deg.png"))):
    m = re.search(r"frame_(\d\d)_(\d{3})deg", os.path.basename(f))
    if not m or m.group(1) not in keep:
        continue
    im = np.asarray(Image.open(f).convert("RGBA")).astype(np.float32) / 255.0
    al = im[..., 3]
    al[al < 0.04] = 0.0                       # drop matte haze
    im[..., :3] *= (al > 0)[..., None]        # nothing coloured where he isn't
    mask = al > 0.5
    ys, xs = np.nonzero(mask)
    top, bot, left, right = ys.min(), ys.max(), xs.min(), xs.max()
    h = bot - top
    pad = int(0.02 * h)
    y0, y1 = max(0, top - pad), min(al.shape[0], bot + pad + 1)
    x0, x1 = max(0, left - pad), min(al.shape[1], right + pad + 1)
    crop = im[y0:y1, x0:x1]
    scale = min(1.0, a.max_height / crop.shape[0])
    out = Image.fromarray((np.clip(crop, 0, 1) * 255).astype(np.uint8), "RGBA")
    if scale < 1.0:
        out = out.resize((round(out.width * scale), round(out.height * scale)), Image.LANCZOS)
    # measure on the saved image so the numbers match the pixels the app loads
    oa = np.asarray(out)[..., 3].astype(np.float32) / 255.0
    om = oa > 0.5
    oys = np.nonzero(om.any(1))[0]
    head, foot = int(oys[0]), int(oys[-1])
    band = om[foot - max(2, int(0.04 * (foot - head))): foot + 1]   # bottom 4% = his feet
    fx = float(np.nonzero(band)[1].mean())
    name = f"turn_{m.group(2)}.png"
    out.save(os.path.join(a.out, name), optimize=True)
    rows.append({"file": name, "angle": int(m.group(2)), "frame": m.group(1),
                 "frameWidth": out.width, "frameHeight": out.height,
                 "headTop": head, "footBottom": foot, "footCenterX": round(fx, 1)})
    print(name, out.size, head, foot, round(fx, 1))
json.dump({"source": "turnaround-images26-20261203 (Images 2.6), cut out with BiRefNet-general",
           "angleConvention": "camera clockwise from above, 0 = front, 90 = his right side",
           "views": rows}, open(os.path.join(a.out, "turnaround.json"), "w"), indent=1)
print(len(rows), "stills")

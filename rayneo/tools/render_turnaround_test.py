#!/usr/bin/env python3
"""Desktop check of the glasses figure: renders him the way TurnaroundRenderer draws him.

usage: render_turnaround_test.py ASSET_DIR OUT_DIR [--angles 0,90,180,270] [--strip]

Uses the same pick-two-stills-and-cross-fade rule as TurnaroundBlend.kt (ported line for line
below), the same 1.8 m scaling and floor point, and a level camera 2.5 m away at eye height.
Shows him over a dim room grey; on the glasses the grey is your real room.
"""
import argparse, json, math, os
import numpy as np
from PIL import Image, ImageDraw

FADE_SHARE = 0.3
HEIGHT_M = 1.8


def norm(d): return ((d % 360.0) + 360.0) % 360.0
def smoothstep(e0, e1, x):
    t = min(1.0, max(0.0, (x - e0) / (e1 - e0))); return t * t * (3 - 2 * t)


def pick(views, bearing):          # == TurnaroundBlend.pick
    th = norm(-bearing)
    a = len(views) - 1
    for i, v in enumerate(views):
        if v["angle"] <= th: a = i
    b = (a + 1) % len(views)
    span = norm(views[b]["angle"] - views[a]["angle"]) or 360.0
    t = min(1.0, max(0.0, norm(th - views[a]["angle"]) / span))
    edge = (1 - FADE_SHARE) / 2
    return a, b, smoothstep(edge, 1 - edge, t)


def render(views, imgs, angle, W=600, H=900, dist=2.5, eye=1.6, f=None):
    f = f or H / (2 * math.tan(math.radians(25)))       # 50 degree tall view
    pxm = f / dist                                      # pixels per metre at his distance
    floor_y = H * 0.5 + (eye - 0.9) * pxm * 0           # level camera, lens shifted to frame him
    cy_floor = H - 0.04 * H                             # floor point near the bottom
    acc = np.zeros((H, W, 3), np.float32); acc_a = np.zeros((H, W), np.float32)
    a, b, w = pick(views, -angle)                      # viewer at turnaround angle = bearing -angle
    for idx, wt in ((a, 1 - w), (b, w)):
        if wt < 0.002: continue
        v = views[idx]; im = imgs[idx]
        mpp = HEIGHT_M / (v["footBottom"] - v["headTop"])
        sw, sh = v["frameWidth"] * mpp * pxm, v["frameHeight"] * mpp * pxm
        cx = W / 2 + (v["frameWidth"] * .5 - v["footCenterX"]) * mpp * pxm
        cyq = cy_floor - (v["footBottom"] - v["frameHeight"] * .5) * mpp * pxm
        x0, y0 = int(round(cx - sw / 2)), int(round(cyq - sh / 2))
        r = im.resize((max(1, int(round(sw))), max(1, int(round(sh)))), Image.LANCZOS)
        arr = np.asarray(r).astype(np.float32) / 255.0
        pm = arr[..., :3] * arr[..., 3:]
        ys0, xs0 = max(0, y0), max(0, x0); ys1, xs1 = min(H, y0 + r.height), min(W, x0 + r.width)
        acc[ys0:ys1, xs0:xs1] += wt * pm[ys0 - y0:ys1 - y0, xs0 - x0:xs1 - x0]
        acc_a[ys0:ys1, xs0:xs1] += wt * arr[ys0 - y0:ys1 - y0, xs0 - x0:xs1 - x0, 3]
    bg = np.full((H, W, 3), 0.22, np.float32)
    out = acc + (1 - np.clip(acc_a, 0, 1))[..., None] * bg
    return Image.fromarray((np.clip(out, 0, 1) * 255).astype(np.uint8)), (views[a]["angle"], views[b]["angle"], w), acc_a


p = argparse.ArgumentParser()
p.add_argument("assets"); p.add_argument("out")
p.add_argument("--angles", default="0,90,180,270")
p.add_argument("--strip", action="store_true")
a = p.parse_args()
os.makedirs(a.out, exist_ok=True)
views = sorted(json.load(open(os.path.join(a.assets, "turnaround.json")))["views"], key=lambda v: v["angle"])
imgs = [Image.open(os.path.join(a.assets, v["file"])).convert("RGBA") for v in views]
report = []
tiles = []
for ang in [float(x) for x in a.angles.split(",")]:
    im, (sa, sb, w), al = render(views, imgs, ang)
    ys = np.nonzero((al > 0.5).any(1))[0]
    ghost = float(((al > 0.15) & (al < 0.85)).mean())   # half-see-through pixels = double image
    report.append({"viewer_angle": ang, "still_a": sa, "still_b": sb, "weight_b": round(w, 3),
                   "height_px": int(ys[-1] - ys[0]) if len(ys) else 0, "foot_row": int(ys[-1]) if len(ys) else 0,
                   "ghost_frac": round(ghost, 4)})
    lab = ImageDraw.Draw(im)
    lab.text((10, 10), f"{ang:g} deg  ({sa}->{sb}, {w:.2f})", fill=(255, 255, 255))
    im.save(os.path.join(a.out, f"view_{int(ang):03d}.jpg"), quality=92)
    tiles.append(im)
sheet = Image.new("RGB", (len(tiles) * 300, 450))
for i, t in enumerate(tiles): sheet.paste(t.resize((300, 450), Image.LANCZOS), (i * 300, 0))
sheet.save(os.path.join(a.out, "sheet.jpg"), quality=90)
if a.strip:
    st = [render(views, imgs, float(d))[0].resize((150, 225), Image.LANCZOS) for d in range(0, 360, 10)]
    S = Image.new("RGB", (12 * 150, 3 * 225))
    for i, t in enumerate(st): S.paste(t, ((i % 12) * 150, (i // 12) * 225))
    S.save(os.path.join(a.out, "strip_every_10deg.jpg"), quality=88)
json.dump(report, open(os.path.join(a.out, "report.json"), "w"), indent=1)
for r in report: print(r)

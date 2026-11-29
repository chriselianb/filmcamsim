"""Reference (numpy) port of FilmSim.kt — renders a contact sheet of every preset."""
import json, sys
import numpy as np
from PIL import Image, ImageDraw, ImageFont
import skimage.data as data

DEF = dict(exposure=0.0, wb=[1, 1, 1], matrix=[1, 0, 0, 0, 1, 0, 0, 0, 1], knee=0.8,
           gamma=[1, 1, 1], pivot=0.45, shadowContrast=1.0, highlightContrast=1.0,
           black=0.0, white=1.0, saturation=1.0, satRolloff=0.3,
           bandSat=[1] * 6, bandHue=[0] * 6, shadowTint=[0, 0, 0], highlightTint=[0, 0, 0],
           mono=False, monoWeights=[0.299, 0.587, 0.114], grain=0.0, vignette=0.0)

def s2l(x): return np.where(x <= 0.04045, x / 12.92, ((x + 0.055) / 1.055) ** 2.4)
def l2s(x): return np.where(x <= 0.0031308, x * 12.92, 1.055 * np.power(np.maximum(x, 0), 1 / 2.4) - 0.055)

def process(c, p):
    p = {**DEF, **p}
    lin = s2l(c) * (2 ** p['exposure']) * np.array(p['wb'])
    M = np.array(p['matrix']).reshape(3, 3)
    lin = np.maximum(lin @ M.T, 0)
    k = p['knee']
    if k >= 1: lin = np.minimum(lin, 1)
    else: lin = np.where(lin > k, k + (1 - k) * (1 - np.exp(-(lin - k) / (1 - k))), lin)
    d = np.clip(l2s(lin), 0, 1) ** np.array(p['gamma'])
    pv, cs, ch = p['pivot'], p['shadowContrast'], p['highlightContrast']
    d = np.where(d < pv, pv * (d / pv) ** cs, 1 - (1 - pv) * ((1 - d) / (1 - pv)) ** ch)
    d = p['black'] + (p['white'] - p['black']) * d
    if p['mono']:
        w = np.array(p['monoWeights']); w = w / w.sum()
        Y = (d @ w)[..., None]; d = np.repeat(Y, 3, -1)
    else:
        r, g, b = d[..., 0], d[..., 1], d[..., 2]
        mx, mn = d.max(-1), d.min(-1); dl = mx - mn + 1e-9
        h = np.where(mx == r, ((g - b) / dl) % 6, np.where(mx == g, (b - r) / dl + 2, (r - g) / dl + 4)) * 60
        h = np.where(mx - mn < 1e-6, 0, h)
        f = h / 60; i0 = np.floor(f).astype(int) % 6; i1 = (i0 + 1) % 6; t = f - np.floor(f)
        bs, bh = np.array(p['bandSat']), np.array(p['bandHue'])
        sat = bs[i0] * (1 - t) + bs[i1] * t
        hue = np.radians(bh[i0] * (1 - t) + bh[i1] * t)
        mean = d.mean(-1, keepdims=True); v = d - mean
        kx = np.stack([v[..., 2] - v[..., 1], v[..., 0] - v[..., 2], v[..., 1] - v[..., 0]], -1) / np.sqrt(3)
        v = v * np.cos(hue)[..., None] + kx * np.sin(hue)[..., None]
        d = mean + v
        Y = (d @ np.array([0.2126, 0.7152, 0.0722]))[..., None]
        ro = p['satRolloff'] * np.clip((Y - 0.75) / 0.25, 0, 1) ** 2
        d = Y + (d - Y) * (p['saturation'] * sat)[..., None] * (1 - ro)
    Y = (d @ np.array([0.2126, 0.7152, 0.0722]))[..., None]
    d = d + np.array(p['shadowTint']) * (1 - Y) ** 2 + np.array(p['highlightTint']) * Y ** 2
    return np.clip(d, 0, 1)

def finish(img, p, rng):
    p = {**DEF, **p}
    h, w, _ = img.shape
    if p['vignette'] > 0:
        yy, xx = np.mgrid[0:h, 0:w]
        px = (xx + 0.5) / w * 2 - 1; py = (yy + 0.5) / h * 2 - 1
        r = np.sqrt(px * px + py * py) / np.sqrt(2)
        t = np.clip((r - 0.3) / 0.7, 0, 1); sm = t * t * (3 - 2 * t)
        img = img * (1 - p['vignette'] * sm)[..., None]
    if p['grain'] > 0:
        Y = img @ np.array([0.2126, 0.7152, 0.0722])
        n = rng.random((h, w)) * 2 - 1
        img = img + (n * p['grain'] * 0.12 * (0.25 + 3 * Y * (1 - Y)))[..., None]
    return np.clip(img, 0, 1)

sims = json.load(open(sys.argv[1]))
srcs = [data.astronaut(), data.coffee(), data.rocket()]
srcs = [np.asarray(Image.fromarray(s).resize((300, int(300 * s.shape[0] / s.shape[1])))) / 255.0 for s in srcs]
rng = np.random.default_rng(1)
cols = ["Original"] + [s['name'] for s in sims]
th = max(s.shape[0] for s in srcs)
W, H = 300 * 3 + 40, th + 30
sheet = Image.new("RGB", (W * 2, H * ((len(cols) + 1) // 2)), (20, 20, 20))
dr = ImageDraw.Draw(sheet)
for k, name in enumerate(cols):
    ox, oy = (k % 2) * W, (k // 2) * H
    dr.text((ox + 10, oy + 8), name + ("" if k == 0 else "  —  " + sims[k - 1]['camera']), fill=(240, 240, 240))
    for j, s in enumerate(srcs):
        out = s if k == 0 else finish(process(s, sims[k - 1]), sims[k - 1], rng)
        sheet.paste(Image.fromarray((out * 255).astype(np.uint8)), (ox + 10 + j * 305, oy + 26))
sheet.save(sys.argv[2], quality=90)
print("ok", sheet.size)

"""Rig built from the standing photo: the master upper body, head and arms."""
from __future__ import annotations

import cv2
import numpy as np
from rig import Part, Rig, capsule_mask, drop_specks, half_plane, mask_from_poly, unpremult, warp

PAD = 240


def _p(pt):
    return (pt[0] + PAD, pt[1] + PAD)


def _poly(pts):
    return [[x + PAD, y + PAD] for x, y in pts]


def skin_mask(rgb_u8: np.ndarray) -> np.ndarray:
    ycc = cv2.cvtColor(rgb_u8, cv2.COLOR_RGB2YCrCb)
    m = ((ycc[..., 1] > 133) & (ycc[..., 1] < 182) & (ycc[..., 2] > 78) & (ycc[..., 2] < 132)
         & (ycc[..., 0] > 55)).astype(np.uint8)
    m = cv2.morphologyEx(m, cv2.MORPH_CLOSE, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (7, 7)))
    m = cv2.morphologyEx(m, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (3, 3)))
    return m.astype(np.float32)


def texture_fill(img: np.ndarray, region: np.ndarray, sample_rect, noise: bool = False) -> np.ndarray:
    """Fill ``region`` with fabric texture from ``sample_rect`` blended in with Poisson cloning.

    noise=True makes an even fabric grain with the sample's colour and graininess instead of
    tiling the sample (tiling busy areas such as straps or mesh makes visible patterns)."""
    sel = region > 0.5
    if not sel.any():
        return img
    ys, xs = np.where(sel)
    m = 12
    y0, y1 = max(ys.min() - m, 0), min(ys.max() + m + 1, img.shape[0])
    x0, x1 = max(xs.min() - m, 0), min(xs.max() + m + 1, img.shape[1])
    rgba = unpremult(img[y0:y1, x0:x1])
    rgb = (rgba[..., :3] * 255).astype(np.uint8)
    known = rgba[..., 3] > 0.85
    # give unknown (background) pixels a plausible colour so the Poisson border is clean
    rgb = cv2.inpaint(rgb, (~known).astype(np.uint8) * 255, 5, cv2.INPAINT_TELEA)
    sx0, sy0, sx1, sy1 = [v + PAD for v in sample_rect]
    patch = (unpremult(img[sy0:sy1, sx0:sx1])[..., :3] * 255).astype(np.uint8)
    if noise:
        px = patch.reshape(-1, 3).astype(np.float32)
        med = np.median(px, 0)
        mad = np.median(np.abs(px - med), 0) * 1.4826
        rng = np.random.default_rng(7)
        grain = rng.normal(0, 1, (y1 - y0, x1 - x0, 1)).astype(np.float32)
        grain = cv2.GaussianBlur(grain, (0, 0), 1.1)[..., None] * 2.2
        tex = np.clip(med + grain * np.maximum(mad, 2) * 0.7, 0, 255).astype(np.uint8)
    else:
        tile = np.concatenate([patch, patch[::-1]], 0)
        tile = np.concatenate([tile, tile[:, ::-1]], 1)
        reps = (int(np.ceil((y1 - y0) / tile.shape[0])) + 1, int(np.ceil((x1 - x0) / tile.shape[1])) + 1, 1)
        tex = np.tile(tile, reps)[: y1 - y0, : x1 - x0]
    mask = (sel[y0:y1, x0:x1]).astype(np.uint8) * 255
    mask[:2], mask[-2:], mask[:, :2], mask[:, -2:] = 0, 0, 0, 0
    bx, by, bw, bh = cv2.boundingRect(mask)
    center = (bx + bw // 2, by + bh // 2)
    out_rgb = cv2.seamlessClone(np.ascontiguousarray(tex), np.ascontiguousarray(rgb), mask, center, cv2.NORMAL_CLONE)
    out = img.copy()
    sub = out[y0:y1, x0:x1]
    r = region[y0:y1, x0:x1][..., None]
    filled = np.concatenate([out_rgb.astype(np.float32) / 255, np.ones_like(r)], 2)
    sub[:] = filled * r + sub * (1 - r)
    return out


class StandingRig:
    def __init__(self, fg: np.ndarray, rgb_u8: np.ndarray, cfg: dict):
        """fg: premultiplied RGBA cut-out of the standing photo; rgb_u8: the photo itself."""
        c = cfg
        self.cfg = c
        img = cv2.copyMakeBorder(fg, PAD, PAD, PAD, PAD, cv2.BORDER_CONSTANT, value=0)
        rgb = cv2.copyMakeBorder(rgb_u8, PAD, PAD, PAD, PAD, cv2.BORDER_CONSTANT, value=0)
        self.img = img
        h, w = img.shape[:2]
        self.size = (w, h)
        shape = img.shape

        hand = mask_from_poly(shape, _poly(c["hand_r_box"]), 0) * skin_mask(rgb)
        hand = cv2.GaussianBlur(hand, (0, 0), 0.7)
        sleeve = mask_from_poly(shape, _poly(c["arm_r"]), 0.8)
        arm_r = np.clip(np.maximum(sleeve, hand), 0, 1)
        arm_l = mask_from_poly(shape, _poly(c["arm_l"]), 0.8)
        self.sh_r, self.el_r = _p(c["shoulder_r"]), _p(c["elbow_r"])
        self.wr_r, self.tip_r = _p(c["wrist_r"]), _p(c["hand_r_tip"])
        self.sh_l = _p(c["shoulder_l"])

        # --- body without arms; fill what the right arm used to cover
        base = img * (1 - arm_r)[..., None]
        for f in c["fill"]:
            region = mask_from_poly(shape, _poly(f["poly"]), 0) * (arm_r > 0.05)
            region = cv2.GaussianBlur(region, (0, 0), 0.8)
            base = texture_fill(base, region, f["sample"], f.get("noise", False))
        self.full = img
        base = drop_specks(base, 600)
        self.base_keep_l = base
        self.base_no_l = base * (1 - arm_l)[..., None]

        # --- right arm, split at the elbow
        el, sh = np.array(self.el_r), np.array(self.sh_r)
        d = np.array(self.wr_r) - el
        d_up = el - sh
        n = d / np.linalg.norm(d) + d_up / np.linalg.norm(d_up)
        below = half_plane(shape, el, n, 1.5)
        joint = capsule_mask(shape, [el], [46], 1.0)
        arm_px = img * arm_r[..., None]
        self.upper_r = arm_px * np.clip(1 - below + joint, 0, 1)[..., None]
        self.fore_r = arm_px * below[..., None]

        # --- left arm: the right arm mirrored and a little narrower (the body is turned)
        sq = c.get("left_arm_squash", 1.0)
        F = (np.array([[1, 0, self.sh_l[0]], [0, 1, self.sh_l[1]], [0, 0, 1]])
             @ np.diag([-sq, 1, 1])
             @ np.array([[1, 0, -self.sh_r[0]], [0, 1, -self.sh_r[1]], [0, 0, 1]]))
        self.mirror = F
        self.upper_l = warp(self.upper_r, F, self.size)
        self.fore_l = warp(self.fore_r, F, self.size)
        self.el_l = tuple((F @ [*self.el_r, 1])[:2])
        self.wr_l = tuple((F @ [*self.wr_r, 1])[:2])
        self.tip_l = tuple((F @ [*self.tip_r, 1])[:2])

    def rig(self, left_arm: bool) -> Rig:
        r = Rig(self.size)
        r.add(Part("body", self.base_no_l if left_arm else self.base_keep_l, (0, 0), None, 0))
        r.add(Part("upper_r", self.upper_r, self.sh_r, "body", 2))
        r.add(Part("fore_r", self.fore_r, self.el_r, "upper_r", 3))
        if left_arm:
            r.add(Part("upper_l", self.upper_l, self.sh_l, "body", 2))
            r.add(Part("fore_l", self.fore_l, self.el_l, "upper_l", 3))
        return r

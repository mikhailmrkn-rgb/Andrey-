"""A tiny 2D cut-out rig: photo parts that rotate about joints.

Images are float32 premultiplied RGBA in 0..1. Angles are in degrees,
positive = counter-clockwise as seen on screen (OpenCV convention).
"""
from __future__ import annotations

from dataclasses import dataclass, field

import cv2
import numpy as np


# ---------------------------------------------------------------- image helpers
def premult(rgb_u8: np.ndarray, alpha: np.ndarray) -> np.ndarray:
    rgb = rgb_u8.astype(np.float32) / 255.0
    a = alpha.astype(np.float32)[..., None]
    return np.concatenate([rgb * a, a], axis=2)


def unpremult(img: np.ndarray) -> np.ndarray:
    a = img[..., 3:4]
    rgb = np.where(a > 1e-4, img[..., :3] / np.maximum(a, 1e-4), 0)
    return np.concatenate([np.clip(rgb, 0, 1), a], axis=2)


def over(dst: np.ndarray, src: np.ndarray) -> np.ndarray:
    return src + dst * (1.0 - src[..., 3:4])


def to_u8_rgba(img: np.ndarray) -> np.ndarray:
    return (unpremult(img) * 255 + 0.5).astype(np.uint8)


def pad(img: np.ndarray, p: int) -> np.ndarray:
    return cv2.copyMakeBorder(img, p, p, p, p, cv2.BORDER_CONSTANT, value=0)


def mask_from_poly(shape, poly, feather: float = 1.0) -> np.ndarray:
    m = np.zeros(shape[:2], np.uint8)
    cv2.fillPoly(m, [np.round(np.asarray(poly)).astype(np.int32)], 255, lineType=cv2.LINE_AA)
    m = m.astype(np.float32) / 255
    if feather > 0:
        m = cv2.GaussianBlur(m, (0, 0), feather)
    return m


def capsule_mask(shape, pts, radii, feather: float = 1.0) -> np.ndarray:
    """Union of round-capped segments through ``pts`` with per-point radius."""
    m = np.zeros(shape[:2], np.uint8)
    pts = np.asarray(pts, np.float32)
    radii = np.broadcast_to(np.asarray(radii, np.float32), (len(pts),))
    for i, (p, r) in enumerate(zip(pts, radii)):
        cv2.circle(m, tuple(np.round(p).astype(int)), int(round(r)), 255, -1, cv2.LINE_AA)
        if i + 1 < len(pts):
            q, rq = pts[i + 1], radii[i + 1]
            d = q - p
            n = np.array([-d[1], d[0]]) / (np.linalg.norm(d) + 1e-6)
            quad = np.array([p + n * r, q + n * rq, q - n * rq, p - n * r])
            cv2.fillPoly(m, [np.round(quad).astype(np.int32)], 255, cv2.LINE_AA)
    m = m.astype(np.float32) / 255
    if feather > 0:
        m = cv2.GaussianBlur(m, (0, 0), feather)
    return m


def half_plane(shape, p, normal, feather: float = 1.5) -> np.ndarray:
    """Soft mask of points x with (x - p) . normal > 0."""
    h, w = shape[:2]
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    n = np.asarray(normal, np.float32)
    n = n / (np.linalg.norm(n) + 1e-6)
    d = (xx - p[0]) * n[0] + (yy - p[1]) * n[1]
    return np.clip(d / max(feather, 1e-3) + 0.5, 0, 1).astype(np.float32)


def inpaint(img: np.ndarray, hole: np.ndarray, fill_region: np.ndarray, radius: int = 9) -> np.ndarray:
    """Fill ``hole`` (inside ``fill_region``) from its surroundings; the result is opaque there."""
    rgba = unpremult(img)
    rgb = (rgba[..., :3] * 255).astype(np.uint8)
    holem = ((hole > 0.3) & (fill_region > 0.5)).astype(np.uint8) * 255
    known = (rgba[..., 3] > 0.9) & (holem == 0)
    # pixels that are neither known nor to be filled must not leak in: mark them as hole too
    work = holem.copy()
    work[~known & (holem == 0)] = 255
    filled = cv2.inpaint(rgb, work, radius, cv2.INPAINT_TELEA)
    out = img.copy()
    sel = holem > 0
    out[sel, :3] = filled[sel].astype(np.float32) / 255
    out[sel, 3] = 1.0
    return out


def rot_about(p, angle: float, scale: float = 1.0) -> np.ndarray:
    M = cv2.getRotationMatrix2D((float(p[0]), float(p[1])), angle, scale)
    return np.vstack([M, [0, 0, 1]])


def translate(dx: float, dy: float) -> np.ndarray:
    return np.array([[1, 0, dx], [0, 1, dy], [0, 0, 1]], np.float64)


def scale_about(p, sx: float, sy: float) -> np.ndarray:
    return translate(p[0], p[1]) @ np.diag([sx, sy, 1.0]) @ translate(-p[0], -p[1])


def warp(img: np.ndarray, M: np.ndarray, size) -> np.ndarray:
    return cv2.warpAffine(img, M[:2], (int(size[0]), int(size[1])), flags=cv2.INTER_LINEAR,
                          borderMode=cv2.BORDER_CONSTANT, borderValue=(0, 0, 0, 0))


def apply_pt(M: np.ndarray, p) -> np.ndarray:
    return (M @ np.array([p[0], p[1], 1.0]))[:2]


# ---------------------------------------------------------------- the rig
@dataclass
class Part:
    name: str
    image: np.ndarray            # premultiplied RGBA, same frame as the rig's source
    pivot: tuple                 # joint to the parent, source coordinates
    parent: str | None = None
    z: float = 0.0


@dataclass
class Rig:
    size: tuple                  # (w, h) of the source frame
    parts: dict = field(default_factory=dict)

    def add(self, part: Part) -> Part:
        self.parts[part.name] = part
        return part

    def transforms(self, angles: dict, root: np.ndarray | None = None, extra: dict | None = None) -> dict:
        root = np.eye(3) if root is None else root
        extra = extra or {}
        done: dict = {}

        def world(name: str) -> np.ndarray:
            if name in done:
                return done[name]
            p = self.parts[name]
            base = root if p.parent is None else world(p.parent)
            local = rot_about(p.pivot, angles.get(name, 0.0))
            if name in extra:
                local = local @ extra[name]
            done[name] = base @ local
            return done[name]

        for n in self.parts:
            world(n)
        return done

    def render(self, angles: dict, root=None, z: dict | None = None, extra=None,
               overlays: list | None = None, hide=()) -> np.ndarray:
        """Render a pose. ``overlays`` is a list of (z, premult image in output frame)."""
        Ms = self.transforms(angles, root, extra)
        z = z or {}
        items = [(z.get(n, p.z), n) for n, p in self.parts.items() if n not in hide]
        layers = [(zz, warp(self.parts[n].image, Ms[n], self.size)) for zz, n in items]
        layers += list(overlays or [])
        out = np.zeros((self.size[1], self.size[0], 4), np.float32)
        for _, img in sorted(layers, key=lambda t: t[0]):
            out = over(out, img)
        return out

    def joint(self, name: str, point, angles: dict, root=None, extra=None) -> np.ndarray:
        """Where a point of part ``name`` (given in source coordinates) ends up."""
        return apply_pt(self.transforms(angles, root, extra)[name], point)


def crop_to_content(img: np.ndarray, margin: int = 4):
    a = img[..., 3]
    ys, xs = np.where(a > 0.02)
    if len(xs) == 0:
        return img, (0, 0)
    x0, x1 = max(xs.min() - margin, 0), min(xs.max() + margin + 1, img.shape[1])
    y0, y1 = max(ys.min() - margin, 0), min(ys.max() + margin + 1, img.shape[0])
    return img[y0:y1, x0:x1], (x0, y0)


def color_match(src_img: np.ndarray, ref_img: np.ndarray, strength: float = 0.7) -> np.ndarray:
    """Match the Lab mean/std of src's opaque pixels to ref's (lighting consistency)."""
    def stats(img):
        rgba = unpremult(img)
        sel = rgba[..., 3] > 0.9
        lab = cv2.cvtColor(rgba[..., :3].astype(np.float32), cv2.COLOR_RGB2Lab)
        v = lab[sel]
        return lab, v.mean(0), v.std(0) + 1e-3

    lab_s, ms, ss = stats(src_img)
    _, mr, sr = stats(ref_img)
    t = (lab_s - ms) * (sr / ss) + mr
    lab = lab_s * (1 - strength) + t * strength
    rgb = np.clip(cv2.cvtColor(lab.astype(np.float32), cv2.COLOR_Lab2RGB), 0, 1)
    a = src_img[..., 3:4]
    return np.concatenate([rgb * a, a], axis=2)


def drop_specks(img, min_area=400):
    a = (img[..., 3] > 0.1).astype(np.uint8)
    n, lab, stats, _ = cv2.connectedComponentsWithStats(a, 8)
    keep = np.zeros(n, bool)
    keep[1:] = stats[1:, cv2.CC_STAT_AREA] >= min_area
    m = keep[lab].astype(np.float32)
    m = cv2.dilate(m, np.ones((3, 3), np.uint8))
    return img * m[..., None]

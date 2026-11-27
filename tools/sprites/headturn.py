"""Pre-rendered head turns and eye gaze, made with a smooth warp of the real photo.

The face is treated as the front of an ellipsoid. For each (yaw, pitch) we build a
backward displacement field that rotates the face on that ellipsoid, fade the field
to zero before the hair line / collar (so the warped patch matches the body exactly
at its border: no seam), and then move each iris inside its eye opening.
"""
from __future__ import annotations

import cv2
import numpy as np

# MediaPipe face mesh indices
EYES = {
    # subject's right eye (viewer's left): corners, lids, iris
    "r": {"contour": [33, 7, 163, 144, 145, 153, 154, 155, 133, 173, 157, 158, 159, 160, 161, 246],
          "iris": [468, 469, 470, 471, 472]},
    "l": {"contour": [362, 382, 381, 380, 374, 373, 390, 249, 263, 466, 388, 387, 386, 385, 384, 398],
          "iris": [473, 474, 475, 476, 477]},
}


def smoothstep(e0, e1, x):
    t = np.clip((x - e0) / (e1 - e0), 0, 1)
    return t * t * (3 - 2 * t)


LIDS = {
    "r": {"upper": [33, 246, 161, 160, 159, 158, 157, 173, 133], "lower": [33, 7, 163, 144, 145, 153, 154, 155, 133]},
    "l": {"upper": [263, 466, 388, 387, 386, 385, 384, 398, 362], "lower": [263, 249, 390, 373, 374, 380, 381, 382, 362]},
}


def close_eyes(img: np.ndarray, face_pts, amount: float = 1.0) -> np.ndarray:
    """Draw the upper lids down over the eyes (for sleeping and blinking)."""
    face = np.asarray(face_pts, np.float32)
    out = img.copy()
    for lid in LIDS.values():
        up, lo = face[lid["upper"]], face[lid["lower"]]
        x0, x1 = int(np.floor(min(up[:, 0].min(), lo[:, 0].min()))) - 1, int(np.ceil(max(up[:, 0].max(), lo[:, 0].max()))) + 2
        upx = up[np.argsort(up[:, 0])]
        lox = lo[np.argsort(lo[:, 0])]
        height = float(np.mean(lox[:, 1]) - np.mean(upx[:, 1]))
        for x in range(x0, x1):
            yu = float(np.interp(x, upx[:, 0], upx[:, 1]))
            yl = float(np.interp(x, lox[:, 0], lox[:, 1]))
            if yl - yu < 0.5:
                continue
            ya, yb = int(np.floor(yu - 2.5)), int(np.ceil(yl + 2.5))
            ca, cb = out[ya - 2, x].copy(), out[yb + 1, x].copy()
            yc = yu + (yl - yu) * amount * 0.82  # where the lid line ends up
            for y in range(int(np.floor(yu)) - 1, int(np.ceil(yl)) + 2):
                if y < yu - 1 or y > yl + 1.5:
                    continue
                t = np.clip((y - yu) / max(yl - yu, 1), 0, 1)
                skin = ca * (1 - t) ** 0.7 + cb * (1 - (1 - t) ** 0.7)
                if y <= yc:
                    out[y, x] = out[y, x] * (1 - amount) + skin * amount
            # eyelash line, plus a soft lid crease above it
            yk = int(round(yu - 0.25 * (yl - yu)))
            out[yk, x] = out[yk, x] * (1 - 0.12 * amount) + np.array([0.3, 0.2, 0.17, 1.0], np.float32) * out[yk, x, 3] * 0.12 * amount
            for dy in (-1, 0, 1, 2):
                y = int(round(yc)) + dy
                k = {-1: 0.35, 0: 0.85, 1: 0.6, 2: 0.2}[dy] * amount
                lash = np.array([0.16, 0.11, 0.09, 1.0], np.float32) * out[y, x, 3]
                out[y, x] = out[y, x] * (1 - k) + lash * k
        _ = height
    return out


class HeadTurner:
    def __init__(self, img: np.ndarray, face_pts, center, radius, collar_y=None, inner=0.80, outer=1.30):
        """img: premultiplied RGBA frame containing the head; face_pts in the same frame."""
        self.img = img
        self.face = np.asarray(face_pts, np.float32)
        self.c = np.asarray(center, np.float32)
        self.r = np.asarray(radius, np.float32)
        self.inner, self.outer = inner, outer
        # below the centre the warp must die out by the collar line
        self.down = (float(collar_y) - self.c[1]) / outer if collar_y else float(self.r[1])
        # patch rectangle: everything the warp can touch
        x0 = int(self.c[0] - self.r[0] * outer) - 2
        x1 = int(self.c[0] + self.r[0] * outer) + 3
        y0 = int(self.c[1] - self.r[1] * outer) - 2
        y1 = int(self.c[1] + self.r[1] * outer) + 3
        self.rect = (x0, y0, x1, y1)
        yy, xx = np.mgrid[y0:y1, x0:x1].astype(np.float32)
        self.xx, self.yy = xx, yy
        self.eyes = []
        for e in EYES.values():
            contour = self.face[e["contour"]]
            iris = self.face[e["iris"]]
            ic = iris[0]
            ir = float(np.mean(np.linalg.norm(iris[1:] - ic, axis=1)))
            m = np.zeros(xx.shape, np.uint8)
            cv2.fillPoly(m, [np.round(contour - [x0, y0]).astype(np.int32)], 255, cv2.LINE_AA)
            m = cv2.GaussianBlur(m.astype(np.float32) / 255, (0, 0), max(ir * 0.25, 0.8))
            width = float(np.linalg.norm(contour[0] - contour[8]))
            self.eyes.append({"c": ic, "r": ir, "mask": m, "w": width})
        self.iris_r = float(np.mean([e["r"] for e in self.eyes]))
        # distance to the head outline: the outline stays put, the face slides inside it
        a = (img[y0:y1, x0:x1, 3] > 0.5).astype(np.uint8)
        a = np.pad(a, 1)
        dist = cv2.distanceTransform(a, cv2.DIST_L2, 5)[1:-1, 1:-1]
        self.inside = smoothstep(0.0, 0.60 * float(self.r[0]), dist).astype(np.float32)

    def field(self, yaw: float, pitch: float, gaze=(0.0, 0.0)):
        u = (self.xx - self.c[0]) / self.r[0]
        v = (self.yy - self.c[1]) / self.r[1]
        vw = np.where(v > 0, (self.yy - self.c[1]) / self.down, v)
        rr = np.sqrt(u * u + vw * vw)
        z = np.sqrt(np.clip(1 - u * u - v * v, 0, 1))
        ty, tp = float(np.radians(yaw)), float(np.radians(pitch))
        # inverse yaw
        us = u * np.cos(ty) - z * np.sin(ty)
        zs = u * np.sin(ty) + z * np.cos(ty)
        # inverse pitch
        vs = v * np.cos(tp) + zs * np.sin(tp)
        w = 1 - smoothstep(self.inner, self.outer, rr)
        k = self.inside * (rr < 1.15)
        # features slide on the face; the whole head shifts a little around the neck
        dx = ((us - u) * k * 0.85 - 0.07 * np.sin(ty)) * self.r[0] * w
        dy = ((vs - v) * k * 0.85 + 0.05 * np.sin(tp)) * self.r[1] * w
        mx, my = (self.xx + dx).astype(np.float32), (self.yy + dy).astype(np.float32)
        # eyes: move each iris within its opening (backward map, applied in source space)
        gx, gy = float(gaze[0]), float(gaze[1])
        ex = np.zeros_like(self.xx)
        ey = np.zeros_like(self.yy)
        x0, y0 = self.rect[:2]
        for e in self.eyes:
            # sample the eye mask at the source position so it follows the head turn
            m = cv2.remap(e["mask"], mx - x0, my - y0, cv2.INTER_LINEAR, borderValue=0)
            d = np.sqrt((mx - e["c"][0]) ** 2 + (my - e["c"][1]) ** 2) / e["r"]
            bump = 1 - smoothstep(1.0, 2.6, d)
            ex -= gx * e["r"] * bump * m
            ey -= gy * e["r"] * bump * m
        return (mx + ex).astype(np.float32), (my + ey).astype(np.float32)

    def render(self, yaw: float, pitch: float, gaze=(0.0, 0.0), source=None) -> np.ndarray:
        mx, my = self.field(yaw, pitch, gaze)
        return cv2.remap(self.img if source is None else source, mx, my, cv2.INTER_CUBIC, borderMode=cv2.BORDER_CONSTANT, borderValue=0).clip(0, 1)

    def full_frame(self, yaw, pitch, gaze=(0.0, 0.0), blink=False) -> np.ndarray:
        out = self.img.copy()
        x0, y0, x1, y1 = self.rect
        src = close_eyes(self.img, self.face) if blink else None
        out[y0:y1, x0:x1] = self.render(yaw, pitch, gaze, src)
        return out

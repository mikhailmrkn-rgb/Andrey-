"""Animated preview of the sprites on a pretend desktop (GIF), using the same
composition rules the app uses: frame + head-turn patch at the pose's head rect."""
from __future__ import annotations

import json
import math
import sys
from pathlib import Path

from PIL import Image, ImageDraw


def load(d: Path):
    m = json.loads((d / "manifest.json").read_text())
    cache = {}

    def img(fn):
        if fn not in cache:
            cache[fn] = Image.open(d / fn).convert("RGBA")
        return cache[fn]
    return m, img


def head_for(m, img, dx, dy, blink=False):
    """Pick the head patch facing a point (dx, dy) relative to the head (sprite px)."""
    yaws, pitches = m["head"]["yaws"], m["head"]["pitches"]
    yaw = max(min(math.degrees(math.atan2(dx, 260)), max(yaws)), min(yaws))
    pitch = max(min(-math.degrees(math.atan2(dy, 300)), max(pitches)), min(pitches))
    yaw = min(yaws, key=lambda v: abs(v - yaw))
    pitch = min(pitches, key=lambda v: abs(v - pitch))
    files = m["head"]["blink" if blink else "files"]
    return img(files[f"{yaw},{pitch}"])


def compose(m, img, pose, i, look=None, blink=False, flip=False):
    p = m["poses"][pose]
    fr = img(p["frames"][i % len(p["frames"])]).copy()
    ax, ay = p["anchors"][i % len(p["frames"])]
    if look is not None and "head_rect" in p:
        x, y, w, h = p["head_rect"][i % len(p["frames"])]
        patch = head_for(m, img, look[0] - (x + w / 2), look[1] - (y + h / 2), blink)
        fr.paste(patch, (int(x), int(y)))  # replace, like CompositionMode_Source
    if flip:
        fr = fr.transpose(Image.FLIP_LEFT_RIGHT)
        ax = fr.width - ax
    return fr, (ax, ay)


def main(d: Path, out: Path, scale=0.5):
    m, img = load(d)
    W, H = 960, 420
    task_y = H - 48
    frames = []

    def scene(sprite, anchor, x, ground, cursor=None, extra=None):
        bg = Image.new("RGBA", (W, H), (214, 228, 240, 255))
        dr = ImageDraw.Draw(bg)
        # a window to sit on
        dr.rectangle([560, 120, 900, task_y - 20], fill=(250, 250, 252, 255), outline=(170, 180, 195, 255))
        dr.rectangle([560, 120, 900, 150], fill=(232, 236, 242, 255))
        dr.rectangle([0, task_y, W, H], fill=(32, 36, 44, 255))
        for k in range(6):
            dr.rounded_rectangle([300 + k * 52, task_y + 9, 330 + k * 52, task_y + 39], 6, fill=(70, 78, 92, 255))
        if extra:
            extra(bg)
        s = sprite.resize((int(sprite.width * scale), int(sprite.height * scale)), Image.LANCZOS)
        bg.alpha_composite(s, (int(x - anchor[0] * scale), int(ground - anchor[1] * scale)))
        if cursor:
            cx, cy = cursor
            dr = ImageDraw.Draw(bg)
            dr.polygon([(cx, cy), (cx, cy + 18), (cx + 5, cy + 13), (cx + 12, cy + 13)], fill=(255, 255, 255, 255),
                       outline=(0, 0, 0, 255))
        frames.append(bg.convert("RGB"))

    x = 80
    for i in range(32):  # walk right along the taskbar
        fr, a = compose(m, img, "walk", i)
        scene(fr, a, x, task_y)
        x += 9
    for i in range(36):  # stand and follow the pointer
        t = i / 35
        cur = (int(380 + 320 * math.cos(t * 6.28)), int(150 + 90 * math.sin(t * 6.28)))
        p = m["poses"]["idle"]
        ax, ay = p["anchors"][0]
        look = ((cur[0] - x) / scale + ax, (cur[1] - task_y) / scale + ay)
        fr, a = compose(m, img, "idle", 0, look=look, blink=(i in (20, 21)))
        scene(fr, a, x, task_y, cursor=cur)
    for i in range(12):
        fr, a = compose(m, img, "wave", i // 2)
        scene(fr, a, x, task_y)
    for i in range(14):  # run to the window
        fr, a = compose(m, img, "run", i)
        scene(fr, a, x, task_y)
        x += 18
    for i in range(10):  # jump up onto the window
        fr, a = compose(m, img, "jump", 0)
        t = i / 9
        y = task_y + (120 - task_y) * t - 140 * math.sin(math.pi * t)
        scene(fr, a, x + 60 * t, y)
    x += 60
    for i in range(24):  # sit on the window, legs swinging, watching the pointer
        cur = (int(200 + 10 * i), 300)
        p = m["poses"]["sit"]
        ax, ay = p["anchors"][0]
        look = ((cur[0] - x) / scale + ax, (cur[1] - 120) / scale + ay)
        fr, a = compose(m, img, "sit", i // 3, look=look)
        scene(fr, a, x, 120, cursor=cur)
    for i in range(16):
        fr, a = compose(m, img, "nap", i // 4)
        scene(fr, a, x, 120)
    frames[0].save(out, save_all=True, append_images=frames[1:], duration=83, loop=0, optimize=True)


if __name__ == "__main__":
    main(Path(sys.argv[1]), Path(sys.argv[2]))

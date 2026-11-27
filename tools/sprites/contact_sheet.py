"""Contact sheet of every pose, for approving the character before building the app."""
from __future__ import annotations

import json
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

BG = (236, 240, 245)
INK = (40, 44, 52)
SUB = (110, 118, 130)
GROUND = (196, 204, 214)

SECTIONS = [
    ("Standing and gestures", ["idle", "wave", "high_five", "arms_crossed", "hold_ball", "reach_up", "tap"]),
    ("Walk cycle (faces right; mirrored for left)", ["walk"]),
    ("Run cycle", ["run"]),
    ("Sitting on a window's top edge, legs swinging", ["sit"]),
    ("Jump, nap, dozing off, peek over the taskbar, typing hand", ["jump", "nap", "doze", "peek", "hand_press"]),
]


def _font(size, bold=False):
    for name in (["DejaVuSans-Bold.ttf"] if bold else ["DejaVuSans.ttf"]):
        try:
            return ImageFont.truetype(name, size)
        except OSError:
            pass
    return ImageFont.load_default(size=size)


def make(sprite_dir: Path, manifest: dict, out: Path, width: int = 2400) -> None:
    sprite_dir = Path(sprite_dir)
    f_title, f_head, f_lab = _font(40, True), _font(26, True), _font(17)
    pad, gap = 40, 26
    rows = []  # (title, [(label, img, anchor)])
    for title, names in SECTIONS:
        items = []
        for n in names:
            p = manifest["poses"].get(n)
            if not p:
                continue
            for i, (fn, anc) in enumerate(zip(p["frames"], p["anchors"])):
                lab = n.replace("_", " ") + (f" {i + 1}" if len(p["frames"]) > 1 else "")
                items.append((lab, Image.open(sprite_dir / fn), anc))
        rows.append((title, items))

    # layout: each row is as tall as its tallest sprite above/below the ground line
    blocks = []
    for title, items in rows:
        line, lines = [], []
        x = pad
        for it in items:
            w = it[1].width
            if x + w > width - pad and line:
                lines.append(line)
                line, x = [], pad
            line.append(it)
            x += w + gap
        if line:
            lines.append(line)
        blocks.append((title, lines))

    def line_height(line):
        up = max(a[1] for _, _, a in line)
        down = max(img.height - a[1] for _, img, a in line)
        return int(up), int(down)

    total = pad + 70
    for title, lines in blocks:
        total += 46
        for ln in lines:
            u, d = line_height(ln)
            total += u + d + 40
    # head turns block
    head = manifest["head"]
    hp = Image.open(sprite_dir / next(iter(head["files"].values())))
    hs = 2.0
    total += 46 + int(hp.height * hs + 30) * len(head["pitches"]) + 60

    sheet = Image.new("RGB", (width, total), BG)
    d = ImageDraw.Draw(sheet)
    d.text((pad, pad), f"{manifest['name']}: pose contact sheet", font=f_title, fill=INK)
    d.text((pad, pad + 48), f"Sprites at their real size ({manifest['height']} px tall standing; shown on screen at about half that).",
           font=f_lab, fill=SUB)
    y = pad + 100
    for title, lines in blocks:
        d.text((pad, y), title, font=f_head, fill=INK)
        y += 46
        for ln in lines:
            u, dn = line_height(ln)
            gy = y + u
            d.line([(pad - 10, gy), (width - pad + 10, gy)], fill=GROUND, width=2)
            x = pad
            for lab, img, (ax, ay) in ln:
                sheet.paste(img, (int(x), int(gy - ay)), img)
                d.text((x, gy + 8), lab, font=f_lab, fill=SUB)
                x += img.width + gap
            y += u + dn + 40
    d.text((pad, y), "Head turns + eyes following the pointer (rows: looking up / level / down), shown 2x",
           font=f_head, fill=INK)
    y += 46
    for p in head["pitches"]:
        x = pad
        for yaw in head["yaws"]:
            im = Image.open(sprite_dir / head["files"][f"{yaw},{p}"])
            im = im.resize((int(im.width * hs), int(im.height * hs)), Image.LANCZOS)
            sheet.paste(im, (x, y), im)
            x += im.width + 12
        y += int(hp.height * hs + 30)
    sheet.save(out)


if __name__ == "__main__":
    import sys
    d = Path(sys.argv[1])
    make(d, json.loads((d / "manifest.json").read_text()), Path(sys.argv[2]))

"""Launcher icons from the character's face (generated at build time, kept out of git)."""
import sys
from pathlib import Path
from PIL import Image, ImageDraw

sprites, out = Path(sys.argv[1]), Path(sys.argv[2])
face = Image.open(sprites / "head" / "yaw+0_pitch+0.png").convert("RGBA")
bbox = face.getbbox()
face = face.crop(bbox)
sizes = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
for dens, s in sizes.items():
    big = s * 4
    bg = Image.new("RGBA", (big, big), (0, 0, 0, 0))
    grad = Image.new("RGBA", (big, big))
    d = ImageDraw.Draw(grad)
    for y in range(big):
        t = y / big
        d.line([(0, y), (big, y)], fill=(int(46 + 40 * t), int(158 - 40 * t), int(100 - 20 * t), 255))
    f = face.copy()
    k = big * 0.86 / max(f.size)
    f = f.resize((int(f.width * k), int(f.height * k)), Image.LANCZOS)
    grad.alpha_composite(f, ((big - f.width) // 2, big - f.height + int(big * 0.04)))
    for name, radius in (("ic_launcher", big * 0.22), ("ic_launcher_round", big / 2)):
        mask = Image.new("L", (big, big), 0)
        ImageDraw.Draw(mask).rounded_rectangle([0, 0, big - 1, big - 1], radius=radius, fill=255)
        icon = Image.new("RGBA", (big, big), (0, 0, 0, 0))
        icon.paste(grad, (0, 0), mask)
        d = out / f"mipmap-{dens}"
        d.mkdir(parents=True, exist_ok=True)
        icon.resize((s, s), Image.LANCZOS).save(d / f"{name}.png")
print("icons ok")

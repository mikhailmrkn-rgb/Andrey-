"""Make the desktop character's sprites from photos.

    python tools/sprites/make_sprites.py --photos photos --out companion/assets/sprites

Needs: numpy, opencv-python-headless, onnxruntime, mediapipe, pillow.
All processing is local; models are downloaded once into tools/sprites/.cache.

The photos and the shapes in character.json go together: if you swap in new photos,
run with --debug, look at the overlays in sprite_work/debug and adjust the shapes.
"""
from __future__ import annotations

import argparse
import json
import math
import sys
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).parent))

from headturn import HeadTurner, close_eyes
from prepare import load
from rig import (
    Part,
    Rig,
    capsule_mask,
    color_match,
    crop_to_content,
    drop_specks,
    mask_from_poly,
    over,
    rot_about,
    scale_about,
    to_u8_rgba,
    translate,
    unpremult,
    warp,
)
from standing_rig import PAD, StandingRig, skin_mask

HERE = Path(__file__).parent
YAWS = [-15, -10, -5, 0, 5, 10, 15]
PITCHES = [-9, 0, 9]


def P(pt, pad=PAD):
    return (pt[0] + pad, pt[1] + pad)


def Pl(pts, pad=PAD):
    return [[x + pad, y + pad] for x, y in pts]


def alpha_bbox(img, thr=0.05):
    ys, xs = np.where(img[..., 3] > thr)
    return xs.min(), ys.min(), xs.max(), ys.max()


# ------------------------------------------------------------------ the ball
def make_ball(r: int) -> np.ndarray:
    """A red playground ball with a white band, lit from the upper left."""
    s = 2 * r + 4
    yy, xx = np.mgrid[0:s, 0:s].astype(np.float32)
    u, v = (xx - s / 2 + 0.5) / r, (yy - s / 2 + 0.5) / r
    d = np.sqrt(u * u + v * v)
    z = np.sqrt(np.clip(1 - d * d, 0, 1))
    n = np.stack([u, v, z], -1)
    L = np.array([-0.45, -0.6, 0.66]); L /= np.linalg.norm(L)
    lam = np.clip((n @ L), 0, 1)
    # band around a tilted axis
    ax = np.array([0.35, -0.2, 0.9]); ax /= np.linalg.norm(ax)
    band = np.abs(n @ ax) < 0.22
    base = np.where(band[..., None], [0.95, 0.94, 0.9], [0.86, 0.12, 0.10])
    shade = 0.32 + 0.75 * lam[..., None]
    H = (L + [0, 0, 1]); H /= np.linalg.norm(H)
    spec = np.clip(n @ H, 0, 1) ** 40 * 0.55
    rgb = np.clip(base * shade + spec[..., None], 0, 1)
    rim = np.clip(1 - z, 0, 1) ** 3 * 0.25
    rgb = rgb * (1 - rim[..., None])
    a = np.clip((1 - d) * r, 0, 1)
    return np.concatenate([rgb * a[..., None], a[..., None]], -1).astype(np.float32)


# ------------------------------------------------------------------ standing family
def standing_family(st, cfg):
    c = cfg["standing"]
    R = StandingRig(st["fg"], st["rgb"], c)
    poses = {}
    poses["idle"] = [R.full]
    behind = {"upper_r": -1, "fore_r": -0.5}
    rig1 = R.rig(False)
    wv = c.get("wave", {"upper": [-128] * 4, "fore": [-30, -48, -66, -48]})
    poses["wave"] = [rig1.render({"upper_r": u, "fore_r": f}, z=behind) for u, f in zip(wv["upper"], wv["fore"])]
    poses["high_five"] = [rig1.render({"upper_r": -150, "fore_r": -12}, z=behind)]
    rig2 = R.rig(True)
    poses["arms_crossed"] = [rig2.render({"upper_r": -10, "fore_r": 96, "upper_l": 10, "fore_l": -99},
                                         z={"fore_r": 3, "upper_l": 3.5, "fore_l": 4})]
    poses["reach_up"] = [rig2.render({"upper_r": -168, "fore_r": -4, "upper_l": 168, "fore_l": 4},
                                     z={"upper_r": -1, "fore_r": -0.5, "upper_l": -1, "fore_l": -0.5})]
    poses["tap"] = [rig1.render({"upper_r": -42, "fore_r": -18}, z={"upper_r": 2, "fore_r": 3})]

    # holding the ball: forearms reach forward (foreshortened) to hold a ball at the belly
    bx, by = c["body_axis_x"] + PAD, c["ball_hold_y"] + PAD
    br = int(c["ball_hold_r"])
    fs = 0.68
    extra = {"fore_r": scale_about(R.el_r, 1, fs), "fore_l": scale_about(R.el_l, 1, fs)}
    ang = {"upper_r": -4, "upper_l": 4}

    def aim(part, tip, target):
        best = None
        for a in np.arange(-90, 90, 0.5):
            ang[part] = a
            q = rig2.joint(part, tip, ang, extra=extra)
            e = np.hypot(q[0] - target[0], q[1] - target[1])
            if best is None or e < best[0]:
                best = (e, a)
        ang[part] = best[1]
    aim("fore_r", R.tip_r, (bx - br * 0.78, by + br * 0.35))
    aim("fore_l", R.tip_l, (bx + br * 0.78, by + br * 0.35))
    ball = make_ball(br)
    canvas = np.zeros((R.size[1], R.size[0], 4), np.float32)
    x0, y0 = int(bx - ball.shape[1] / 2), int(by - ball.shape[0] / 2)
    canvas[y0:y0 + ball.shape[0], x0:x0 + ball.shape[1]] = ball
    poses["hold_ball"] = [rig2.render(ang, z={"fore_r": 3, "fore_l": 3}, extra=extra, overlays=[(2.5, canvas)])]

    # sitting: this upper body + shins from the sitting photo
    poses["sit"] = sitting_frames(R, st, cfg)

    # peek over the taskbar: head + shoulders, hands gripping the edge
    poses["peek"] = [peek_frame(R, st, cfg)]

    # the "typing hand" that comes up from the bottom of the screen
    hand = warp(R.fore_r, rot_about(R.el_r, 180), R.size)
    poses["hand_press"] = [hand]

    # head-turn patches, made on the idle frame
    face = [P(p) for p in st["lm"]["face"]]
    h = c["head"]
    turner = HeadTurner(R.full, face, P(h["center"]), h["radius"], collar_y=h["collar_y"] + PAD)
    heads = {}
    for p in PITCHES:
        for y in YAWS:
            gaze = (y / max(YAWS) * 0.55, -p / max(PITCHES) * 0.35)
            heads[(y, p)] = turner.full_frame(y, p, gaze)
            heads[(y, p, "blink")] = turner.full_frame(y, p, gaze, blink=True)
    # nap: lying on the side (the idle photo laid down), eyes closed
    sleepy = close_eyes(R.full, face)
    h_, w_ = sleepy.shape[:2]
    big = cv2.copyMakeBorder(sleepy, 0, 0, 200, 200, cv2.BORDER_CONSTANT, value=0)
    ctr = (big.shape[1] / 2, big.shape[0] / 2)
    lie = warp(big, rot_about(ctr, cfg["nap"].get("angle", 90)), (big.shape[1], big.shape[0]))
    x0, y0, x1, y1 = alpha_bbox(lie)
    breathe = warp(lie, scale_about(((x0 + x1) / 2, y1), 1.0, 1.02), (big.shape[1], big.shape[0]))
    poses["nap"] = [lie, breathe]
    return R, poses, heads, turner.rect


def sitting_frames(R, st, cfg):
    c, s = cfg["standing"], cfg["sitting"]
    sit = cfg["_photos"]["sitting"]
    # upper body: drop the standing legs (dark grey, below the hips) but keep the hands and blazer
    full = R.full
    rgba = unpremult(full)
    rgb8 = (rgba[..., :3] * 255).astype(np.uint8)
    hsv = cv2.cvtColor(rgb8, cv2.COLOR_RGB2HSV)
    yy = np.mgrid[0:full.shape[0], 0:full.shape[1]][0]
    lab = cv2.cvtColor(rgb8, cv2.COLOR_RGB2Lab).astype(np.int16)
    skin = skin_mask(rgb8) > 0.5
    greenish = lab[..., 1] < 124  # blazer green: a* below neutral
    trousers = (yy > c["hip_cut_y"] + PAD - 8) & ~greenish & ~skin & (hsv[..., 2] < 120)
    trousers = cv2.morphologyEx(trousers.astype(np.uint8), cv2.MORPH_OPEN, np.ones((5, 5), np.uint8))
    trousers = cv2.dilate(trousers, np.ones((3, 3), np.uint8)).astype(np.float32)
    trousers = np.maximum(trousers, ((yy > c["seat_y"] + PAD + 40) & ~skin).astype(np.float32))
    upper = drop_specks(full * (1 - cv2.GaussianBlur(trousers, (0, 0), 0.8))[..., None], 900)

    # lower body from the sitting photo, colour-matched: thighs (fixed) + two swinging shins
    sfg = color_match(sit["fg"], st["fg"], 0.6)
    shape = sfg.shape
    srgb = sit["rgb"]
    ex0 = np.zeros(shape[:2], np.float32)
    for poly in s["chair_and_bag"]:
        ex0 = np.maximum(ex0, mask_from_poly(shape, poly, 0))
    sfg = remove_thin(sfg * (1 - ex0)[..., None])
    excl = np.zeros(shape[:2], np.float32)
    for poly in s["chair_and_bag"]:
        excl = np.maximum(excl, mask_from_poly(shape, poly, 0))
    excl = np.maximum(excl, skin_mask(srgb))  # the sleeping hands rest on the thighs
    hsv_s = cv2.cvtColor(srgb, cv2.COLOR_RGB2HSV)
    excl = np.maximum(excl, ((hsv_s[..., 2] > 150) & (hsv_s[..., 1] < 50)).astype(np.float32))  # shirt
    keep = 1 - np.clip(cv2.GaussianBlur(excl, (0, 0), 0.8), 0, 1)
    thighs = sfg * (mask_from_poly(shape, s["thighs"], 0.8) * keep)[..., None]
    for side in ("r", "l"):  # knee caps on the thigh layer
        thighs = over(thighs, sfg * (capsule_mask(shape, [s[f"knee_{side}"]], [58]) * keep)[..., None])
    shins = []
    for side in ("r", "l"):
        m = _shin_mask(shape, s, side) * keep
        shins.append((sfg * m[..., None], np.array(s[f"knee_{side}"], float), np.array(s[f"ankle_{side}"], float)))
    k = s["shin_scale"]
    hip_s = np.array(s["hip_mid"], float)
    hip_t = np.array([c["body_axis_x"] + PAD, c["hip_cut_y"] + PAD], float)
    base_M = translate(*hip_t) @ np.diag([k, k, 1.0]) @ translate(*(-hip_s))
    thigh_layer = warp(thighs, base_M, R.size)
    frames = []
    swings = [(0, 0), (7, -5), (0, 0), (-5, 7)]
    for sw in swings:
        layer = thigh_layer.copy()
        for i, (img, knee, ankle) in enumerate(shins):
            d = ankle - knee
            hang = math.degrees(math.atan2(d[0], d[1]))  # shin tilt from vertical
            splay = (-3, 3)[i]
            M = base_M @ rot_about(knee, -hang + splay + sw[i])
            layer = over(layer, warp(img, M, R.size))
        frames.append(over(layer, upper))
    return frames


def peek_frame(R, st, cfg):
    c = cfg["standing"]
    clip = c["peek_clip_y"] + PAD
    body = R.base_no_l.copy()
    body[clip:] = 0
    # hands: the right hand turned over so the fingers hook the edge, and its mirror
    hand = R.fore_r * (np.mgrid[0:R.size[1], 0:R.size[0]][0] > R.wr_r[1] - 6)[..., None]
    out = body
    for side, x in ((-1, c["peek_hands_x"][0]), (1, c["peek_hands_x"][1])):
        M = translate(x + PAD, clip + 6) @ rot_about((0, 0), 180 + 8 * side)
        if side > 0:
            M = M @ np.diag([-1, 1, 1.0])
        M = M @ translate(-R.tip_r[0], -(R.wr_r[1] + 30))
        out = over(out, warp(hand, M, R.size))
    out[clip + 26:] = 0
    return out


# ------------------------------------------------------------------ walking family
def walking_family(cfg):
    w = cfg["walking"]
    wk = cfg["_photos"]["walking"]
    st = cfg["_photos"]["standing"]
    pad = 120
    fg = cv2.copyMakeBorder(color_match(wk["fg"], st["fg"], 0.5), pad, pad, pad, pad, cv2.BORDER_CONSTANT, value=0)
    size = (fg.shape[1], fg.shape[0])
    shape = fg.shape
    hip, knee, ankle = P(w["hip"], pad), P(w["knee"], pad), P(w["ankle"], pad)
    leg = mask_from_poly(shape, Pl(w["front_leg"], pad), 0.8)
    # body without legs: remove dark-grey trouser pixels below the cut line, keep the hand and blazer
    rgba = unpremult(fg)
    rgb8 = (rgba[..., :3] * 255).astype(np.uint8)
    lab = cv2.cvtColor(rgb8, cv2.COLOR_RGB2Lab).astype(np.int16)
    yy = np.mgrid[0:shape[0], 0:shape[1]][0]
    cut = w["body_cut_y"] + pad
    legsel = (yy > cut) & (lab[..., 1] >= 124) & (skin_mask(rgb8) < 0.5)
    legsel |= yy > cut + 30
    legsel &= skin_mask(rgb8) < 0.5
    body = drop_specks(fg * (1 - cv2.GaussianBlur(legsel.astype(np.float32), (0, 0), 0.7))[..., None], 150)
    legimg = fg * leg[..., None]
    # split the template leg into thigh / shin / foot with round joints
    def side_of(p, q):
        d = np.array(q, float) - np.array(p, float)
        return d / np.linalg.norm(d)
    from rig import half_plane
    n_k = side_of(hip, knee) + side_of(knee, ankle)
    below_knee = half_plane(shape, knee, n_k, 1.2)
    below_ankle = half_plane(shape, ankle, (0.15, 1.0), 1.2)
    jr = w["leg_radius"]
    thigh = legimg * np.clip(1 - below_knee + capsule_mask(shape, [knee], [jr[1]]), 0, 1)[..., None]
    shin = legimg * (below_knee * (1 - below_ankle))[..., None]
    shin = over(shin, legimg * (capsule_mask(shape, [ankle], [jr[2]]) * below_knee)[..., None])
    foot = legimg * below_ankle[..., None]

    def leg_rig(prefix, dark):
        k = 1 - dark
        tone = np.array([k, k, k, 1], np.float32)
        return [Part(prefix + "thigh", thigh * tone, hip, "root"),
                Part(prefix + "shin", shin * tone, knee, prefix + "thigh"),
                Part(prefix + "foot", foot * tone, ankle, prefix + "shin")]

    rig = Rig(size)
    rig.add(Part("root", np.zeros_like(fg), (0, 0), None, -10))
    rig.add(Part("body", body, hip, "root", 1))
    for part in leg_rig("b_", 0.18):
        part.z = -1
        rig.add(part)
    for part in leg_rig("f_", 0.0):
        part.z = 0
        rig.add(part)
    # rest angles of the template leg, from vertical, forward (+) = towards +x
    def absang(p, q):
        return math.degrees(math.atan2(q[0] - p[0], q[1] - p[1]))
    th0, sh0 = absang(hip, knee), absang(knee, ankle)

    def pose(front, back, lean=0.0, lift=0.0):
        """front/back: (thigh_abs, shin_abs, foot_rel) in degrees from vertical."""
        a = {}
        for pre, (t, s_, f) in (("f_", front), ("b_", back)):
            a[pre + "thigh"] = t - th0
            a[pre + "shin"] = (s_ - t) - (sh0 - th0)
            a[pre + "foot"] = f
        a["body"] = lean
        img = rig.render(a)
        return img, lift

    walk_keys = [  # (front leg), (back leg) — one full stride, 8 frames
        ((22, 22, 0), (-18, -28, 22)),
        ((14, 8, -4), (-6, -40, 18)),
        ((4, -2, 0), (8, -22, 4)),
        ((-6, -10, 6), (18, 6, 0)),
        ((-18, -28, 22), (22, 22, 0)),
        ((-6, -40, 18), (14, 8, -4)),
        ((8, -22, 4), (4, -2, 0)),
        ((18, 6, 0), (-6, -10, 6)),
    ]
    run_keys = [  # lean is negative: forwards, towards the way he faces
        ((34, 24, -6), (-26, -60, 30), -7, 0),
        ((18, 2, 0), (-10, -88, 24), -7, 0),
        ((-4, -18, 10), (28, -40, 10), -7, 10),
        ((-26, -60, 30), (34, 24, -6), -7, 0),
        ((-10, -88, 24), (18, 2, 0), -7, 0),
        ((28, -40, 10), (-4, -18, 10), -7, 10),
    ]
    walk = [pose(f, b) for f, b in walk_keys]
    run = [pose(f, b, lean, lift) for f, b, lean, lift in run_keys]
    return {"walk": walk, "run": run}, size


# ------------------------------------------------------------------ jump & nap
def jump_frames(cfg):
    jp, st = cfg["_photos"]["jumping"], cfg["_photos"]["standing"]
    return [color_match(jp["fg"], st["fg"], 0.4)]


def remove_thin(img, k=15):
    """Drop thin structures (chair legs, the seat's edge) from a cut-out."""
    a = (img[..., 3] > 0.5).astype(np.uint8)
    o = cv2.morphologyEx(a, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (k, k)))
    o = cv2.dilate(o, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (5, 5)))
    m = cv2.GaussianBlur(o.astype(np.float32), (0, 0), 1.0)
    return img * np.minimum(m, 1)[..., None]


def _shin_mask(shape, s, side, offset=28):
    """Everything below the knee line, on this leg's side of the gap between the legs."""
    yy, xx = np.mgrid[0:shape[0], 0:shape[1]].astype(np.float32)
    below = np.clip((yy - (s[f"knee_{side}"][1] - offset)) / 3 + 0.5, 0, 1)
    split = np.clip((xx - s["legs_split_x"]) / 3 + 0.5, 0, 1)
    return below * (split if side == "l" else 1 - split)


def _sitting_parts(cfg, shrink=1.0):
    """Sitting photo without chair and bag: (torso+thighs, [(shin, knee, ankle) r, l])."""
    sp, st = cfg["_photos"]["sitting"], cfg["_photos"]["standing"]
    s = cfg["sitting"]
    fg = color_match(sp["fg"], st["fg"], 0.6)
    excl = np.zeros(fg.shape[:2], np.float32)
    for poly in s["chair_and_bag"]:
        excl = np.maximum(excl, mask_from_poly(fg.shape, poly, 0))
    fg = remove_thin(drop_specks(fg * (1 - excl)[..., None], 2000))
    shins, used = [], np.zeros(fg.shape[:2], np.float32)
    for side in ("r", "l"):
        m = _shin_mask(fg.shape, s, side)
        used = np.maximum(used, _shin_mask(fg.shape, s, side, offset=-12))
        shins.append([fg * m[..., None], np.array(s[f"knee_{side}"], float), np.array(s[f"ankle_{side}"], float)])
    torso = fg * (1 - used)[..., None]
    # knee caps stay on the torso so bent knees have no gaps
    for _, knee, _ in shins:
        torso = over(torso, fg * capsule_mask(fg.shape, [knee], [62])[..., None])
    return torso, shins


def doze_frames(cfg):
    """Asleep sitting up (chair removed), shins shortened to match the other poses."""
    torso, shins = _sitting_parts(cfg)
    k = cfg["sitting"].get("doze_shin_scale", 0.72)
    out = torso
    for img, knee, ankle in shins:
        M = translate(*knee) @ np.diag([k, k, 1.0]) @ translate(*(-knee))
        out = over(warp(img, M, (torso.shape[1], torso.shape[0])), out)
    return [out]


# ------------------------------------------------------------------ export
def export(frames, scale, out_dir: Path, name, anchor_fn, sheet, head=None):
    """Scale, crop and save frames; anchor_fn(img_scaled) -> (x, y) of the feet / seat."""
    info = {"frames": [], "anchors": []}
    for i, f in enumerate(frames):
        if isinstance(f, tuple):
            f, lift = f
        else:
            lift = 0.0
        sm = cv2.resize(f, None, fx=scale, fy=scale, interpolation=cv2.INTER_AREA)
        ax, ay = anchor_fn(sm)
        ay += lift * scale
        crop, (ox, oy) = crop_to_content(sm, 3)
        fn = f"{name}_{i}.png"
        cv2.imwrite(str(out_dir / fn), cv2.cvtColor(to_u8_rgba(crop), cv2.COLOR_RGBA2BGRA))
        info["frames"].append(fn)
        info["anchors"].append([round(ax - ox, 1), round(ay - oy, 1)])
        if head is not None:
            info.setdefault("head_rect", []).append([head[0] - ox, head[1] - oy, head[2], head[3]])
        sheet.append((name, i, crop, (ax - ox, ay - oy)))
    return info


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--photos", default=str(HERE.parent.parent / "photos"))
    ap.add_argument("--out", default=str(HERE.parent.parent / "companion" / "assets" / "sprites"))
    ap.add_argument("--work", default=str(HERE.parent.parent / "sprite_work"))
    ap.add_argument("--config", default=str(HERE / "character.json"))
    ap.add_argument("--sheet", default=None, help="write a contact sheet PNG here")
    args = ap.parse_args(argv)

    cfg = json.loads(Path(args.config).read_text())
    photos, work, out = Path(args.photos), Path(args.work), Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    (out / "head").mkdir(exist_ok=True)
    print("Preparing photos")
    cfg["_photos"] = {k: load(photos / v, work) for k, v in cfg["photos"].items()}
    st = cfg["_photos"]["standing"]

    print("Standing rig")
    R, poses, heads, hrect = standing_family(st, cfg)
    x0, y0, x1, y1 = alpha_bbox(R.full)
    s = cfg["target_height"] / (y1 - y0)
    ground = (y1 + 1) * s
    centre_x = ((x0 + x1) / 2) * s
    seat = (cfg["standing"]["seat_y"] + PAD) * s

    manifest = {"name": cfg["name"], "height": cfg["target_height"], "poses": {}, "head": {}}
    sheet = []
    # head patches (in the scaled standing frame)
    hx0, hy0, hx1, hy1 = [int(math.floor(v * s)) for v in hrect[:2]] + [int(math.ceil(v * s)) for v in hrect[2:]]
    head_rect = [hx0, hy0, hx1 - hx0, hy1 - hy0]
    head_files, blink_files = {}, {}
    for key, frame in heads.items():
        yaw, pitch = key[:2]
        blink = len(key) > 2
        sm = cv2.resize(frame, None, fx=s, fy=s, interpolation=cv2.INTER_AREA)
        patch = sm[hy0:hy1, hx0:hx1]
        fn = f"head/yaw{yaw:+d}_pitch{pitch:+d}{'_blink' if blink else ''}.png"
        cv2.imwrite(str(out / fn), cv2.cvtColor(to_u8_rgba(patch), cv2.COLOR_RGBA2BGRA))
        (blink_files if blink else head_files)[f"{yaw},{pitch}"] = fn
    manifest["head"] = {"yaws": YAWS, "pitches": PITCHES, "files": head_files, "blink": blink_files}
    tracked = {"idle", "sit", "arms_crossed", "hold_ball", "tap", "wave", "high_five"}
    for name, frames in poses.items():
        if name == "sit":
            anchor = lambda sm: (centre_x, seat)
        elif name == "peek":
            anchor = lambda sm: (centre_x, (cfg["standing"]["peek_clip_y"] + PAD) * s)
        elif name == "nap":
            anchor = lambda sm: ((alpha_bbox(sm)[0] + alpha_bbox(sm)[2]) / 2, alpha_bbox(sm, 0.3)[3] + 1)
        elif name == "hand_press":
            anchor = lambda sm: (alpha_bbox(sm)[0] / 2 + alpha_bbox(sm)[2] / 2, alpha_bbox(sm)[1])
        else:
            anchor = lambda sm: (centre_x, ground)
        manifest["poses"][name] = export(frames, s, out, name, anchor, sheet,
                                         head=head_rect if name in tracked else None)

    print("Walking rig")
    wposes, wsize = walking_family(cfg)
    wk = cfg["_photos"]["walking"]
    J = wk["lm"]["joints"]
    torso_w = np.linalg.norm(np.add(J["l_shoulder"], J["r_shoulder"]) / 2 - np.add(J["l_hip"], J["r_hip"]) / 2)
    Js = st["lm"]["joints"]
    torso_s = np.linalg.norm(np.add(Js["l_shoulder"], Js["r_shoulder"]) / 2 - np.add(Js["l_hip"], Js["r_hip"]) / 2)
    sw = s * torso_s / torso_w * cfg["walking"].get("size_fix", 1.0)
    hip_x = (cfg["walking"].get("anchor_x", cfg["walking"]["hip"][0]) + 120) * sw
    for name, frames in wposes.items():
        def anchor(sm):
            x0_, y0_, x1_, y1_ = alpha_bbox(sm, 0.3)
            return (hip_x, y1_ + 1)
        manifest["poses"][name] = export(frames, sw, out, name, anchor, sheet)
        manifest["poses"][name]["faces"] = "right"

    print("Jump and nap")
    jp = cfg["_photos"]["jumping"]
    Jj = jp["lm"]["joints"]
    torso_j = np.linalg.norm(np.add(Jj["l_shoulder"], Jj["r_shoulder"]) / 2 - np.add(Jj["l_hip"], Jj["r_hip"]) / 2)
    sj = s * torso_s / torso_j

    def anchor_feet(sm):
        x0_, y0_, x1_, y1_ = alpha_bbox(sm, 0.3)
        return ((x0_ + x1_) / 2, y1_ + 1)
    manifest["poses"]["jump"] = export(jump_frames(cfg), sj, out, "jump", anchor_feet, sheet)
    sp = cfg["_photos"]["sitting"]
    face_s = np.linalg.norm(np.subtract(st["lm"]["face"][10], st["lm"]["face"][152]))
    face_n = np.linalg.norm(np.subtract(sp["lm"]["face"][10], sp["lm"]["face"][152]))
    sn = s * face_s / face_n * cfg["nap"].get("size_fix", 0.9)
    seat_d = cfg["sitting"]["seat_y"]
    manifest["poses"]["doze"] = export(doze_frames(cfg), sn, out, "doze",
                                       lambda sm: ((alpha_bbox(sm)[0] + alpha_bbox(sm)[2]) / 2, seat_d * sn), sheet)

    ball = make_ball(int(cfg["target_height"] * 0.085))
    cv2.imwrite(str(out / "ball.png"), cv2.cvtColor(to_u8_rgba(ball), cv2.COLOR_RGBA2BGRA))
    manifest["ball"] = "ball.png"
    timing = {"idle": 1, "wave": 10, "walk": 10, "run": 14, "sit": 3, "nap": 0.6}
    for k, v in timing.items():
        if k in manifest["poses"]:
            manifest["poses"][k]["fps"] = v
    (out / "manifest.json").write_text(json.dumps(manifest, indent=1, default=lambda o: o.item() if hasattr(o, "item") else str(o)))
    print(f"Wrote {sum(len(p['frames']) for p in manifest['poses'].values())} frames + "
          f"{len(head_files)} head turns to {out}")
    if args.sheet:
        import contact_sheet
        contact_sheet.make(out, manifest, Path(args.sheet))
        print(f"Contact sheet: {args.sheet}")


if __name__ == "__main__":
    main()

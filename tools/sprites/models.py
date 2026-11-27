"""Model download + inference helpers for the sprite maker.

Everything runs locally. Photos never leave the machine.

* Person cut-out: ISNet (DIS, "general use") as ONNX. The weights are fetched from
  the npm registry package ``@imgly/background-removal-data`` (the "medium" fp16
  build), which is reachable from most networks and CI runners.
* Joints / face: Google MediaPipe pose + face landmarkers.
"""
from __future__ import annotations

import io
import json
import os
import tarfile
import urllib.request
from pathlib import Path

import numpy as np

CACHE = Path(os.environ.get("SPRITE_CACHE", Path(__file__).parent / ".cache"))

ISNET_NPM = "https://registry.npmjs.org/@imgly/background-removal-data/-/background-removal-data-1.4.5.tgz"
MP_BASE = "https://storage.googleapis.com/mediapipe-models/"
MP_MODELS = {
    "pose": "pose_landmarker/pose_landmarker_heavy/float16/latest/pose_landmarker_heavy.task",
    "face": "face_landmarker/face_landmarker/float16/latest/face_landmarker.task",
}


def _download(url: str) -> bytes:
    print(f"  downloading {url.rsplit('/', 1)[-1]} ...", flush=True)
    with urllib.request.urlopen(url, timeout=300) as r:
        return r.read()


def isnet_path() -> Path:
    out = CACHE / "isnet_medium.onnx"
    if out.exists():
        return out
    CACHE.mkdir(parents=True, exist_ok=True)
    tgz = tarfile.open(fileobj=io.BytesIO(_download(ISNET_NPM)), mode="r:gz")
    files = {m.name: m for m in tgz.getmembers()}
    res = json.load(tgz.extractfile(files["package/dist/resources.json"]))
    with open(out, "wb") as f:
        f.writelines(tgz.extractfile(files["package/dist/" + chunk["hash"]]).read() for chunk in res["/models/medium"]["chunks"])
    return out


def mp_path(kind: str) -> Path:
    out = CACHE / Path(MP_MODELS[kind]).name
    if not out.exists():
        CACHE.mkdir(parents=True, exist_ok=True)
        out.write_bytes(_download(MP_BASE + MP_MODELS[kind]))
    return out


_isnet = None


def person_alpha(rgb: np.ndarray) -> np.ndarray:
    """Return a float alpha matte (H, W) in 0..1 for the person in an RGB uint8 image."""
    global _isnet
    import cv2
    import onnxruntime as ort

    if _isnet is None:
        _isnet = ort.InferenceSession(str(isnet_path()), providers=["CPUExecutionProvider"])
    h, w = rgb.shape[:2]
    x = cv2.resize(rgb, (1024, 1024), interpolation=cv2.INTER_CUBIC).astype(np.float32) / 255.0 - 0.5
    out = _isnet.run(None, {"input": x.transpose(2, 0, 1)[None]})[0][0, 0]
    out = (out - out.min()) / (out.max() - out.min() + 1e-8)
    a = cv2.resize(out, (w, h), interpolation=cv2.INTER_CUBIC)
    # Tighten the soft edge a little: ISNet is slightly generous around hair.
    a = np.clip((a - 0.08) / 0.84, 0, 1)
    return a.astype(np.float32)


_pose = _face = None

POSE_NAMES = {
    0: "nose", 11: "l_shoulder", 12: "r_shoulder", 13: "l_elbow", 14: "r_elbow",
    15: "l_wrist", 16: "r_wrist", 19: "l_index", 20: "r_index", 23: "l_hip", 24: "r_hip",
    25: "l_knee", 26: "r_knee", 27: "l_ankle", 28: "r_ankle", 29: "l_heel", 30: "r_heel",
    31: "l_toe", 32: "r_toe",
}


def landmarks(rgb: np.ndarray) -> dict:
    """Body joints (named) and 478 face points, in pixel coordinates."""
    global _pose, _face
    import mediapipe as mp
    from mediapipe.tasks.python import BaseOptions, vision

    if _pose is None:
        _pose = vision.PoseLandmarker.create_from_options(
            vision.PoseLandmarkerOptions(base_options=BaseOptions(model_asset_path=str(mp_path("pose")))))
        _face = vision.FaceLandmarker.create_from_options(
            vision.FaceLandmarkerOptions(base_options=BaseOptions(model_asset_path=str(mp_path("face"))), num_faces=1))
    h, w = rgb.shape[:2]
    img = mp.Image(image_format=mp.ImageFormat.SRGB, data=np.ascontiguousarray(rgb))
    pose = _pose.detect(img)
    face = _face.detect(img)
    joints = {}
    if pose.pose_landmarks:
        for i, name in POSE_NAMES.items():
            p = pose.pose_landmarks[0][i]
            joints[name] = [p.x * w, p.y * h]
    pts = [[p.x * w, p.y * h] for p in face.face_landmarks[0]] if face.face_landmarks else []
    return {"joints": joints, "face": pts}

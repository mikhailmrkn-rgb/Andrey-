"""Load a photo, cut the person out and find joints. Results are cached."""
from __future__ import annotations

import hashlib
import json
from pathlib import Path

import cv2
import models
import numpy as np
from rig import premult


def load(photo: Path, work: Path) -> dict:
    rgb = cv2.cvtColor(cv2.imread(str(photo)), cv2.COLOR_BGR2RGB)
    key = hashlib.sha1(rgb.tobytes()).hexdigest()[:12]
    work.mkdir(parents=True, exist_ok=True)
    a_path, j_path = work / f"{photo.stem}_{key}_alpha.png", work / f"{photo.stem}_{key}_lm.json"
    if a_path.exists() and j_path.exists():
        alpha = cv2.imread(str(a_path), cv2.IMREAD_UNCHANGED).astype(np.float32) / 65535
        lm = json.loads(j_path.read_text())
    else:
        print(f"  cutting out {photo.name}", flush=True)
        alpha = models.person_alpha(rgb)
        lm = models.landmarks(rgb)
        cv2.imwrite(str(a_path), (alpha * 65535).astype(np.uint16))
        j_path.write_text(json.dumps(lm))
    return {"rgb": rgb, "alpha": alpha, "fg": premult(rgb, alpha), "lm": lm, "name": photo.stem}

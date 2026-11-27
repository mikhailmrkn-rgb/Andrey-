# Making the character from photos

`make_sprites.py` turns a few photos of a person into every pose the desktop
character needs. Everything runs on your own computer. Photos are never uploaded.

```
pip install -r tools/sprites/requirements.txt
python tools/sprites/make_sprites.py --photos photos --out companion/assets/sprites --sheet contact_sheet.png
python tools/sprites/preview.py companion/assets/sprites preview.gif
```

Only use photos of someone who has agreed to become a desktop character.
`photos/` is in `.gitignore` so the originals never end up in git.

## What it needs

| Photo (in `photos/`) | Used for |
| --- | --- |
| `standing.jpg`: full body, facing the camera, arms down | idle, head turns, eyes, blinking, waving, high five, arms crossed, holding the ball, reaching up, tapping, peeking, nap, typing hand, sitting (upper body) |
| `walking_34.jpg`: walking, three-quarter view, facing right | walk and run cycles |
| `sitting_asleep.jpg`: sitting on a chair, facing the camera | dangling legs when sitting, dozing off |
| `jumping.jpg`: mid-air | jumping, falling, being carried |

## How it works

1. **Cut-out.** ISNet (via ONNX Runtime) separates the person from the background.
   Its weights come from the `@imgly/background-removal-data` npm package.
2. **Joints and face.** MediaPipe finds shoulders, elbows, hips, knees and 478
   face points (including the irises).
3. **Rig.** `character.json` outlines the arms and legs in each photo. The arms
   are lifted off the standing photo, the gap behind them is filled with real
   fabric texture (Poisson blending), and the parts are rotated about their
   joints to make new poses. Legs from the sitting and walking photos are
   handled the same way.
4. **Head turns.** The face is treated as the front of an ellipsoid and rotated,
   while the head's outline stays fixed and the warp fades to nothing before the
   collar. Each iris is moved inside its eye opening, so the eyes lead the head.
   The patches line up pixel for pixel with the body, so there is no seam.
5. **Lighting and scale.** Every photo is colour-matched to the standing photo
   and scaled so the body is the same size in every pose. Each frame's feet (or
   seat, when sitting) are recorded in `manifest.json`.

If you use new photos, the outlines in `character.json` (in pixels of each
photo) will need adjusting. Run with `--sheet` and look at the contact sheet.

# Andrey

A little person who lives on your screen, plays with you, keeps you focused, and is a real AI helper.

This repository has two parts so far:

| Folder | What it is |
| --- | --- |
| `tools/sprites/` | Turns a few photos of a person into every pose the character needs (walking, running, sitting, napping, waving, head turns that follow you, blinking…). Runs entirely on your computer. |
| `android/` | The Android app: Andrey walks along the bottom of your phone screen, on top of your other apps. |

The Windows desktop version is next, once the poses are approved.

> Only use photos of someone who has agreed to become a desktop character. The photos and the pictures made from them are never committed to this repository (`photos/`, `android/assets/` and the APK are in `.gitignore`).

## The Android app

### Install

1. Copy `Andrey-1.0.0.apk` to your phone and open it. Android will ask you to allow installing apps from that source. Say yes for this one file.
2. Open **Andrey**. You'll see Andrey on a little stage: tap to chat, double-tap for a high five, drag Andrey around, flick the ball.
3. Tap **Put Andrey on my screen** and allow **Display over other apps**. Now Andrey lives on top of everything.
4. In **Settings**, set up the AI (below). For the focus timer, also allow **Usage access**.

Works on Android 8.0 and newer.

### What Andrey does

- Walks and runs along the bottom of the screen, sits on the edge with legs dangling, peeks up from below, and naps when left alone for a few minutes.
- Drag Andrey anywhere and let go: down they fall, with a little bounce on landing. Double-tap for a high five. Long-press for a menu.
- **Ball:** a ball sits in the corner. Throw it: it bounces off the edges, and Andrey runs after it, catches it and brings it back.
- **Chat:** tap Andrey. A chat box opens at the bottom and Andrey hops up onto it. Answers stream in, in whatever language you write in.
- **Focus timer:** a little clock counts down while Andrey naps next to it. If YouTube, Instagram, TikTok, Reddit and so on come to the front, Andrey walks over with arms crossed and pushes you back to the home screen. You can edit the list, or have Andrey just tell you off. When the time is up, a chime plays and a break starts. Today's numbers are on the home screen.
- Hides during full-screen videos and games.

### The AI

Pick one in Settings:

- **On this phone (the default):** Qwen3.5 4B runs right on your phone, free and offline, through a llama.cpp server built into the app. The first time you open the app, it downloads the model once from Hugging Face over Wi-Fi (about 3.3 GB including the picture part). There's a progress bar on the home screen, and the download carries on after interruptions. On phones with less memory, pick Qwen3.5 2B instead. When you open the chat, the AI wakes up and reads its instructions while you type, so the first answer comes sooner; the picture part is only loaded when a chat has pictures. The model is unloaded after 20 quiet minutes to free memory. It needs a 64-bit ARM phone, which is almost every phone from the last several years.
- **Claude:** paste your own API key from console.anthropic.com. It's encrypted with the Android Keystore and only ever sent to `api.anthropic.com`. Opus 5.5 is the default. Sonnet 5.5 and Haiku 5.5 are faster and cheaper. Claude can also search and read the web.
- **Your own server:** run `llama-server` (from llama.cpp) on your PC, for example with Qwen3.5 4B and its `mmproj` file so it can see pictures. Start it with `--host 0.0.0.0 --jinja`, then type its address, e.g. `http://192.168.1.20:8080`. The phone and PC must be on the same Wi-Fi.

Things Andrey can do for you: open apps and websites, search the web, check the weather, do exact maths, set timers, alarms and reminders, run the focus timer, keep notes, use the clipboard, and control music and volume. He can also make Word (.docx), Excel (.xlsx, with real formulas), PowerPoint (.pptx, 16:9 with speaker notes), PDF, txt, md, csv, html and json files. They are saved in **Documents/Andrey Files** and appear in the chat as links.

Attach files with 📎, by sharing to Andrey from another app, by dragging them in, or by pasting a copied picture. Andrey reads Word, Excel, PowerPoint, PDF, text and code files, and pictures. Send a photo of maths questions and Andrey answers each one. When Andrey edits a file, the result is saved as "name (edited)" and your original is left alone, unless you ask for the original to be changed. Even then Andrey asks first and keeps a backup.

### Build it yourself

On Ubuntu 24.04:

```bash
sudo apt install aapt dalvik-exchange zipalign apksigner android-framework-res openjdk-21-jdk-headless python3-pil
pip install -r tools/sprites/requirements.txt   # only needed to make the sprites
# put the photos in photos/ (see tools/sprites/README.md), then:
./android/build.sh          # -> android/build/Andrey-<version>.apk (the first run also builds llama-server; see android/native/)
./android/test.sh           # unit tests: behaviour, physics, ball, maths, Office files, AI streams
./android/smoke_test.sh     # starts the real screens and service on Android 8.1 (needs Maven + Java 8)
```

The build doesn't need Android Studio or Gradle. The signing key is created outside the repo (`~/.android-andrey/`). Keep it, because an update must be signed with the same key to install over the old version.

The version number is in `VERSION`.

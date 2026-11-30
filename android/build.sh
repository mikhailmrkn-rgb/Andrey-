#!/usr/bin/env bash
# Builds the Android app without Gradle: aapt + javac + dx + zipalign + apksigner.
#   ./android/build.sh            -> android/build/Andrey-<version>.apk
# Needs (Ubuntu): aapt dalvik-exchange zipalign apksigner android-framework-res openjdk-17+ python3 pillow
# The signing key lives outside the repo: $ANDREY_KEYSTORE (default ~/.android-andrey/andrey.jks).
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
CACHE="${ANDREY_CACHE:-$HOME/.cache/andrey-android}"
OUT="$HERE/build"
VERSION="$(tr -d ' \n' < "$ROOT/VERSION")"
IFS=. read -r MAJ MIN PAT <<< "$VERSION"
CODE=$((MAJ * 10000 + MIN * 100 + PAT))
FRAMEWORK_RES="${FRAMEWORK_RES:-/usr/share/android-framework-res/framework-res.apk}"
ANDROID_JAR="$CACHE/android-all-34.jar"
KEYSTORE="${ANDREY_KEYSTORE:-$HOME/.android-andrey/andrey.jks}"
KS_PASS="${ANDREY_KEYSTORE_PASS:-andrey-local}"

mkdir -p "$CACHE"
if [ ! -s "$ANDROID_JAR" ]; then
  echo "Fetching the Android 14 framework classes (compile only)…"
  curl -fsSL -o "$ANDROID_JAR" https://repo1.maven.org/maven2/org/robolectric/android-all/14-robolectric-10818077/android-all-14-robolectric-10818077.jar
fi

# 1. the character's pictures
if [ ! -s "$HERE/assets/sprites/manifest.json" ]; then
  echo "Making sprites from photos/ …"
  python3 "$ROOT/tools/sprites/make_sprites.py" --photos "$ROOT/photos" --out "$HERE/assets/sprites"
fi
python3 "$HERE/make_icons.py" "$HERE/assets/sprites" "$HERE/res-gen"

rm -rf "$OUT" && mkdir -p "$OUT/gen" "$OUT/classes"

# 2. resources + manifest
aapt package -f -m -J "$OUT/gen" -M "$HERE/AndroidManifest.xml" -S "$HERE/res" -S "$HERE/res-gen" --auto-add-overlay \
  -I "$FRAMEWORK_RES" -A "$HERE/assets" --min-sdk-version 26 --target-sdk-version 34 \
  --version-code "$CODE" --version-name "$VERSION" -F "$OUT/app.unsigned.apk"

# 3. Java -> classes -> dex (dx with min-sdk 24 refuses lambdas, which Android can't run without desugaring)
javac --release 8 -Xlint:-options -nowarn -encoding UTF-8 -cp "$ANDROID_JAR" -d "$OUT/classes" \
  $(find "$OUT/gen" "$HERE/java" -name '*.java')
dalvik-exchange --dex --min-sdk-version=24 --output="$OUT/classes.dex" "$OUT/classes"

# 4. the on-phone AI server (static arm64 llama-server); stub files let 32-bit and x86 phones still install
if [ ! -s "$HERE/native/out/libllamaserver.so" ] || [ ! -s "$HERE/native/out/libllamaserver_base.so" ]; then
  echo "Building llama-server for phones (takes a while the first time)…"
  "$HERE/native/build_llama.sh"
fi
mkdir -p "$OUT/lib/arm64-v8a" "$OUT/lib/armeabi-v7a" "$OUT/lib/x86_64"
cp "$HERE/native/out/libllamaserver.so" "$HERE/native/out/libllamaserver_base.so" "$OUT/lib/arm64-v8a/"
echo "no on-phone AI on this kind of phone" > "$OUT/lib/armeabi-v7a/libandrey_none.so"
echo "no on-phone AI on this kind of phone" > "$OUT/lib/x86_64/libandrey_none.so"

# 5. package, align, sign
(cd "$OUT" && aapt add app.unsigned.apk classes.dex lib/arm64-v8a/libllamaserver.so lib/arm64-v8a/libllamaserver_base.so \
  lib/armeabi-v7a/libandrey_none.so lib/x86_64/libandrey_none.so > /dev/null)
zipalign -f -p 4 "$OUT/app.unsigned.apk" "$OUT/app.aligned.apk"
if [ ! -f "$KEYSTORE" ]; then
  mkdir -p "$(dirname "$KEYSTORE")"
  keytool -genkeypair -keystore "$KEYSTORE" -storepass "$KS_PASS" -keypass "$KS_PASS" -alias andrey \
    -keyalg RSA -keysize 3072 -validity 12000 -dname "CN=Andrey companion" > /dev/null 2>&1
fi
apksigner sign --ks "$KEYSTORE" --ks-pass "pass:$KS_PASS" --ks-key-alias andrey --out "$OUT/Andrey-$VERSION.apk" "$OUT/app.aligned.apk"
apksigner verify "$OUT/Andrey-$VERSION.apk"
echo "Built $OUT/Andrey-$VERSION.apk"

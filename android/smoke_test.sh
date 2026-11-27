#!/usr/bin/env bash
# Smoke test of the whole app on the real Android framework (Robolectric 3.8, Android 8.1):
# home screen, chat, settings, the overlay service's frame loop, tools and sprites.
# Needs Maven and a Java 8 runtime (Robolectric 3.8 doesn't run on newer Java), and a finished ./build.sh.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
J8="${JAVA8:-/usr/lib/jvm/java-8-openjdk-amd64/bin/java}"
WORK="$(mktemp -d)"
cp "$HERE/smoke/pom.xml" "$WORK/"
(cd "$WORK" && mvn -B -q dependency:copy-dependencies -DoutputDirectory="$WORK/libs")
mkdir -p "$WORK/app" "$WORK/classes"
cp "$HERE/AndroidManifest.xml" "$WORK/app/" && cp -r "$HERE/res" "$WORK/app/res" && cp -r "$HERE/res-gen/." "$WORK/app/res/"
ln -s "$HERE/assets" "$WORK/app/assets"
LIBS="$(ls "$WORK"/libs/*.jar | tr '\n' ':')"
javac --release 8 -Xlint:-options -nowarn -encoding UTF-8 -cp "$HOME/.cache/andrey-android/android-all-34.jar" -d "$WORK/classes" \
  $(find "$HERE/build/gen" "$HERE/java" -name '*.java')
javac --release 8 -Xlint:-options -nowarn -cp "$WORK/classes:$LIBS" -d "$WORK/classes" "$HERE"/smoke/src/app/andrey/companion/*.java
cd "$WORK" && "$J8" -Drobolectric.offline=true -Drobolectric.dependency.dir="$WORK/libs" -cp "$WORK/classes:$LIBS" \
  org.junit.runner.JUnitCore app.andrey.companion.SmokeTest

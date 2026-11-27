#!/usr/bin/env bash
# Unit tests for the plain-Java core (physics, behaviour, ball, calculator, Office files, AI streams).
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
CACHE="${ANDREY_CACHE:-$HOME/.cache/andrey-android}"
mkdir -p "$CACHE"
get() { [ -s "$CACHE/$2" ] || curl -fsSL -o "$CACHE/$2" "https://repo.maven.apache.org/maven2/$1"; }
get junit/junit/4.13.2/junit-4.13.2.jar junit.jar
get org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar hamcrest.jar
get org/json/json/20240303/json-20240303.jar json.jar
CP="$CACHE/junit.jar:$CACHE/hamcrest.jar:$CACHE/json.jar"
OUT="$(mktemp -d)"
javac --release 8 -Xlint:-options -nowarn -encoding UTF-8 -cp "$CP" -d "$OUT" "$HERE"/java/app/andrey/core/*.java "$HERE"/test/app/andrey/core/*.java
java -Dandrey.testOut="$OUT/files" -cp "$OUT:$CP" org.junit.runner.JUnitCore app.andrey.core.CoreTest

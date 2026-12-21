#!/usr/bin/env bash
# Checks of the PDF, archive and file name code on this computer, without a phone.
#
# Usage: ./run.sh
#
# Needs a built app (../../build.sh). Android classes are only stubs here, so nothing that
# draws or decodes a picture can be checked this way.
set -euo pipefail

cd "$(dirname "$0")/../.."
ANDROID_HOME="${ANDROID_HOME:-$HOME/SDKs/android}"
CP="$ANDROID_HOME/platforms/android-34/android.jar:build/classes$(printf ':%s' libs/*.jar)"
OUT="build/jvm"

[[ -d build/classes ]] || { echo "error: run ./build.sh first" >&2; exit 1; }
rm -rf "$OUT" && mkdir -p "$OUT"
kotlinc -jvm-target 11 -no-reflect -Xfriend-paths="$PWD/build/classes" \
    -classpath "$CP" -d "$OUT/checks.jar" -include-runtime tests/jvm/Checks.kt
# The stubs go last: the JDK's own classes must win.
java -cp "$OUT/checks.jar:build/classes$(printf ':%s' libs/*.jar):$ANDROID_HOME/platforms/android-34/android.jar" ChecksKt
